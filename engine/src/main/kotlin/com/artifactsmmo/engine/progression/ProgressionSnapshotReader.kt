package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.core.task.BankState
import com.artifactsmmo.domain.progression.ProgressionCharacter
import com.artifactsmmo.engine.worker.CharacterSettingsStore
import com.artifactsmmo.engine.worker.WorkerStatus

/** Explicitly GET-only. Uses the same gateway/limiter as workers, not a second HTTP client. */
class ProgressionSnapshotReader(
    private val client: ArtifactsMMOClient,
    private val bankState: BankState,
    private val settings: CharacterSettingsStore,
    private val workerStatuses: () -> Map<String, WorkerStatus>,
    private val taskPriority: suspend (Long) -> Int? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Catalog(
        val identity: GameStatus, val fetchedAt: Long,
        val items: List<Item>, val resources: List<Resource>, val monsters: List<Monster>,
        val events: List<EventDefinition>, val npcItems: List<NPCItem>,
        val achievements: List<Achievement>,
    )
    private var catalog: Catalog? = null

    suspend fun capture(): ProgressionSnapshot {
        val status = client.content.getGameStatus()
        val static = catalog?.takeIf { it.identity == status && clock() - it.fetchedAt < 24 * 60 * 60_000L } ?: Catalog(
            status, clock(),
            completePages { client.content.getItems(page = it, size = PAGE_SIZE) },
            completePages { client.content.getResources(page = it, size = PAGE_SIZE) },
            completePages { client.content.getMonsters(page = it, size = PAGE_SIZE) },
            completePages { client.events.getEvents(page = it, size = PAGE_SIZE) },
            completePages { client.content.getAllNPCItems(page = it, size = PAGE_SIZE) },
            completePages { client.content.getAchievements(page = it, size = PAGE_SIZE) },
        ).also {
            require(it.items.isNotEmpty() && it.resources.isNotEmpty() && it.monsters.isNotEmpty()) { "empty game catalog" }
            catalog = it
        }
        val account = client.account.getMyDetails()
        val achievements = completePages { client.account.getAccountAchievements(account.username, page = it, size = PAGE_SIZE) }
        validateAchievements(static.achievements, achievements)
        val profiles = client.characters.getMyCharacters()
        require(profiles.isNotEmpty() && profiles.all { it.account == account.username }) { "missing or inconsistent character roster" }
        val bank = client.bank.getBankDetails()
        val stock = completePages { client.bank.getBankItems(page = it, size = PAGE_SIZE) }
            .associate { it.code to it.quantity }
        val active = completePages { client.events.getActiveEvents(page = it, size = PAGE_SIZE) }
        val pending = completePages { client.grandExchange.getPendingItems(page = it, size = PAGE_SIZE) }
            .flatMap { it.items }.groupBy { it.code }.mapValues { (_, values) -> values.sumOf { it.quantity } }
        // Detect reset during capture. Never publish a mixed-season account/catalog view.
        require(client.content.getGameStatus() == status) { "season/version changed during capture; refresh again" }
        val statuses = workerStatuses()
        val characters = profiles.map { c ->
            val cfg = settings.get(c.name)
            val worker = statuses[c.name]
            ProgressionCharacter(c.name,
                levels = SKILLS.associateWith { if (it == "combat") c.level else CharacterUtils.getSkillLevel(c, it)!! },
                xp = mapOf("combat" to c.xp, "mining" to c.miningXp, "woodcutting" to c.woodcuttingXp,
                    "fishing" to c.fishingXp, "alchemy" to c.alchemyXp, "cooking" to c.cookingXp,
                    "weaponcrafting" to c.weaponcraftingXp, "gearcrafting" to c.gearcraftingXp, "jewelrycrafting" to c.jewelrycraftingXp),
                inventory = c.inventory.filter { it.code.isNotEmpty() && it.quantity > 0 }
                    .groupBy { it.code }.mapValues { (_, values) -> values.sumOf { it.quantity } },
                equipped = equipped(c), enabled = cfg.enabled, allowedTypes = cfg.allowedTypes,
                currentTaskId = worker?.taskId, currentTaskType = worker?.taskType,
                currentTaskPriority = worker?.taskId?.let { taskPriority(it) },
            )
        }
        return ProgressionSnapshot(clock(), status, achievements, characters,
            static.items, static.resources, static.monsters, static.events, static.npcItems,
            bank, stock, bankState.reservations.available(emptySet(), stock), active.map { it.code }.toSet(), pending)
    }

    private fun equipped(c: Character): Map<String, Int> {
        val gear = listOf(c.weaponSlot, c.runeSlot, c.shieldSlot, c.helmetSlot, c.bodyArmorSlot, c.legArmorSlot,
            c.bootsSlot, c.ring1Slot, c.ring2Slot, c.amuletSlot, c.artifact1Slot, c.artifact2Slot, c.artifact3Slot, c.bagSlot)
            .filter { it.isNotEmpty() }.groupingBy { it }.eachCount().toMutableMap()
        if (c.utility1Slot.isNotEmpty()) gear.merge(c.utility1Slot, c.utility1SlotQuantity, Int::plus)
        if (c.utility2Slot.isNotEmpty()) gear.merge(c.utility2Slot, c.utility2SlotQuantity, Int::plus)
        return gear
    }

    companion object {
        private const val PAGE_SIZE = 25
        private val SKILLS = listOf("combat", "mining", "woodcutting", "fishing", "alchemy", "cooking",
            "weaponcrafting", "gearcrafting", "jewelrycrafting")

        /** Fail on partial, changing, duplicate-page or truncated responses; an empty bank is valid. */
        internal suspend fun <T> completePages(fetch: suspend (Int) -> DataPage<T>): List<T> {
            val first = fetch(1)
            val total = requireNotNull(first.total) { "missing pagination total" }
            val pages = requireNotNull(first.pages) { "missing pagination pages" }.coerceAtLeast(1)
            require(total >= 0 && pages <= 1_000 && first.page == 1) { "invalid pagination" }
            val rows = first.data.toMutableList()
            for (page in 2..pages) {
                val next = fetch(page)
                require(next.page == page && next.total == total && next.pages == first.pages && next.data.isNotEmpty()) {
                    "catalog/account pagination changed or was truncated"
                }
                rows += next.data
            }
            require(rows.size == total) { "incomplete paginated snapshot (${rows.size}/$total)" }
            require(rows.distinct().size == rows.size) { "duplicate rows in paginated snapshot" }
            return rows
        }

        /** A complete-looking account page must not silently omit seasonal achievements. */
        internal fun validateAchievements(definitions: List<Achievement>, progress: List<Achievement>) {
            val byCode = definitions.associateBy { it.code }
            require(byCode.isNotEmpty() && byCode.size == definitions.size &&
                progress.map { it.code }.toSet().size == progress.size && progress.size == byCode.size) {
                "achievement catalog/account coverage is incomplete"
            }
            progress.forEach { account ->
                val definition = requireNotNull(byCode[account.code]) { "unknown account achievement" }
                require(account.points == definition.points &&
                    account.objectives?.map { Triple(it.type, it.target, it.total) } ==
                    definition.objectives?.map { Triple(it.type, it.target, it.total) }) {
                    "achievement definitions changed during capture"
                }
            }
        }
    }
}

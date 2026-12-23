package com.artifactsmmo.engine.progression

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.models.*
import com.artifactsmmo.client.utils.CharacterUtils
import com.artifactsmmo.core.task.BankState
import com.artifactsmmo.domain.progression.ProgressionCharacter
import com.artifactsmmo.domain.progression.ProgressionEventWindow
import com.artifactsmmo.domain.queue.QueuedTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val readTasks: suspend () -> List<QueuedTask> = { emptyList() },
    private val readCampaigns: suspend () -> List<com.artifactsmmo.domain.progression.CampaignRun> = { emptyList() },
) {
    private data class Catalog(
        val identity: GameStatus, val fetchedAt: Long,
        val items: List<Item>, val resources: List<Resource>, val monsters: List<Monster>,
        val events: List<EventDefinition>, val npcItems: List<NPCItem>,
        val achievements: List<Achievement>,
    )
    private var catalog: Catalog? = null
    private val mutex = Mutex()

    suspend fun capture(): ProgressionSnapshot = mutex.withLock { captureLocked() }
    /** Execution revalidates account/stock/queue, but never needs daily-offering context. */
    suspend fun captureForExecution(): ProgressionSnapshot = mutex.withLock { captureLocked(includeOfferings = false) }

    private suspend fun captureLocked(includeOfferings: Boolean = true): ProgressionSnapshot {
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
        val warnings = mutableListOf<String>()
        var queueComplete = true
        val tasks = try { readTasks().also { if (it.size > MAX_QUEUE_ROWS) queueComplete = false }.take(MAX_QUEUE_ROWS) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { queueComplete = false; warnings += "Queue read failed; duplicate-work checks are unavailable."; emptyList() }
        val offerings = mutableMapOf<String, CharacterSeasonalOfferings>()
        if (includeOfferings) try {
            val rotation = client.offerings.getDaily()
            profiles.forEach { c ->
                try {
                    val state = client.offerings.getForCharacter(c.name)
                    require(state.date == rotation.date && state.expiresAt == rotation.expiresAt) { "offering rotation changed" }
                    require(state.offerings.map { it.id }.distinct().size == state.offerings.size &&
                        state.offerings.associateBy { it.id } == rotation.offerings.associateBy { it.id }) { "offering definitions changed" }
                    require(state.selectedOfferings.map { it.category }.distinct().size == state.selectedOfferings.size &&
                        state.selectedOfferings.all { selected ->
                            selected.status in setOf("accepted", "completed") &&
                                rotation.offerings.any { it.id == selected.offeringId && it.category == selected.category }
                        }) { "incomplete selected offering state" }
                    val expiry = ProgressionPlanDetails.parseTime(state.expiresAt)
                    require(expiry != null && expiry > clock()) { "offering rotation expired or invalid" }
                    offerings[c.name] = state
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { warnings += "Daily offering status unavailable or stale for ${c.name}; no bracket proposed." }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { warnings += "Daily offering rotation unavailable; no daily brackets proposed." }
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
        val capturedAt = clock()
        val currentEvents = active.filter { ProgressionPlanDetails.parseTime(it.expiresAt)?.let { t -> t > capturedAt } != false }
        return ProgressionSnapshot(capturedAt, status, achievements, characters,
            static.items, static.resources, static.monsters, static.events, static.npcItems,
            bank, stock, bankState.reservations.available(emptySet(), stock), currentEvents.map { it.code }.toSet(), pending,
            queuedTasks = tasks, queueCoverageComplete = queueComplete, offerings = offerings,
            campaignRuns = readCampaigns(),
            activeEvents = currentEvents.map { ProgressionEventWindow(it.code, it.name, it.content.code, it.content.type,
                ProgressionPlanDetails.parseTime(it.expiresAt)) }, captureWarnings = warnings)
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
        internal const val MAX_QUEUE_ROWS = 200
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
                require(account.points == definition.points && account.objectives?.size == definition.objectives?.size &&
                    account.objectives?.map { Triple(it.type, it.target, it.total) }?.toSet() ==
                    definition.objectives?.map { Triple(it.type, it.target, it.total) }?.toSet()) {
                    "achievement definitions changed during capture"
                }
            }
        }
    }
}

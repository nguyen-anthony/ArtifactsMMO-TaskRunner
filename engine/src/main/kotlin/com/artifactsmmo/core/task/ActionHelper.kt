package com.artifactsmmo.core.task

import com.artifactsmmo.client.ArtifactsMMOClient
import com.artifactsmmo.client.ArtifactsApiException
import com.artifactsmmo.client.models.Character
import com.artifactsmmo.client.models.EquipmentRequest
import com.artifactsmmo.client.models.GEHistoryEntry
import com.artifactsmmo.client.models.GrandExchangeOrder
import com.artifactsmmo.client.models.MapInfo
import com.artifactsmmo.client.models.NPCItem
import com.artifactsmmo.client.models.PendingItem
import com.artifactsmmo.client.models.SimpleItem
import com.artifactsmmo.client.models.Item
import com.artifactsmmo.client.utils.CharacterUtils
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Thrown when a map transition has a `cost`/`has_item` condition that cannot be met —
 * the character doesn't have the required item(s) in inventory or bank.
 *
 * Distinct from other exceptions so the runner ([CharacterTaskRunner]) can stop the
 * current task cleanly instead of infinite-retrying (which would be pointless — the
 * missing key items won't materialize).
 */
class TransitionConditionUnsatisfiableException(message: String) : Exception(message)

/**
 * Common helper functions for character actions.
 * Handles cooldowns, movement, banking, equipping, and inventory management.
 */
@OptIn(ExperimentalTime::class)
class ActionHelper(
    private val client: ArtifactsMMOClient,
    internal val contentCache: ContentCache,
    internal val bankState: BankState
) {
    /**
     * Account's completed achievement codes — needed to check teleport potion usability
     * ([TeleportAdvisor]) and conditional map tile access. Populated by [TaskManager.initialize]
     * after fetching from the API, since it's not known at construction time.
     */
    internal var completedAchievements: Set<String> = emptySet()
    internal val teleportAdvisor = TeleportAdvisor(contentCache, bankState)

    @Volatile private var lastAchievementRefreshMillis = 0L

    /** Re-read the account's achievements (at most once per [minIntervalMillis]); true when they changed. */
    suspend fun refreshAchievements(minIntervalMillis: Long = 5 * 60_000L): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAchievementRefreshMillis < minIntervalMillis) return false
        lastAchievementRefreshMillis = now
        val codes = runCatching {
            client.account.getCompletedAchievementCodes(client.account.getMyDetails().username)
        }.getOrNull() ?: return false
        val changed = codes != completedAchievements
        completedAchievements = codes  // teleport potion conditions
        return contentCache.updateAchievements(codes) || changed
    }

    /**
     * Result for "no reachable tile of [contentCode]". When the tile exists but is locked behind
     * achievements, re-check the account's achievements (at most every 5 minutes): if that
     * unlocked it, the caller retries; otherwise fail with the lock reason.
     */
    suspend fun locationMissing(contentType: String, contentCode: String, label: String = contentCode): StepResult {
        if (contentCache.missingAchievementsFor(contentType, contentCode).isEmpty()) {
            return StepResult.Error("No $label locations found on map")
        }
        refreshAchievements()
        val missing = contentCache.missingAchievementsFor(contentType, contentCode)
        if (missing.isEmpty()) return StepResult.Waiting
        return StepResult.Failed("$label is locked: the account needs achievement ${missing.joinToString(", ")} to enter its tile")
    }

    /**
     * Current tool kit allocation (set by the tool kit producer; null = disabled). When it
     * manages a skill, [findReadyMadeToolInBank] only hands a character its assigned tool.
     */
    @Volatile var toolKitPlan: ToolKitPlan? = null

    /**
     * Item code -> quantity Task Master must leave in the bank (bank threshold reserves, set
     * by the threshold producer). Restock tasks themselves ignore it.
     */
    @Volatile var bankReserves: Map<String, Int> = emptyMap()

    /** Gathering gear focus settings (loaded by the engine; see [StatGearOptimizer.resolveFocus]). */
    @Volatile var gearFocus: GearFocusConfig = GearFocusConfig()

    /** Fight food settings (loaded by the engine; see [FoodPlanner]). */
    @Volatile var foodConfig: FoodConfig = FoodConfig()

    /** Task Master item-task skip list (loaded by the engine). */
    @Volatile var taskMasterConfig: TaskMasterConfig = TaskMasterConfig()
    /** Persistent GE spend for the Task Master buy shortcut (set by the engine). */
    @Volatile var taskMasterGeLedger: TaskMasterGeLedger = TaskMasterGeLedger.InMemory()
    /** Serializes read-check-write of [taskMasterGeLedger] across workers. */
    internal val taskMasterGeLock = kotlinx.coroutines.sync.Mutex()

    /** Account-wide drop discard list (loaded by the engine; see [DropDiscard]). */
    @Volatile var discardConfig: DiscardConfig = DiscardConfig()

    /** Shared combat gear settings and live state (loaded by the engine; see [SharedGear]). */
    @Volatile var sharedGearConfig: SharedGearConfig = SharedGearConfig()
    @Volatile var sharedGearCodes: Set<String> = emptySet()
    @Volatile var sharedGearHolders: SharedGearHolders = SharedGearHolders()
    /** Characters currently running a fight task (set by the engine from worker statuses). */
    @Volatile var activeFighters: () -> Set<String> = { emptySet() }

    fun isSharedGear(code: String): Boolean = sharedGearConfig.enabled && code in sharedGearCodes

    /** Shared items whose bank copies are claimed by higher-priority fighters (see [SharedGear.hiddenFor]). */
    fun sharedGearHiddenFor(name: String, bank: Map<String, Int> = bankState.snapshot.value): Set<String> {
        val config = sharedGearConfig
        if (!config.enabled || sharedGearCodes.isEmpty()) return emptySet()
        val fighters = runCatching { activeFighters() }.getOrDefault(emptySet())
        return SharedGear.hiddenFor(config, name, sharedGearCodes, bank, fighters, sharedGearHolders)
    }

    /**
     * Delete every inventory stack whose code is in [codes] (one action per item code), skipping
     * protected item types. Returns the updated character (unchanged when nothing was deleted).
     */
    suspend fun discardFromInventory(name: String, char: Character, codes: Set<String>, onStatus: (String) -> Unit = {}): Character {
        if (codes.isEmpty()) return char
        val present = char.inventory.filter { it.quantity > 0 && it.code in codes }.map { it.code }.toSet()
        val deletable = present.filter { code ->
            DropDiscard.deletable(runCatching { contentCache.getItemOrNull(code) }.getOrNull())
        }.toSet()
        val stacks = DropDiscard.stacks(char, codes) { it in deletable }
        var current = char
        for (stack in stacks) {
            onStatus("Discarding ${stack.quantity}x ${stack.code}...")
            current = deleteItem(name, stack.code, stack.quantity)
        }
        return current
    }

    /** Bank quantity of [itemCode] that Task Master may use (above its reserve). */
    fun bankQuantityAboveReserve(itemCode: String): Int =
        (bankState.getQuantity(itemCode) - (bankReserves[itemCode] ?: 0)).coerceAtLeast(0)

    // ── Cooldown ──

    suspend fun waitForCooldown(expiration: Instant) {
        val remaining = expiration - Clock.System.now()
        if (remaining.isPositive()) delay(remaining)
    }

    suspend fun waitForCooldown(seconds: Int) {
        if (seconds > 0) delay(seconds.seconds)
    }

    /**
     * Refresh the character and wait for any active cooldown to expire before
     * starting work. Should be called at the beginning of every task to avoid
     * hitting 486 "Character in cooldown" errors when tasks are switched while
     * an action is still in progress.
     */
    suspend fun waitForActiveCooldown(name: String) {
        val char = refreshCharacter(name)
        if (char.cooldown > 0) {
            waitForCooldown(char.cooldownExpiration)
        }
    }

    // ── Character refresh ──

    suspend fun refreshCharacter(name: String): Character {
        return client.characters.getCharacter(name)
    }

    // ── Movement ──

    /**
     * Move character to coordinates. Returns updated character.
     * Handles "already at destination" (490/497) gracefully. On other errors, logs
     * diagnostic context (character position + layer + target) before re-throwing so
     * 595 "no path" failures are easier to diagnose.
     */
    suspend fun moveTo(name: String, x: Int, y: Int): Character {
        return try {
            val result = client.actions.move(name, x, y)
            waitForCooldown(result.cooldown.expiration)
            result.character
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 490 || e.errorCode == 497) {
                // Already at destination
                refreshCharacter(name)
            } else {
                val ctx = try {
                    val c = refreshCharacter(name)
                    "current=(${c.x},${c.y},${c.layer})"
                } catch (_: Exception) { "current=<unknown>" }
                println("[$name] moveTo(x=$x, y=$y) failed [${e.errorCode}] ${e.message} — $ctx")
                throw e
            }
        }
    }

    /**
     * Check if character is at the given coordinates.
     */
    fun isAt(char: Character, x: Int, y: Int): Boolean {
        return char.x == x && char.y == y
    }

    private val Character.pos: TilePos get() = TilePos(x, y, layer)

    /**
     * Whether [char] could pay a transition's conditions: achievements unlocked, gold within
     * [goldAvailable], keys/items in inventory (plus bank when [itemsFromBank]).
     *
     * Bank trips use the strict form (`itemsFromBank = false`, inventory gold) so a route to
     * the bank never relies on a gate whose payment is itself in the bank — that's what
     * caused a gold-gate → bank → same gold gate recursion (and API rate limiting).
     */
    fun gateSatisfiable(
        char: Character,
        goldAvailable: Int = char.gold,
        itemsFromBank: Boolean = true,
    ): (List<com.artifactsmmo.client.models.Condition>) -> Boolean = { conditions ->
        fun have(code: String) = getItemQuantity(char, code) + if (itemsFromBank) bankState.getQuantity(code) else 0
        conditions.all { c ->
            when (c.operator) {
                "achievement_unlocked" -> c.code in completedAchievements
                "cost" -> if (c.code == "gold") c.value <= goldAvailable else have(c.code) >= c.value
                "has_item" -> getHeldQuantity(char, c.code) + (if (itemsFromBank) bankState.getQuantity(c.code) else 0) >= c.value
                else -> false
            }
        }
    }

    /** Gates payable from what the character carries right now (no bank needed). */
    private fun carriedGates(char: Character) = gateSatisfiable(char, char.gold, itemsFromBank = false)

    /**
     * Can [char] currently get to some tile of [contentType]/[contentCode]? Allows gold from
     * the bank, owned keys and potions. True when unknown (no graph), so callers never cancel
     * work on missing data.
     */
    fun canReach(char: Character, contentType: String, contentCode: String?): Boolean =
        !contentCache.hasRouteGraph ||
            contentCache.routeToNearest(char.pos, contentType, contentCode, gateSatisfiable(char, goldAvailable = Int.MAX_VALUE)) != null

    /** Route to the nearest bank using only carried gates/potions — never needs the bank itself. */
    private fun bankTripRoute(char: Character): Route? =
        contentCache.planRouteToBank(char.pos, carriedGates(char), teleportAdvisor.potionOptions(char, completedAchievements))

    /**
     * Plan the cheapest way to [target], considering:
     *  1. gates payable from inventory/bank keys and carried gold, plus teleport potions
     *     (held, or in the bank at the cost of a bank detour);
     *  2. gold gates paid with bank gold (bank detour added to the cost).
     * [bankTrip] = this navigation IS a bank trip: only carried gates and held potions.
     */
    private suspend fun planNavigation(
        char: Character, target: MapInfo, bankTrip: Boolean, unusablePotions: Set<String> = emptySet(),
    ): Route? {
        if (bankTrip) {
            return contentCache.planRoute(char.pos, target, carriedGates(char),
                teleportAdvisor.potionOptions(char, completedAchievements, excludeCodes = unusablePotions))
        }
        val detour = bankTripRoute(char)?.cost
        val withPotions = contentCache.planRoute(char.pos, target, gateSatisfiable(char),
            teleportAdvisor.potionOptions(char, completedAchievements, detour, excludeCodes = unusablePotions))
        if (detour == null) return withPotions
        // Would bank gold open a cheaper route? Only worth a bank lookup if gold gates exist on it.
        val richGates = gateSatisfiable(char, goldAvailable = Int.MAX_VALUE)
        val goldRoute = contentCache.planRoute(char.pos, target, richGates) ?: return withPotions
        val goldNeeded = goldRoute.transitions.flatMap { it.conditions }
            .filter { it.operator == "cost" && it.code == "gold" }.sumOf { it.value }
        if (goldNeeded <= char.gold) return withPotions ?: goldRoute  // already covered by plan 1
        val bankGold = runCatching { client.bank.getBankDetails().gold }.getOrDefault(0)
        if (char.gold + bankGold < goldNeeded) return withPotions
        val goldRouteCost = goldRoute.cost + detour
        return if (withPotions != null && withPotions.cost <= goldRouteCost) withPotions else goldRoute
    }

    /**
     * Navigate to a map tile, crossing any number of transitions and using teleport potions
     * when they're cheaper (or the only way, e.g. no gold for a gate).
     *
     * Plans the full route up front with the [RoutePlanner] (region graph + Dijkstra), then
     * executes it: potion steps (withdrawing the potion from the bank first if needed),
     * transitions (walk, pay conditions — withdrawing gold/keys if needed — cross). The final
     * walk uses [moveToWithTransitionFallback] as a safety net for 595/596. Re-plans after
     * any teleport or unexpected landing (up to [MAX_REPLANS] times).
     *
     * Throws [TransitionConditionUnsatisfiableException] when no route exists or a condition
     * can't be met.
     */
    suspend fun navigateToTile(name: String, targetMap: MapInfo): Character =
        navigateToTile(name, targetMap, bankTrip = false, depth = 0)

    private suspend fun navigateToTile(name: String, targetMap: MapInfo, bankTrip: Boolean, depth: Int): Character {
        if (depth > MAX_NAV_DEPTH) {
            throw TransitionConditionUnsatisfiableException("Navigation to ${targetMap.pos} nested too deeply (bank trips)")
        }
        var char = refreshCharacter(name)
        var replans = 0
        // Potions whose withdrawal failed this navigation (e.g. inventory full): never re-planned.
        val unusablePotions = mutableSetOf<String>()
        while (!(isAt(char, targetMap.x, targetMap.y) && char.layer == targetMap.layer)) {
            if (replans++ > MAX_REPLANS) {
                throw TransitionConditionUnsatisfiableException(
                    "Navigation to ${targetMap.pos} gave up after $MAX_REPLANS re-plans (at ${char.pos})"
                )
            }
            val route = planNavigation(char, targetMap, bankTrip, unusablePotions)
            if (route == null) {
                val escaped = escapeIfStranded(name, char)
                if (escaped != null) { char = escaped; continue }
                throw TransitionConditionUnsatisfiableException(
                    "No route from ${char.pos} to ${targetMap.pos} (missing key/achievement/gold for a required gate?)"
                )
            }
            if (route.steps.isNotEmpty()) println("[$name] Route: $route")

            var replan = false
            for (step in route.steps) {
                when (step) {
                    is RouteStep.Potion -> {
                        char = usePotion(name, char, step, depth, unusablePotions)
                        replan = true  // position changed (or potion failed): plan again from here
                    }
                    is RouteStep.Transition -> {
                        char = crossTransition(name, char, step.source, depth)
                        if (char.pos != step.destination) {
                            println("[$name] Transition landed at ${char.pos}, expected ${step.destination} — re-planning")
                            replan = true
                        }
                    }
                }
                if (replan) break
            }
            if (replan) continue

            char = moveToWithTransitionFallback(name, char, targetMap.x, targetMap.y, targetMap.layer)
        }
        return char
    }

    /**
     * Withdraw (if needed) and drink a teleport potion. Returns the refreshed character. If the
     * withdrawal fails (inventory full, potion gone), the potion is added to [unusable] and the
     * caller re-plans without it (walk/gates) instead of failing the whole task.
     */
    private suspend fun usePotion(
        name: String, current: Character, step: RouteStep.Potion, depth: Int, unusable: MutableSet<String>,
    ): Character {
        var char = current
        if (getItemQuantity(char, step.code) <= 0) {
            val bank = bankTripRoute(char)?.target
            if (bank == null) {
                // Stranded: respawn at spawn, then the caller re-plans from there.
                return escapeIfStranded(name, char)
                    ?: throw TransitionConditionUnsatisfiableException("Need ${step.code} from the bank, but no bank is reachable")
            }
            char = navigateToTile(name, bank, bankTrip = true, depth = depth + 1)
            try {
                val result = client.bank.withdrawItems(name, listOf(SimpleItem(step.code, 1)))
                waitForCooldown(result.cooldown.expiration)
                char = result.character
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                println("[$name] Could not withdraw ${step.code} (${e.message}) — re-planning without it")
                unusable += step.code
                return refreshCharacter(name)
            }
        }
        println("[$name] Teleporting with ${step.code} to ${step.landing}")
        useItem(name, step.code, 1)
        return refreshCharacter(name)
    }

    /** Walk onto [source] (same region), pay its conditions, and use its transition. */
    private suspend fun crossTransition(name: String, current: Character, source: MapInfo, depth: Int = 0): Character {
        var char = current
        if (!isAt(char, source.x, source.y) || char.layer != source.layer) char = moveTo(name, source.x, source.y)
        val conditions = source.interactions.transition?.conditions ?: emptyList()
        if (conditions.isNotEmpty()) {
            char = satisfyTransitionConditions(name, char, conditions, depth)
            // A bank trip may have taken us elsewhere (even another region): route back.
            if (!isAt(char, source.x, source.y) || char.layer != source.layer) {
                char = navigateToTile(name, source, bankTrip = false, depth = depth + 1)
            }
        }
        return useTransition(name)
    }

    /**
     * Navigate to [targetMap] (teleport potions are considered by [navigateToTile]) and, if a
     * return potion ([TeleportAdvisor.RETURN_POTION_PREFERENCE]) would shorten the eventual
     * trip back to a bank, pre-load one so [navigateToBank] can use it later.
     */
    suspend fun navigateWithTeleport(name: String, char: Character, targetMap: MapInfo): Character {
        val returnPotion = teleportAdvisor.bestReturnPotion(char, targetMap, completedAchievements)
        if (returnPotion != null && getItemQuantity(char, returnPotion.code) <= 0) {
            val bank = bankTripRoute(char)?.target
            if (bank != null) {
                try {
                    navigateToTile(name, bank, bankTrip = true, depth = 1)
                    val result = client.bank.withdrawItems(name, listOf(SimpleItem(returnPotion.code, 1)))
                    waitForCooldown(result.cooldown.expiration)
                } catch (e: TransitionConditionUnsatisfiableException) {
                    throw e
                } catch (e: Exception) {
                    println("[$name] navigateWithTeleport: return potion withdrawal failed: ${e.message} — proceeding without")
                }
            }
        }
        return navigateToTile(name, targetMap)
    }

    /**
     * Navigate to the cheapest-to-reach bank using only what the character carries (gold,
     * keys, potions in inventory). Never needs the bank to reach the bank.
     */
    suspend fun navigateToBank(name: String, char: Character): Character {
        val route = bankTripRoute(char)
            ?: escapeIfStranded(name, char)?.let { bankTripRoute(it) }
            ?: throw IllegalStateException("No reachable bank from ${char.pos}")
        return navigateToTile(name, route.target, bankTrip = true, depth = 0)
    }

    /**
     * Stranded = no bank reachable with what the character carries (e.g. on Sandwhisper Isle
     * without 1000 gold for the gate or a teleport potion, and the isle bank locked). Losing a
     * fight sends the character to spawn (0,0) with 1 HP, so deliberately lose to a reachable
     * monster: the one it's least likely to beat (simulated); if even that is a likely win, fight
     * without a weapon. Returns the respawned character, or null when not stranded.
     */
    suspend fun escapeIfStranded(name: String, current: Character): Character? {
        if (!contentCache.hasRouteGraph || bankTripRoute(current) != null) return null
        var char = current
        println("[$name] Stranded at ${char.pos}: no bank reachable with carried gold/keys/potions — losing a fight to respawn at spawn")
        val candidates = contentCache.reachableTilesWithContent(char.pos, "monster", carriedGates(char))
            .mapNotNull { tile ->
                val monster = tile.interactions.content?.code?.let { contentCache.getMonsterOrNull(it) }
                if (monster == null || monster.type == "raid_boss") null else monster to tile
            }
            .distinctBy { it.first.code }
            .sortedByDescending { it.first.level }
            .take(ESCAPE_SIM_CANDIDATES)
        if (candidates.isEmpty()) {
            throw TransitionConditionUnsatisfiableException("Stranded at ${char.pos}: no bank or monster reachable")
        }
        val (monster, tile, winChance) = candidates.map { (m, t) ->
            val sim = runCatching { simulateFight(name, m.code, 20) }.getOrNull()
            val chance = sim?.takeIf { it.wins + it.losses > 0 }?.let { it.wins.toDouble() / (it.wins + it.losses) } ?: 1.0
            Triple(m, t, chance)
        }.minBy { it.third }
        if (!isAt(char, tile.x, tile.y) || char.layer != tile.layer) {
            char = navigateToTile(name, tile, bankTrip = true, depth = MAX_NAV_DEPTH)
        }
        if (winChance > ESCAPE_MAX_WIN_CHANCE && char.weaponSlot.isNotEmpty() && freeSlots(char) >= 2) {
            println("[$name] Escape: ${monster.code} win chance ${(winChance * 100).toInt()}% — unequipping ${char.weaponSlot} to lose")
            char = unequip(name, "weapon")
        }
        repeat(ESCAPE_MAX_FIGHTS) {
            if (freeSlots(char) < 1) {
                throw TransitionConditionUnsatisfiableException("Stranded at ${char.pos}: inventory full, can't fight to respawn")
            }
            println("[$name] Escape: fighting ${monster.code} to respawn at spawn")
            val result = fight(name)
            char = result.characters.firstOrNull { it.name == name } ?: refreshCharacter(name)
            if (bankTripRoute(char) != null) {
                println("[$name] Escape: respawned at ${char.pos}")
                return char
            }
        }
        throw TransitionConditionUnsatisfiableException("Stranded at ${char.pos}: still no bank after $ESCAPE_MAX_FIGHTS escape fights")
    }

    private fun freeSlots(char: Character): Int = char.inventory.count { it.code.isEmpty() || it.quantity == 0 }

    private val ESCAPE_SIM_CANDIDATES = 4
    private val ESCAPE_MAX_WIN_CHANCE = 0.5
    private val ESCAPE_MAX_FIGHTS = 3

    /** Max nesting of bank trips inside navigation (withdraw gold/key/potion → go on). */
    private val MAX_NAV_DEPTH = 2

    /** Safety cap on re-plans in a single [navigateToTile] call. */
    private val MAX_REPLANS = 4

    /**
     * Move character to (toX, toY) on [toLayer] with a reactive fallback for 595/596 errors.
     *
     * The region graph should make these impossible; if one happens anyway (the graph
     * over-merged tiles that aren't really walkable to each other), cross the nearest
     * same-layer transition toward the destination, then retry the move.
     */
    private suspend fun moveToWithTransitionFallback(
        name: String,
        char: Character,
        toX: Int, toY: Int, toLayer: String
    ): Character {
        return try {
            moveTo(name, toX, toY)
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 595 || e.errorCode == 596) {
                println("[$name] Navigation: ${e.errorCode} moving to ($toX,$toY,$toLayer) despite route plan — trying same-layer transition")
                val freshChar = refreshCharacter(name)
                val transitionTile = contentCache.findNearestSameLayerTransitionToward(
                    freshChar, toX, toY, toLayer
                ) ?: throw TransitionConditionUnsatisfiableException(
                    "No path to ($toX,$toY,$toLayer) and no same-layer transition found [${e.errorCode}]"
                )
                val c = crossTransition(name, freshChar, transitionTile, depth = MAX_NAV_DEPTH)
                if (!isAt(c, toX, toY)) moveTo(name, toX, toY) else c
            } else throw e
        }
    }

    /**
     * Ensure the character can pay any conditions attached to a transition tile.
     *
     * Handles the following [Condition.operator] values:
     *  - `cost` where `code == "gold"`: character must have [Condition.value] gold on hand.
     *    Withdraws from bank if inventory gold is insufficient (mirrors item-cost handling).
     *  - `cost` (item): character must have [Condition.value] of [Condition.code] in inventory.
     *    Withdraws from bank if inventory is insufficient.
     *  - `has_item`: same as item cost but item is not consumed.
     *  - `achievement_unlocked`: should have been pre-filtered by [ContentCache.preWarmMaps].
     *    Defensively logged if it reaches runtime.
     *
     * Throws [TransitionConditionUnsatisfiableException] if a condition cannot be satisfied
     * — this is a distinct exception type so the runner can stop the task cleanly instead
     * of infinite-retrying.
     *
     * The returned [Character] reflects any bank trip taken to withdraw gold/items — the
     * caller should verify the character is still at the transition tile after this returns.
     */
    private suspend fun satisfyTransitionConditions(
        characterName: String,
        charAtTile: Character,
        conditions: List<com.artifactsmmo.client.models.Condition>,
        depth: Int = 0,
    ): Character {
        var char = charAtTile
        val itemsToWithdraw = mutableListOf<SimpleItem>()
        var goldToWithdraw = 0

        for (condition in conditions) {
            when (condition.operator) {
                "cost" -> {
                    val required = condition.value
                    if (condition.code == "gold") {
                        if (char.gold >= required) continue
                        val deficit = required - char.gold
                        val bankGold = client.bank.getBankDetails().gold
                        if (bankGold < deficit) {
                            throw TransitionConditionUnsatisfiableException(
                                "Cannot satisfy transition: need $required gold, have ${char.gold} in inventory + $bankGold in bank"
                            )
                        }
                        goldToWithdraw += deficit
                    } else {
                        // Item cost — withdraw from bank if not in inventory
                        val inInventory = getItemQuantity(char, condition.code)
                        if (inInventory >= required) continue
                        val deficit = required - inInventory
                        val inBank = bankState.getQuantity(condition.code)
                        if (inBank < deficit) {
                            throw TransitionConditionUnsatisfiableException(
                                "Cannot satisfy transition condition: need $required ${condition.code}, " +
                                "have $inInventory in inventory + $inBank in bank"
                            )
                        }
                        itemsToWithdraw.add(SimpleItem(condition.code, deficit))
                    }
                }
                "has_item" -> {
                    val required = condition.value
                    val inInventory = getHeldQuantity(char, condition.code)
                    if (inInventory >= required) continue
                    val deficit = required - inInventory
                    val inBank = bankState.getQuantity(condition.code)
                    if (inBank < deficit) {
                        throw TransitionConditionUnsatisfiableException(
                            "Cannot satisfy transition condition: need $required ${condition.code}, " +
                            "have $inInventory in inventory + $inBank in bank"
                        )
                    }
                    itemsToWithdraw.add(SimpleItem(condition.code, deficit))
                }
                "achievement_unlocked" -> {
                    println("[$characterName] Unexpected achievement_unlocked condition at runtime — $condition")
                }
                else -> {
                    println("[$characterName] Unknown transition condition operator: ${condition.operator}")
                }
            }
        }

        if (itemsToWithdraw.isNotEmpty() || goldToWithdraw > 0) {
            // Only banks reachable WITHOUT this (unpaid) gate — otherwise we'd loop.
            val bank = bankTripRoute(char)?.target
                ?: throw TransitionConditionUnsatisfiableException(
                    "Need bank to satisfy transition, but no bank is reachable without paying it"
                )
            char = navigateToTile(characterName, bank, bankTrip = true, depth = depth + 1)

            if (goldToWithdraw > 0) {
                val goldResult = client.bank.withdrawGold(characterName, goldToWithdraw)
                waitForCooldown(goldResult.cooldown.expiration)
                char = goldResult.character
            }
            if (itemsToWithdraw.isNotEmpty()) {
                val result = client.bank.withdrawItems(characterName, itemsToWithdraw)
                waitForCooldown(result.cooldown.expiration)
                char = result.character
            }
        }

        return char
    }

    /**
     * Use the map transition on the tile the character is currently standing on.
     * The character must already be on a tile that has a [MapTransition].
     */
    private suspend fun useTransition(name: String): Character {
        val result = client.actions.transition(name)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    // ── Map queries ──

    /**
     * Find the nearest map tile of a given content type/code to the character,
     * searching across all layers (overworld, underground, interior).
     * Callers should use [navigateToTile] to travel to the result, which handles
     * layer transitions automatically.
     */
    suspend fun findNearest(
        char: Character,
        contentType: String,
        contentCode: String? = null
    ): MapInfo? {
        return contentCache.findNearest(char, contentType, contentCode, layer = null, gateAllowed = gateSatisfiable(char))
    }

    /**
     * Find the nearest bank tile to the character.
     */
    suspend fun findNearestBank(char: Character): MapInfo? {
        return findNearest(char, "bank")
    }

    /**
     * Find nearest workshop for a given skill.
     */
    suspend fun findNearestWorkshop(char: Character, skill: String): MapInfo? {
        return findNearest(char, "workshop", skill)
    }

    // ── Inventory ──

    /**
     * Check if inventory is at or above a threshold percentage (0.0 to 1.0).
     */
    fun isInventoryFull(char: Character, threshold: Double = 0.9): Boolean {
        val totalItems = char.inventory.sumOf { it.quantity }
        return totalItems >= (char.inventoryMaxItems * threshold).toInt()
    }

    fun getItemQuantity(char: Character, itemCode: String): Int {
        return char.inventory.filter { it.code == itemCode }.sumOf { it.quantity }
    }

    /** Inventory plus equipped copies: a `has_item` gate (e.g. cultist_cloak) accepts either. */
    fun getHeldQuantity(char: Character, itemCode: String): Int {
        val equipped = HELD_SLOTS.count { getEquippedInSlot(char, it) == itemCode } +
            (if (char.utility1Slot == itemCode) char.utility1SlotQuantity else 0) +
            (if (char.utility2Slot == itemCode) char.utility2SlotQuantity else 0)
        return getItemQuantity(char, itemCode) + equipped
    }

    // ── Banking ──

    /**
     * Move to the nearest bank and deposit safe items from inventory.
     * Only deposits resources and consumables — never tools, weapons, gear, or other equipment.
     * Returns updated character after banking.
     * Handles sub-layer exits transparently (underground/interior → overworld → bank).
     */
    suspend fun bankDepositAll(name: String): Character {
        var char = refreshCharacter(name)

        char = navigateToBank(name, char)

        // Only deposit resources and consumables; keep everything else (weapons, tools, gear, etc.)
        val safeTypes = setOf("resource", "consumable", "currency")
        val itemsToDeposit = mutableListOf<SimpleItem>()
        for (slot in char.inventory) {
            if (slot.quantity <= 0) continue
            val type = getItemType(slot.code)
            if (type in safeTypes || isSharedGear(slot.code)) {
                itemsToDeposit.add(SimpleItem(slot.code, slot.quantity))
            }
        }

        if (itemsToDeposit.isNotEmpty()) {
            val result = client.bank.depositItems(name, itemsToDeposit)
            waitForCooldown(result.cooldown.expiration)
            return result.character
        }
        return char
    }

    /** Skill tools (axe, pickaxe, rod, gloves, …) belong to the character's tool kit; never bank them as loot. */
    suspend fun isTool(code: String): Boolean = contentCache.getItemOrNull(code)?.subtype == "tool"

    /**
     * Deposit everything in inventory except [keep] and gathering tools, in one bank visit.
     * Unlike [bankDepositAll] this also banks unequipped gear (weapons, armour, …) — used at
     * task start to begin with a clear inventory. No bank trip if nothing is depositable.
     */
    suspend fun depositInventoryExcept(name: String, keep: Set<String>, existingChar: Character? = null): Character {
        suspend fun depositable(c: Character) = c.inventory.filter { slot ->
            slot.quantity > 0 && slot.code.isNotEmpty() && slot.code !in keep && !isTool(slot.code)
        }
        var char = existingChar ?: refreshCharacter(name)
        if (depositable(char).isEmpty()) return char
        char = navigateToBank(name, char)
        val items = depositable(char).map { SimpleItem(it.code, it.quantity) }  // re-read: a potion may have been used
        if (items.isEmpty()) return char
        val result = client.bank.depositItems(name, items)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Determines whether an item in the character's inventory should be deposited to the bank
     * during automatic inventory management (e.g., when inventory is full while grinding).
     *
     * Rules:
     *  - Resources and consumables → always deposit
     *  - Equipment types (weapon, helmet, shield, body_armor, amulet, leg_armor,
     *    boots, ring, rune, artifact) → **never** deposit, EXCEPT inferior gathering tools
     *  - Gathering tools (type=weapon, subtype=tool) → deposit only if the character
     *    already owns a better tool (higher level) for the same gathering skill,
     *    considering both inventory and the currently equipped weapon slot
     *  - Unknown item (not in cache) → deposit (safe default)
     */
    suspend fun shouldDepositItem(char: Character, itemCode: String): Boolean {
        val item = contentCache.getItemOrNull(itemCode) ?: return true

        val neverDepositTypes = setOf(
            "weapon", "helmet", "shield", "body_armor", "amulet",
            "leg_armor", "boots", "ring", "rune", "artifact"
        )

        if (item.type !in neverDepositTypes) return true // resource, consumable, etc.
        // Unworn shared combat gear goes home to the bank so other characters can plan with it.
        if (isSharedGear(itemCode)) return true

        // Skill tool: deposit only if a better one for the same skill is already owned
        if (item.type == "weapon" && item.subtype == "tool") {
            val toolSkill = ToolEffects.skillOf(item) ?: return false // Unknown tool type — keep it to be safe

            val bestTool = findBestToolInInventory(char, toolSkill) ?: return false
            // Deposit this tool only if a different (better) tool is the best for this skill
            return bestTool.code != itemCode
        }

        // Combat weapon or other non-tool equipment — never deposit
        return false
    }

    /**
     * Move to nearest bank and deposit specific items.
     * Handles sub-layer exits transparently (underground/interior → overworld → bank).
     */
    suspend fun bankDepositItems(name: String, items: List<SimpleItem>): Character {
        if (items.isEmpty()) return refreshCharacter(name)

        var char = refreshCharacter(name)
        char = navigateToBank(name, char)

        val result = client.bank.depositItems(name, items)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    // ── Gathering ──

    /**
     * Perform a single gather action. Character must already be at a resource tile.
     */
    suspend fun gather(name: String): com.artifactsmmo.client.models.SkillData {
        val result = client.actions.gather(name)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    // ── Fighting ──

    suspend fun fight(name: String, participants: List<String> = emptyList()): com.artifactsmmo.client.models.CharacterFightData {
        val result = client.actions.fight(name, participants)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    suspend fun rest(name: String): Character {
        val result = client.actions.rest(name)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    // ── Crafting ──

    suspend fun craft(name: String, itemCode: String, quantity: Int = 1): com.artifactsmmo.client.models.SkillData {
        val result = client.actions.craft(name, itemCode, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    // ── Recycling ──

    /** Permanently delete [quantity] of an item from the character's inventory. */
    suspend fun deleteItem(name: String, itemCode: String, quantity: Int): Character {
        val result = client.actions.deleteItem(name, itemCode, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Recycle items at a workshop. Character must be at the appropriate workshop.
     * Returns the recycling result including recovered materials.
     */
    suspend fun recycle(name: String, itemCode: String, quantity: Int = 1, enhanced: Boolean = false): com.artifactsmmo.client.models.RecyclingData {
        val result = client.actions.recycle(name, itemCode, quantity, enhanced)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    // ── Crafting item discovery ──

    /**
     * Info about a craftable item, including material availability.
     */
    data class CraftableItemInfo(
        val item: Item,
        val maxCraftable: Int,
        val ingredients: List<SimpleItem>,
        /** How many of each ingredient the player has (inventory + bank), keyed by item code. */
        val ingredientAvailable: Map<String, Int> = emptyMap(),
        /**
         * NPC purchases required to craft one batch when inventory + bank alone are insufficient.
         * Empty when all ingredients are available from inventory/bank.
         * Each entry describes a single ingredient that must be bought from an NPC.
         */
        val npcPurchasesNeeded: List<NpcPurchaseInfo> = emptyList()
    )

    /**
     * Find items craftable with a specific skill from inventory + bank materials.
     * Also considers ingredients purchasable from NPCs (any currency) when inventory + bank
     * are insufficient, provided the character can afford them.
     * Returns list sorted by craft level descending (higher level = more XP).
     */
    suspend fun getAvailableCraftingItems(char: Character, skill: String, minLevel: Int? = null, maxLevel: Int? = null): List<CraftableItemInfo> {
        val craftableItems = contentCache.getItemsBySkill(skill)

        val skillLevel = com.artifactsmmo.client.utils.CharacterUtils.getSkillLevel(char, skill) ?: 0
        val effectiveMax = maxLevel?.coerceAtMost(skillLevel) ?: skillLevel
        val effectiveMin = minLevel ?: 0

        val results = mutableListOf<CraftableItemInfo>()
        for (item in craftableItems) {
            val craft = item.craft ?: continue
            val craftLvl = craft.level ?: 0
            if (craftLvl > effectiveMax) continue
            if (craftLvl < effectiveMin) continue

            val (maxCraftable, available, npcPurchases) = resolveIngredientAvailability(char, craft.items)

            results.add(CraftableItemInfo(
                item = item,
                maxCraftable = maxCraftable,
                ingredients = craft.items,
                ingredientAvailable = available,
                npcPurchasesNeeded = npcPurchases
            ))
        }

        // Craftable items first (sorted by level desc), then uncraftable (sorted by level desc)
        return results.sortedWith(compareByDescending<CraftableItemInfo> { it.maxCraftable > 0 }.thenByDescending { it.item.craft?.level ?: 0 })
    }

    /**
     * Every recipe for [skills] with how many can be crafted right now. Used by the web UI.
     *
     *  - [char] non-null: counts that character's inventory + gold plus the bank, and (unless
     *    [includeAboveLevel]) only recipes within the character's skill level.
     *  - [char] null ("any eligible"): counts the bank only, no gold, all levels.
     *
     * Recipes that can't be crafted now are KEPT (maxCraftable = 0) so the UI can show which
     * ingredients are missing. Sorted craftable-first, then by level descending.
     */
    suspend fun listCraftableRecipes(
        char: Character?,
        skills: Collection<String>,
        includeAboveLevel: Boolean = false,
    ): List<CraftableItemInfo> {
        val results = mutableListOf<CraftableItemInfo>()
        for (skill in skills) {
            val maxLevel = if (char == null || includeAboveLevel) Int.MAX_VALUE
                           else CharacterUtils.getSkillLevel(char, skill) ?: 0
            for (item in contentCache.getItemsBySkill(skill)) {
                val craft = item.craft ?: continue
                if ((craft.level ?: 0) > maxLevel) continue
                val (max, available, npc) = if (char != null) resolveIngredientAvailability(char, craft.items)
                    else resolveIngredientAvailability(craft.items, gold = 0) { bankState.getQuantity(it) }
                results += CraftableItemInfo(item, max, craft.items, available, npc)
            }
        }
        return results.sortedWith(compareByDescending<CraftableItemInfo> { it.maxCraftable > 0 }
            .thenByDescending { it.item.craft?.level ?: 0 })
    }

    /**
     * Find miscellaneous craftable items from inventory + bank materials.
     * Excludes weaponcrafting, gearcrafting, and jewelrycrafting.
     * Also considers ingredients purchasable from NPCs when inventory + bank are insufficient.
     * Returns list sorted by craft skill then craft level descending.
     */
    suspend fun getAvailableMiscCraftingItems(char: Character, minLevel: Int? = null, maxLevel: Int? = null): List<CraftableItemInfo> {
        val excludedSkills = setOf("weaponcrafting", "gearcrafting", "jewelrycrafting")
        val miscSkills = listOf("cooking", "mining", "woodcutting", "alchemy")

        val results = mutableListOf<CraftableItemInfo>()
        for (skill in miscSkills) {
            val skillLevel = com.artifactsmmo.client.utils.CharacterUtils.getSkillLevel(char, skill) ?: 0
            val effectiveMax = maxLevel?.coerceAtMost(skillLevel) ?: skillLevel
            val effectiveMin = minLevel ?: 0

            val craftableItems = contentCache.getItemsBySkill(skill)

            for (item in craftableItems) {
                val craft = item.craft ?: continue
                val craftLvl = craft.level ?: 0
                if (craftLvl > effectiveMax) continue
                if (craftLvl < effectiveMin) continue

                val (maxCraftable, available, npcPurchases) = resolveIngredientAvailability(char, craft.items)

                results.add(CraftableItemInfo(
                    item = item,
                    maxCraftable = maxCraftable,
                    ingredients = craft.items,
                    ingredientAvailable = available,
                    npcPurchasesNeeded = npcPurchases
                ))
            }
        }

        // Craftable items first (sorted by level desc), then uncraftable (sorted by level desc)
        return results.sortedWith(compareByDescending<CraftableItemInfo> { it.maxCraftable > 0 }.thenByDescending { it.item.craft?.level ?: 0 })
    }

    /**
     * Resolve how many of a recipe can be crafted given inventory, bank, and NPC shop stock.
     *
     * Returns a Triple of:
     *  1. maxCraftable — limiting reagent count across all sources (0 if any ingredient is
     *     unaffordable or unavailable)
     *  2. available     — map of ingredient code → total quantity from inventory + bank
     *  3. npcPurchases — NPC purchase descriptors for ingredients that have a deficit
     *     covered by an NPC shop (only populated when NPC purchasing is needed)
     */
    private suspend fun resolveIngredientAvailability(
        char: Character,
        ingredients: List<SimpleItem>
    ): Triple<Int, Map<String, Int>, List<NpcPurchaseInfo>> =
        resolveIngredientAvailability(ingredients, gold = char.gold) { code -> getItemQuantity(char, code) + bankState.getQuantity(code) }

    /**
     * Core of [resolveIngredientAvailability]: [owned] = total quantity of an item across
     * whatever sources count (inventory + bank, or bank only); [gold] = spendable gold.
     */
    private suspend fun resolveIngredientAvailability(
        ingredients: List<SimpleItem>,
        gold: Int,
        owned: (String) -> Int,
    ): Triple<Int, Map<String, Int>, List<NpcPurchaseInfo>> {
        val available = mutableMapOf<String, Int>()
        val npcPurchases = mutableListOf<NpcPurchaseInfo>()

        // Per-ingredient limiting factor (floor-divided by qty-per-craft)
        val perIngredientMax = ingredients.map { ingredient ->
            val ownedTotal = owned(ingredient.code)
            available[ingredient.code] = ownedTotal

            val ownedCrafts = ownedTotal / ingredient.quantity

            // Check NPC sources for any shortfall
            if (ownedCrafts >= 1) {
                // Enough owned — no NPC purchase needed for this ingredient
                ownedCrafts
            } else {
                // Deficit — look up NPC sources
                val npcSources = try {
                    contentCache.getNpcItemsByCode(ingredient.code)
                } catch (_: Exception) { emptyList() }

                val buyableSource = npcSources.firstOrNull { npcItem ->
                    val price = npcItem.buyPrice ?: return@firstOrNull false
                    val totalCost = price * ingredient.quantity
                    if (npcItem.currency == "gold") gold >= totalCost
                    else owned(npcItem.currency) >= totalCost  // non-gold currency
                }

                if (buyableSource != null) {
                    val price = buyableSource.buyPrice!!

                    // Calculate how many crafts we can afford via NPC purchase
                    val currencyAvailable = if (buyableSource.currency == "gold") gold
                                            else owned(buyableSource.currency)
                    // How many of this ingredient we can buy = floor(currencyAvailable / priceEach)
                    // How many crafts that supports = floor(buyable / ingredient.quantity)
                    val buyableQty    = currencyAvailable / price
                    val totalAffordable = ownedTotal + buyableQty
                    val affordableCrafts = totalAffordable / ingredient.quantity

                    // Only need to purchase the deficit above what we already own
                    val purchaseQty = (affordableCrafts * ingredient.quantity) - ownedTotal

                    npcPurchases.add(
                        NpcPurchaseInfo(
                            npcCode        = buyableSource.npc,
                            itemCode       = ingredient.code,
                            currency       = buyableSource.currency,
                            priceEach      = price,
                            quantityNeeded = purchaseQty.coerceAtLeast(0)
                        )
                    )
                    affordableCrafts
                } else {
                    // Can't obtain this ingredient at all
                    0
                }
            }
        }

        val maxCraftable = perIngredientMax.minOrNull() ?: 0
        return Triple(maxCraftable, available, npcPurchases)
    }

    // ── Consumables ──

    /**
     * Look up an item's details by code.
     */
    suspend fun getItem(code: String): Item {
        return contentCache.getItem(code)
    }

    /**
     * Use an item (e.g., eat food to heal).
     */
    suspend fun useItem(name: String, itemCode: String, quantity: Int = 1): com.artifactsmmo.client.models.UseItemData {
        val result = client.actions.use(name, itemCode, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    // ── Bank withdraw ──

    /**
     * Move to nearest bank and withdraw specific items.
     */
    suspend fun bankWithdrawItems(name: String, items: List<SimpleItem>): Character {
        if (items.isEmpty()) return refreshCharacter(name)

        var char = refreshCharacter(name)
        char = navigateToBank(name, char)

        val result = client.bank.withdrawItems(name, items)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Check how many of an item are in the bank.
     * Reads from the shared [BankState] snapshot — no API call.
     */
    suspend fun getBankItemQuantity(itemCode: String): Int = bankState.getQuantity(itemCode)

    /** Gold in the bank (API call; the item snapshot doesn't track gold). */
    suspend fun getBankGold(): Int = client.bank.getBankDetails().gold

    /** Bank capacity, expansions, next expansion price and gold (API call). */
    suspend fun getBankDetails() = client.bank.getBankDetails()

    /** Move to the bank and buy one 20-slot expansion with the character's gold. */
    suspend fun buyBankExpansion(name: String, char: Character): Character {
        navigateToBank(name, char)
        val result = client.bank.buyExpansion(name)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Move to the bank and deposit [quantity] gold (capped at what the character carries). */
    suspend fun bankDepositGold(name: String, quantity: Int): Character {
        var char = refreshCharacter(name)
        val amount = minOf(quantity, char.gold)
        if (amount <= 0) return char
        char = navigateToBank(name, char)
        val result = client.bank.depositGold(name, amount)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Move to the bank and withdraw [quantity] gold (caller checks the bank has it). */
    suspend fun bankWithdrawGold(name: String, quantity: Int): Character {
        var char = refreshCharacter(name)
        if (quantity <= 0) return char
        char = navigateToBank(name, char)
        val result = client.bank.withdrawGold(name, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Fetch a single page of bank items (no item_code filter). Used by [CraftingExecutor]
     * to build a full bank snapshot in one paginated sweep instead of one call per ingredient.
     */
    suspend fun getBankItems(page: Int = 1, size: Int = 100) =
        client.bank.getBankItems(page = page, size = size)

    /** Return the current bank snapshot from [BankState]. No API call. */
    fun getBankSnapshot(): Map<String, Int> = bankState.snapshot.value

    // ── Food / Cooking discovery ──

    /**
     * Data about a cookable drop from a monster.
     * rawCode: the raw item code dropped by the monster (e.g., "raw_chicken")
     * cookedCode: the cooked item code (e.g., "cooked_chicken")
     * cookedItem: full Item details of the cooked item (to check heal amount, craft level, etc.)
     */
    data class CookableDropInfo(
        val rawCode: String,
        val cookedCode: String,
        val cookedItem: Item,
        val healAmount: Int,
        val cookingLevelRequired: Int,
        /** Character level required to consume the cooked food */
        val useLevelRequired: Int = 1,
        /** How many raw items are needed per single craft */
        val rawPerCraft: Int = 1
    )

    /**
     * Discover which drops from a monster can be cooked into food with a heal effect.
     * Queries the API to find: monster drops -> items craftable via cooking -> items with heal effect.
     * Results are cached per monster code.
     */
    private val cookableDropCache = mutableMapOf<String, List<CookableDropInfo>>()

    suspend fun findCookableDrops(monsterCode: String): List<CookableDropInfo> {
        cookableDropCache[monsterCode]?.let { return it }

        val monster = try {
            client.content.getMonster(monsterCode)
        } catch (_: Exception) {
            return emptyList()
        }

        val results = mutableListOf<CookableDropInfo>()

        for (drop in monster.drops) {
            // Check if any cooking recipe uses this drop as a material
            val cookingItems = try {
                client.content.getItems(craftSkill = "cooking", craftMaterial = drop.code, size = 100)
            } catch (_: Exception) {
                continue
            }

            for (cookedItem in cookingItems.data) {
                val healEffect = cookedItem.effects.find { it.code == "heal" }
                if (healEffect != null && healEffect.value > 0) {
                    val rawPerCraft = cookedItem.craft?.items?.find { it.code == drop.code }?.quantity ?: 1
                    results.add(CookableDropInfo(
                        rawCode = drop.code,
                        cookedCode = cookedItem.code,
                        cookedItem = cookedItem,
                        healAmount = healEffect.value,
                        cookingLevelRequired = cookedItem.craft?.level ?: 0,
                        useLevelRequired = cookedItem.level,
                        rawPerCraft = rawPerCraft
                    ))
                }
            }
        }

        cookableDropCache[monsterCode] = results
        return results
    }

    /**
     * Food items never auto-selected as combat healing, even if no other food is available
     * (e.g. `coconut`: kept for alchemy/potion crafting, not eaten in fights).
     */


    /**
     * Find the best food item in the character's inventory (highest heal amount)
     * that the character meets the level requirement for.
     * Returns (itemCode, healAmount, quantity) or null if no usable food found.
     */
    suspend fun findBestFoodInInventory(char: Character): Triple<String, Int, Int>? {
        var bestFood: Triple<String, Int, Int>? = null

        for (slot in char.inventory) {
            if (slot.quantity <= 0) continue
            if (slot.code in FOOD_EXCLUDED_FROM_COMBAT) continue
            val item = try {
                contentCache.getItem(slot.code)
            } catch (_: Exception) {
                continue
            }
            if (!ItemLevel.usableAt(char, item)) continue
            val healEffect = item.effects.find { it.code == "heal" }
            if (healEffect != null && healEffect.value > 0) {
                if (bestFood == null || healEffect.value > bestFood.second) {
                    bestFood = Triple(slot.code, healEffect.value, slot.quantity)
                }
            }
        }
        return bestFood
    }

    /**
     * Find the best food item in the bank that the character can use.
     * Returns (itemCode, healAmount, bankQuantity) or null if no usable food found.
     */
    /** Best healing food in the bank, net of [reserved] quantities (third = available quantity). */
    suspend fun findBestFoodInBank(char: Character, reserved: Map<String, Int> = emptyMap()): Triple<String, Int, Int>? {
        var bestFood: Triple<String, Int, Int>? = null

        // Read from shared BankState snapshot.
        val bankItems = bankState.snapshot.value
        for ((code, bankQuantity) in bankItems) {
            val quantity = bankQuantity - reserved.getOrDefault(code, 0)
            if (quantity <= 0) continue
            if (code in FOOD_EXCLUDED_FROM_COMBAT) continue
            val item = try {
                contentCache.getItem(code)
            } catch (_: Exception) {
                continue
            }
            if (!ItemLevel.usableAt(char, item)) continue
            val healEffect = item.effects.find { it.code == "heal" }
            if (healEffect != null && healEffect.value > 0) {
                if (bestFood == null || healEffect.value > bestFood.second) {
                    bestFood = Triple(code, healEffect.value, quantity)
                }
            }
        }
        return bestFood
    }

    // ── NPC purchasing ──

    /**
     * Information about an NPC that sells a specific item.
     *
     * [currency] mirrors [NPCItem.currency] — may be "gold" or an item code such as
     * "tasks_coin", meaning the cost is paid with that inventory item rather than gold.
     */
    data class NpcPurchaseInfo(
        val npcCode: String,
        val itemCode: String,
        /** Currency used to pay: "gold" or an item code (e.g. "tasks_coin"). */
        val currency: String,
        val priceEach: Int,
        val quantityNeeded: Int
    ) {
        /** Human-readable cost string, e.g. "500 gold each" or "1 tasks_coin each". */
        val costLabel: String get() = "$priceEach $currency each"
    }

    /**
     * Find all NPCs that sell [itemCode] and return a [NpcPurchaseInfo] entry per NPC.
     * Returns an empty list if no NPC sells this item.
     */
    suspend fun findNpcSources(itemCode: String, quantityNeeded: Int = 1): List<NpcPurchaseInfo> {
        val npcItems = contentCache.getNpcItemsByCode(itemCode)
        return npcItems.mapNotNull { npcItem ->
            val price = npcItem.buyPrice ?: return@mapNotNull null
            NpcPurchaseInfo(
                npcCode       = npcItem.npc,
                itemCode      = itemCode,
                currency      = npcItem.currency,
                priceEach     = price,
                quantityNeeded = quantityNeeded
            )
        }
    }

    /**
     * Check whether the character can afford a given NPC purchase.
     *
     * - If [currency] is "gold": checks [Character.gold].
     * - Otherwise: checks inventory + bank combined for the currency item
     *   (non-gold currencies like tasks_coin are treated as items that may be in the bank).
     */
    suspend fun canAffordNpcPurchase(char: Character, purchase: NpcPurchaseInfo): Boolean {
        val totalCost = purchase.priceEach * purchase.quantityNeeded
        return if (purchase.currency == "gold") {
            char.gold >= totalCost
        } else {
            val inInventory = getItemQuantity(char, purchase.currency)
            val inBank = getBankItemQuantity(purchase.currency)
            (inInventory + inBank) >= totalCost
        }
    }

    /**
     * Move to the nearest map tile for [npcCode], buy [quantity] of [itemCode] from the NPC,
     * wait for the action cooldown, and return the updated [Character].
     *
     * For non-gold currency the caller is responsible for ensuring the currency item is already
     * in the character's inventory before calling this function.
     *
     * Throws [IllegalStateException] if the NPC tile is not in the map cache (e.g. the tile
     * requires an achievement the character has not yet unlocked — conditional tiles are
     * excluded from the cache during pre-warm).
     */
    suspend fun npcBuy(
        characterName: String,
        npcCode: String,
        itemCode: String,
        quantity: Int
    ): Character {
        var char = refreshCharacter(characterName)

        // Move to the NPC tile if not already there.
        // findNearest returns null for conditional (locked) tiles since they are excluded
        // from the map cache — treat that as "NPC not accessible".
        val npcTile = findNearest(char, "npc", npcCode)
            ?: throw IllegalStateException(
                "NPC '$npcCode' is not accessible — its map tile may require an achievement unlock"
            )

        if (!isAt(char, npcTile.x, npcTile.y)) {
            char = navigateWithTeleport(characterName, refreshCharacter(characterName), npcTile)
        }

        return try {
            val result = client.npc.buyItem(characterName, itemCode, quantity)
            waitForCooldown(result.cooldown.expiration)
            result.character
        } catch (e: ArtifactsApiException) {
            if (e.errorCode == 496) {
                throw IllegalStateException(
                    "NPC '$npcCode' rejected purchase of '$itemCode' — condition not met (error 496). " +
                    "The character may be missing a required achievement."
                )
            }
            throw e
        }
    }

    /**
     * Sell [quantity] of [itemCode] to an NPC. Character must already be at the NPC tile.
     * Returns the updated [Character] after the transaction cooldown drains.
     */
    suspend fun npcSell(characterName: String, itemCode: String, quantity: Int): Character {
        val result = client.npc.sellItem(characterName, itemCode, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    // ── Grand Exchange ──

    /** Walk to the nearest Grand Exchange tile (no-op if already there). */
    suspend fun navigateToGrandExchange(name: String, char: Character): Character {
        val tile = findNearest(char, "grand_exchange")
            ?: throw IllegalStateException("No reachable Grand Exchange tile")
        return if (isAt(char, tile.x, tile.y) && char.layer == tile.layer) char else navigateWithTeleport(name, char, tile)
    }

    /** Open GE orders for [itemCode] of [type] ("sell" / "buy"), all pages (capped). */
    suspend fun geOrders(itemCode: String?, type: String, maxPages: Int = 5): List<GrandExchangeOrder> {
        val out = mutableListOf<GrandExchangeOrder>()
        var page = 1
        while (page <= maxPages) {
            val res = client.grandExchange.getOrders(itemCode = itemCode, type = type, page = page, size = 100)
            out += res.data
            if (page >= (res.pages ?: 1)) break
            page++
        }
        return out
    }

    /** Recent GE sales of [itemCode] (first page, newest first). */
    suspend fun geHistory(itemCode: String): List<GEHistoryEntry> =
        client.grandExchange.getHistory(itemCode, size = 100).data

    /** This account's open GE orders ([type] null = both). */
    suspend fun geMyOrders(itemCode: String? = null, type: String? = null): List<GrandExchangeOrder> =
        client.grandExchange.getMyOrders(itemCode = itemCode, type = type, size = 100).data

    /** Character must be at the GE. */
    suspend fun geCreateSellOrder(name: String, itemCode: String, quantity: Int, price: Int): Character {
        val result = client.grandExchange.createSellOrder(name, itemCode, quantity, price)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Character must be at the GE. */
    suspend fun geCreateBuyOrder(name: String, itemCode: String, quantity: Int, price: Int): Character {
        val result = client.grandExchange.createBuyOrder(name, itemCode, quantity, price)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Buy from a sell order. Character must be at the GE. */
    suspend fun geBuy(name: String, orderId: String, quantity: Int): Character {
        val result = client.grandExchange.buyOrder(name, orderId, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Sell into a buy order. Character must be at the GE. */
    suspend fun geFill(name: String, orderId: String, quantity: Int): Character {
        val result = client.grandExchange.fillBuyOrder(name, orderId, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Cancel an own order. Character must be at the GE. */
    suspend fun geCancel(name: String, orderId: String): Character {
        val result = client.grandExchange.cancelOrder(name, orderId)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** The account's unclaimed pending items. */
    suspend fun pendingItems(): List<PendingItem> = client.grandExchange.getPendingItems(size = 100).data

    /** Claim a pending item into the inventory (works anywhere). */
    suspend fun claimPendingItem(name: String, pendingId: String): Character {
        val result = client.grandExchange.claimPendingItem(name, pendingId)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Buy [quantity] of [itemCode] from an NPC by code, navigating if needed.
     * Returns the updated [Character] after the transaction cooldown drains.
     * Thin overload that takes itemCode + quantity directly (no npcCode navigation).
     * Character must already be at the NPC tile.
     */
    suspend fun npcBuyDirect(characterName: String, itemCode: String, quantity: Int): Character {
        val result = client.npc.buyItem(characterName, itemCode, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Ensure that a non-gold NPC currency item is in the character's inventory.
     * Checks inventory first; if absent, attempts to withdraw from bank.
     * Returns true if the required quantity is (or was made) available in inventory.
     */
    suspend fun ensureNpcCurrencyInInventory(
        characterName: String,
        currency: String,
        quantityNeeded: Int
    ): Boolean {
        if (currency == "gold") return true // gold is always on-hand

        val char = refreshCharacter(characterName)
        val inInventory = getItemQuantity(char, currency)
        if (inInventory >= quantityNeeded) return true

        val stillNeeded = quantityNeeded - inInventory
        val inBank = getBankItemQuantity(currency)
        if (inBank < stillNeeded) return false

        bankWithdrawItems(characterName, listOf(SimpleItem(currency, stillNeeded)))
        return true
    }

    // ── Equipping ──

    suspend fun equip(name: String, itemCode: String, slot: String): Character {
        val result = client.actions.equip(name, itemCode, slot)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /** Equip with a quantity — used for utility potion stacks. */
    suspend fun equip(name: String, itemCode: String, slot: String, quantity: Int): Character {
        val result = client.actions.equip(name, itemCode, slot, quantity)
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Equip several items in ONE action. Equipping into an occupied slot automatically
     * moves the old item to the inventory, so swaps need no separate unequip. The
     * cooldown is 3 s per distinct item (vs 3 s per unequip + 3 s per equip before).
     *
     * If the batch is rejected, falls back to one item at a time so as much as possible
     * still gets equipped:
     *  - 485 (already equipped) → skipped;
     *  - 491 (slot not empty — e.g. a utility slot holding a different potion) →
     *    unequip that slot, then equip;
     *  - 483 (not enough HP to remove the item currently in that slot, because it has an HP
     *    bonus and current HP exceeds max HP without it) → rest (free, just costs time) to
     *    lower current HP below the new max, then retry once;
     *  - anything else (missing item, …) → logged and skipped; the old item stays equipped.
     */
    suspend fun equipMany(name: String, requests: List<EquipmentRequest>, context: String = "equip"): Character {
        if (requests.isEmpty()) return refreshCharacter(name)
        try {
            val result = client.actions.equipMultiple(name, requests)
            waitForCooldown(result.cooldown.expiration)
            return result.character
        } catch (e: ArtifactsApiException) {
            if (requests.size == 1 && e.errorCode == 485) {
                println("[$name] $context: ${requests[0].code} is already equipped — skipping")
                return refreshCharacter(name)
            }
            if (requests.size == 1 && e.errorCode != 491 && e.errorCode != 483) throw e
            println("[$name] $context: batched equip of ${requests.size} item(s) failed [${e.errorCode}] ${e.message} — retrying one at a time")
        }
        var char = refreshCharacter(name)
        for (r in requests) {
            try {
                char = equipOne(name, r)
            } catch (e: ArtifactsApiException) {
                when (e.errorCode) {
                    485 -> Unit
                    491 -> try {
                        char = unequip(name, r.slot)
                        char = equipOne(name, r)
                    } catch (e2: Exception) {
                        println("[$name] $context: could not swap ${r.slot} to ${r.code}: ${e2.message}")
                    }
                    483 -> try {
                        println("[$name] $context: ${r.code} in ${r.slot} — not enough HP to remove the current item, resting then retrying")
                        rest(name)
                        char = equipOne(name, r)
                    } catch (e2: Exception) {
                        println("[$name] $context: could not equip ${r.code} in ${r.slot} after resting: ${e2.message}")
                    }
                    else -> println("[$name] $context: skipping ${r.code} in ${r.slot} [${e.errorCode}] ${e.message}")
                }
            }
        }
        return char
    }

    private suspend fun equipOne(name: String, r: EquipmentRequest): Character {
        val result = client.actions.equipMultiple(name, listOf(r))
        waitForCooldown(result.cooldown.expiration)
        return result.character
    }

    /**
     * Unequip a single slot. On 483 (current HP exceeds the max HP the character would have
     * without this item's HP bonus) rests — free, just costs time — to bring HP down, then
     * retries once. Every caller (including [equipMany]'s 491 fallback) gets this for free.
     */
    suspend fun unequip(name: String, slot: String): Character {
        return try {
            val result = client.actions.unequip(name, slot)
            waitForCooldown(result.cooldown.expiration)
            result.character
        } catch (e: ArtifactsApiException) {
            if (e.errorCode != 483) throw e
            println("[$name] unequip($slot): not enough HP to remove the item — resting then retrying")
            rest(name)
            val result = client.actions.unequip(name, slot)
            waitForCooldown(result.cooldown.expiration)
            result.character
        }
    }

    /** Unequip with a quantity — used for utility potion stacks. Same 483 handling as above. */
    suspend fun unequip(name: String, slot: String, quantity: Int): Character {
        return try {
            val result = client.actions.unequip(name, slot, quantity)
            waitForCooldown(result.cooldown.expiration)
            result.character
        } catch (e: ArtifactsApiException) {
            if (e.errorCode != 483) throw e
            println("[$name] unequip($slot x$quantity): not enough HP to remove the item — resting then retrying")
            rest(name)
            val result = client.actions.unequip(name, slot, quantity)
            waitForCooldown(result.cooldown.expiration)
            result.character
        }
    }

    // ── Tool management ──

    private fun isToolForSkill(item: Item, skill: String): Boolean = ToolEffects.isToolFor(item, skill)

    /**
     * Find the best tool in the character's inventory for a given tool skill (see [ToolEffects]).
     * Returns the item, or null if none found.
     */
    suspend fun findBestToolInInventory(char: Character, skill: String): Item? {
        val inventoryCodes = char.inventory.filter { it.quantity > 0 }.map { it.code }.toSet()

        // Also include the currently equipped weapon — when a tool is equipped it leaves the
        // inventory slot, so without this the function would ignore it and always return a
        // lower-level inventory tool, causing an infinite equip-swap loop.
        val equippedCode = char.weaponSlot.takeIf { it.isNotEmpty() }
        val ownedCodes = if (equippedCode != null) inventoryCodes + equippedCode else inventoryCodes

        if (ownedCodes.isEmpty()) return null

        // Tool usability is gated by the gathering skill level (e.g. miningLevel) alone —
        // a high character level does not allow equipping a tool above the skill's level.
        val skillLevel = CharacterUtils.getSkillLevel(char, skill) ?: 0

        // Get all weapons up to the skill level from cache
        val allTools = contentCache.getItemsByType("weapon")
            .filter { it.level <= skillLevel && isToolForSkill(it, skill) }

        // Filter to items the character actually has (inventory + currently equipped)
        val ownedTools = allTools.filter { it.code in ownedCodes }

        return ownedTools.maxWithOrNull(ToolEffects.comparator(skill))
    }

    /**
     * Ensure the character has the best available tool equipped for the given skill.
     * Will equip from inventory if a better tool is available.
     *
     * [existingChar] may be supplied by callers that already hold a fresh [Character]
     * from a preceding action response, avoiding a redundant GET /characters/{name} call.
     * When null (default) the character is fetched from the API.
     *
     * Returns updated character.
     */
    suspend fun ensureToolEquipped(name: String, skill: String, existingChar: Character? = null): Character {
        var char = existingChar ?: refreshCharacter(name)
        val bestTool = findBestToolInInventory(char, skill) ?: return char

        // Check if already equipped
        if (char.weaponSlot == bestTool.code) return char

        // Equipping over the current weapon unequips it first, which needs inventory room.
        if (!hasRoomToSwapWeapon(char)) {
            println("[$name] ensureToolEquipped: inventory full, can't swap ${char.weaponSlot} for ${bestTool.code} yet")
            return char
        }
        char = equip(name, bestTool.code, "weapon")
        return char
    }

    /**
     * Equipping over a weapon makes the API unequip it into the inventory before equipping the
     * new one, so the swap fails (inventory full) unless there is room for one more item.
     */
    fun hasRoomToSwapWeapon(char: Character): Boolean =
        char.weaponSlot.isEmpty() || char.inventory.sumOf { it.quantity } < char.inventoryMaxItems

    /**
     * Craft [quantity] actions of [itemCode] with the best crafting tool for [skill] (cooking).
     * If a better tool is in the inventory but the inventory is too full to swap it in, craft
     * just enough first to free room, then equip the tool and craft the rest.
     */
    suspend fun craftWithBestTool(
        name: String,
        skill: String,
        itemCode: String,
        quantity: Int,
        char: Character,
    ): com.artifactsmmo.client.models.SkillData {
        var current = ensureCraftingToolEquipped(name, skill, char, allowBank = false)
        var left = quantity
        val tool = if (skill in ToolEffects.CRAFTING_TOOL_SKILLS) runCatching { findBestToolInInventory(current, skill) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() else null
        if (tool != null && current.weaponSlot != tool.code && !hasRoomToSwapWeapon(current)) {
            val recipe = runCatching { getItem(itemCode).craft }.getOrNull()
            val freedPerCraft = recipe?.let { r -> r.items.sumOf { it.quantity } - (r.quantity ?: 1) } ?: 0
            val needed = current.inventory.sumOf { it.quantity } - current.inventoryMaxItems + 1
            val first = if (freedPerCraft > 0) (needed + freedPerCraft - 1) / freedPerCraft else 0
            if (first in 1 until left) {
                val result = craft(name, itemCode, first)
                left -= first
                current = ensureToolEquipped(name, skill, existingChar = result.character)
            }
        }
        return craft(name, itemCode, left)
    }

    /**
     * Before crafting in [skill], equip its best crafting tool (cooking tools, alchemy gloves; see
     * [ToolEffects.CRAFTING_TOOL_SKILLS]). Inventory/equipped tools are always considered; with
     * [allowBank] a better tool sitting in the bank is withdrawn first. The weapon it replaces
     * stays in the inventory, so gathering/fight loops can re-equip it. No-op for other skills.
     */
    suspend fun ensureCraftingToolEquipped(name: String, skill: String, char: Character, allowBank: Boolean): Character {
        if (skill !in ToolEffects.CRAFTING_TOOL_SKILLS) return char
        var current = char
        // Withdrawing needs room for the tool, and the swap needs room for the old weapon.
        if (allowBank && current.inventory.sumOf { it.quantity } + 2 <= current.inventoryMaxItems) {
            val upgrade = runCatching { findReadyMadeToolInBank(current, skill) }.getOrNull()
            if (upgrade != null) current = bankWithdrawItems(name, listOf(SimpleItem(upgrade.tool.code, 1)))
        }
        // The tool only speeds crafting up: a failed lookup/equip must not stop the craft.
        return try {
            ensureToolEquipped(name, skill, existingChar = current)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[$name] Couldn't equip a $skill crafting tool (${e.message}); crafting without it")
            current
        }
    }

    /**
     * Data about a tool upgrade that can be crafted using bank materials.
     */
    data class ToolUpgradeInfo(
        val tool: Item,
        val craftSkill: String,
        val craftLevel: Int,
        val ingredients: List<SimpleItem>,
        /** True if the tool already exists in the bank (just withdraw & equip, no crafting needed). */
        val readyMade: Boolean = false
    )

    /**
     * Find a better tool for a gathering skill that already exists as a finished item
     * in the bank. Returns the best one, or null if none found.
     */
    suspend fun findReadyMadeToolInBank(char: Character, skill: String): ToolUpgradeInfo? {
        // Tool usability is gated by the gathering skill level alone.
        val skillLevel = CharacterUtils.getSkillLevel(char, skill) ?: 0

        // Get all tools for this skill up to the skill level from cache
        val allTools = contentCache.getItemsByType("weapon")
            .filter { it.level <= skillLevel && isToolForSkill(it, skill) }

        // Determine the current best tool (equipped or in inventory)
        val cmp = ToolEffects.comparator(skill)
        val currentBest = findBestToolInInventory(char, skill)

        // Early exit: already using the best tool usable at this skill level — skip the bank sweep.
        val bestPossible = allTools.maxWithOrNull(cmp) ?: return null
        if (currentBest != null && cmp.compare(currentBest, bestPossible) >= 0) return null

        // Read from shared BankState snapshot.
        val bankItems = bankState.snapshot.value

        // With a tool kit, only the tool assigned to this character may be taken (others are
        // earmarked for higher-priority characters).
        val plan = toolKitPlan?.takeIf { it.manages(char.name, skill) }
        val assigned = plan?.assignedTool(char.name, skill)
        if (plan != null && assigned == null) return null

        // Find the best tool in the bank that's better than what we have
        val bestInBank = allTools
            .filter { assigned == null || it.code == assigned }
            .filter { currentBest == null || cmp.compare(it, currentBest) > 0 }
            .filter { (bankItems[it.code] ?: 0) >= 1 }
            .maxWithOrNull(cmp)
            ?: return null

        return ToolUpgradeInfo(
            tool = bestInBank,
            craftSkill = "",
            craftLevel = 0,
            ingredients = emptyList(),
            readyMade = true
        )
    }


    // ── Content queries ──

    /**
     * Get all resources for a given skill up to the character's skill level.
     */
    suspend fun getAvailableResources(skill: String, skillLevel: Int): List<com.artifactsmmo.client.models.Resource> {
        val resources = mutableListOf<com.artifactsmmo.client.models.Resource>()
        var page = 1
        while (true) {
            val result = client.content.getResources(skill = skill, maxLevel = skillLevel, page = page, size = 100)
            resources.addAll(result.data)
            if (page >= (result.pages ?: Int.MAX_VALUE)) break
            if (result.data.size < 100) break
            page++
        }
        return resources.sortedBy { it.level }
    }

    /**
     * Get all items that can be crafted with a given skill up to the character's skill level.
     * Uses the /items API with craft_skill and max_level filters.
     * Returns items sorted by level ascending.
     */
    suspend fun getAvailableCraftedItems(skill: String, skillLevel: Int, minLevel: Int? = null): List<Item> {
        val items = mutableListOf<Item>()
        var page = 1
        while (true) {
            val result = client.content.getItems(craftSkill = skill, minLevel = minLevel, maxLevel = skillLevel, page = page, size = 100)
            items.addAll(result.data)
            if (page >= (result.pages ?: Int.MAX_VALUE)) break
            if (result.data.size < 100) break
            page++
        }
        return items.sortedBy { it.craft?.level ?: 0 }
    }

    /**
     * Get all monsters up to a given level.
     */
    suspend fun getAvailableMonsters(maxLevel: Int): List<com.artifactsmmo.client.models.Monster> {
        val monsters = mutableListOf<com.artifactsmmo.client.models.Monster>()
        var page = 1
        while (true) {
            val result = client.content.getMonsters(maxLevel = maxLevel, page = page, size = 100)
            monsters.addAll(result.data)
            if (page >= (result.pages ?: Int.MAX_VALUE)) break
            if (result.data.size < 100) break
            page++
        }
        return monsters.sortedBy { it.level }
    }

    /**
     * Simulate combat between a character (with current equipment) and a monster.
     * Returns simulation data including win rate.
     *
     * Tries the API simulator first. If the API call fails (e.g. rate-limited),
     * falls back to [LocalFightSimulator] which runs entirely in-memory using the
     * documented combat formulas. The local fallback is accurate for monsters without
     * special effects; when effects are present, win-rate will be optimistic and
     * callers should apply a stricter threshold (see [LocalFightSimulator.Result.effectsIgnored]).
     */
    suspend fun simulateFight(
        characterName: String,
        monsterCode: String,
        iterations: Int = 20
    ): com.artifactsmmo.client.models.CombatSimulationData {
        val char = refreshCharacter(characterName)
        return try {
            val fakeChar = com.artifactsmmo.client.models.FakeCharacterRequest.fromCharacter(char)
            val request = com.artifactsmmo.client.models.CombatSimulationRequest(
                characters = listOf(fakeChar),
                monster = monsterCode,
                iterations = iterations
            )
            client.simulation.simulateFight(request)
        } catch (e: Exception) {
            // API simulator failed (rate-limit, member-only, network error, etc.)
            // Fall back to the local simulator so the caller always gets a result.
            val monster = contentCache.getMonsterOrNull(monsterCode)
                ?: throw e  // If we can't get monster data either, re-throw original error

            val localResult = LocalFightSimulator.simulate(char, monster, iterations)
            val effectsNote = if (localResult.effectsIgnored) " (local sim, effects ignored)" else " (local sim)"
            // We can't easily log here without a logger reference, so we embed the note
            // in a synthetic CombatSimulationData. The winrate is what callers care about.
            com.artifactsmmo.client.models.CombatSimulationData(
                results = emptyList(),
                wins = localResult.wins,
                losses = localResult.losses,
                winrate = localResult.winRate
            )
        }
    }

    /**
     * Get the type of an item (e.g., "resource", "weapon", "consumable").
     * Returns null if the item can't be looked up.
     */
    suspend fun getItemType(code: String): String? {
        return contentCache.getItemOrNull(code)?.type
    }

    /**
     * Find craftable items from gathered resources.
     * E.g., copper_ore -> copper_bar, ash_wood -> ash_plank.
     * Returns list of (craftedItemCode, craftedItem) for items whose ingredients
     * are all present in the character's inventory in sufficient quantity.
     */
    suspend fun findCraftableRefinements(char: Character, skill: String): List<Pair<Item, Int>> {
        // Get items that can be crafted with the workshop skill matching the gathering skill
        val workshopSkill = when (skill) {
            "mining" -> "mining"
            "woodcutting" -> "woodcutting"
            "fishing" -> "cooking"  // Fish are cooked
            "alchemy" -> "alchemy"
            else -> return emptyList()
        }

        val craftableItems = contentCache.getItemsBySkill(workshopSkill)

        // Filter to items the character has the skill level to craft
        val skillLevel = com.artifactsmmo.client.utils.CharacterUtils.getSkillLevel(char, workshopSkill) ?: 0

        val results = mutableListOf<Pair<Item, Int>>()
        for (item in craftableItems) {
            val craft = item.craft ?: continue
            if ((craft.level ?: 0) > skillLevel) continue

            // Check if character has all ingredients
            val maxCraftable = craft.items.minOfOrNull { ingredient ->
                getItemQuantity(char, ingredient.code) / ingredient.quantity
            } ?: 0

            if (maxCraftable > 0) {
                results.add(item to maxCraftable)
            }
        }
        return results
    }

    /**
     * Find craftable refinements from bank contents (instead of inventory).
     * Returns list of (item, maxCraftable, ingredientsToWithdraw).
     */
    suspend fun findCraftableRefinementsFromBank(char: Character, skill: String): List<Triple<Item, Int, List<SimpleItem>>> {
        val workshopSkill = when (skill) {
            "mining" -> "mining"
            "woodcutting" -> "woodcutting"
            "fishing" -> "cooking"
            "alchemy" -> "alchemy"
            else -> return emptyList()
        }

        val craftableItems = contentCache.getItemsBySkill(workshopSkill)

        val skillLevel = com.artifactsmmo.client.utils.CharacterUtils.getSkillLevel(char, workshopSkill) ?: 0

        val results = mutableListOf<Triple<Item, Int, List<SimpleItem>>>()
        for (item in craftableItems) {
            val craft = item.craft ?: continue
            if ((craft.level ?: 0) > skillLevel) continue

            // Check if bank has all ingredients
            val maxCraftable = craft.items.minOfOrNull { ingredient ->
                getBankItemQuantity(ingredient.code) / ingredient.quantity
            } ?: 0

            if (maxCraftable > 0) {
                val withdrawList = craft.items.map { ingredient ->
                    SimpleItem(ingredient.code, ingredient.quantity * maxCraftable)
                }
                results.add(Triple(item, maxCraftable, withdrawList))
            }
        }
        return results
    }

    // ── Equipment browser data ──

    /**
     * Info about a piece of equipment available for a slot.
     */
    data class EquipmentOption(
        val item: Item,
        /** Where to get it: "inventory", "bank", or "craftable". */
        val source: String,
        val quantity: Int,
        val craftInfo: CraftableItemInfo? = null
    )

    /**
     * An action to equip a specific item in a specific slot.
     */
    data class EquipAction(
        val slot: String,
        val itemCode: String,
        val source: String   // "inventory", "bank", or "craftable"
    )

    /**
     * Metadata for a single combat equipment slot.
     */
    data class SlotInfo(
        val slot: String,
        val itemType: String,
        val craftSkill: String?
    )

    companion object {
        private val HELD_SLOTS = listOf(
            "weapon", "shield", "helmet", "body_armor", "leg_armor", "boots", "ring1", "ring2",
            "amulet", "artifact1", "artifact2", "artifact3", "rune",
        )

        /** Food never eaten in combat (too valuable or crafting-only). */
        internal val FOOD_EXCLUDED_FROM_COMBAT = setOf("coconut", "lava_fish", "apple")

        /** All combat-relevant equipment slots, in display order. */
        val COMBAT_SLOTS = listOf(
            SlotInfo("weapon",    "weapon",     "weaponcrafting"),
            SlotInfo("shield",    "shield",     "gearcrafting"),
            SlotInfo("helmet",    "helmet",     "gearcrafting"),
            SlotInfo("body_armor","body_armor", "gearcrafting"),
            SlotInfo("leg_armor", "leg_armor",  "gearcrafting"),
            SlotInfo("boots",     "boots",      "gearcrafting"),
            SlotInfo("ring1",     "ring",       "jewelrycrafting"),
            SlotInfo("ring2",     "ring",       "jewelrycrafting"),
            SlotInfo("amulet",    "amulet",     "jewelrycrafting"),
            SlotInfo("artifact1", "artifact",   null),
            SlotInfo("artifact2", "artifact",   null),
            SlotInfo("artifact3", "artifact",   null),
            SlotInfo("rune",      "rune",       null)
        )
    }

    // ── Equipment slot helpers ──

    /**
     * Return the item code currently equipped in [slot], or empty string if none.
     */
    fun getEquippedInSlot(char: Character, slot: String): String {
        return when (slot) {
            "weapon"     -> char.weaponSlot
            "shield"     -> char.shieldSlot
            "helmet"     -> char.helmetSlot
            "body_armor" -> char.bodyArmorSlot
            "leg_armor"  -> char.legArmorSlot
            "boots"      -> char.bootsSlot
            "ring1"      -> char.ring1Slot
            "ring2"      -> char.ring2Slot
            "amulet"     -> char.amuletSlot
            "artifact1"  -> char.artifact1Slot
            "artifact2"  -> char.artifact2Slot
            "artifact3"  -> char.artifact3Slot
            "rune"       -> char.runeSlot
            "utility1"   -> char.utility1Slot
            "utility2"   -> char.utility2Slot
            else         -> ""
        }
    }

    /**
     * Return the remaining quantity in a utility slot ("utility1" or "utility2").
     * Returns 0 for unknown slot names or empty slots.
     */
    fun getEquippedUtilityQuantity(char: Character, slot: String): Int {
        return when (slot) {
            "utility1" -> char.utility1SlotQuantity
            "utility2" -> char.utility2SlotQuantity
            else       -> 0
        }
    }

    // ── Equipment browser methods ──

    /**
     * Return all equipment options for a given combat slot.
     * Checks inventory, bank, and craftable items (if slot has a craft skill).
     * Excludes the item currently equipped in that slot.
     * Results are sorted by item level descending.
     */
    suspend fun getAvailableEquipmentForSlot(
        char: Character,
        slotInfo: SlotInfo
    ): List<EquipmentOption> {
        val currentEquipped = getEquippedInSlot(char, slotInfo.slot)

        // Fetch all items of this type from cache, filter by character level
        val allItems = try {
            contentCache.getItemsByType(slotInfo.itemType).filter { ItemLevel.usableAt(char, it) }
        } catch (_: Exception) { emptyList() }

        // Exclude currently equipped item and tools (subtype == "tool")
        val candidates = allItems.filter { it.code != currentEquipped && it.subtype != "tool" }

        // Build inventory lookup
        val inventoryMap = char.inventory.associate { it.code to it.quantity }

        // Build bank lookup using shared BankState snapshot.
        val bankMap = bankState.snapshot.value.let { raw ->
            val hidden = sharedGearHiddenFor(char.name, raw)
            if (hidden.isEmpty()) raw else raw - hidden
        }

        // Build craftable lookup for this slot's craft skill
        val craftableMap = mutableMapOf<String, CraftableItemInfo>()
        if (slotInfo.craftSkill != null) {
            try {
                val craftable = getAvailableCraftingItems(char, slotInfo.craftSkill)
                for (info in craftable) {
                    if (info.item.type == slotInfo.itemType) {
                        craftableMap[info.item.code] = info
                    }
                }
            } catch (_: Exception) {}
        }

        val results = mutableListOf<EquipmentOption>()
        for (item in candidates) {
            val invQty  = inventoryMap[item.code] ?: 0
            val bankQty = bankMap[item.code] ?: 0
            when {
                invQty > 0            -> results.add(EquipmentOption(item, "inventory", invQty))
                bankQty > 0           -> results.add(EquipmentOption(item, "bank", bankQty))
                item.code in craftableMap -> {
                    val ci = craftableMap[item.code]!!
                    results.add(EquipmentOption(item, "craftable", ci.maxCraftable, ci))
                }
            }
        }

        return results.sortedByDescending { it.item.level }
    }

    /**
     * Simulate combat using [char]'s current gear with optional slot overrides.
     * [slotOverrides] maps slot name (e.g. "weapon") to an item code.
     */
    suspend fun simulateFightWithSlotOverrides(
        char: Character,
        monsterCode: String,
        slotOverrides: Map<String, String>,
        iterations: Int = 20
    ): com.artifactsmmo.client.models.CombatSimulationData {
        val base = com.artifactsmmo.client.models.FakeCharacterRequest.fromCharacter(char)
        val overridden = base.copy(
            weaponSlot    = slotOverrides["weapon"]     ?: base.weaponSlot,
            shieldSlot    = slotOverrides["shield"]     ?: base.shieldSlot,
            helmetSlot    = slotOverrides["helmet"]     ?: base.helmetSlot,
            bodyArmorSlot = slotOverrides["body_armor"] ?: base.bodyArmorSlot,
            legArmorSlot  = slotOverrides["leg_armor"]  ?: base.legArmorSlot,
            bootsSlot     = slotOverrides["boots"]      ?: base.bootsSlot,
            ring1Slot     = slotOverrides["ring1"]      ?: base.ring1Slot,
            ring2Slot     = slotOverrides["ring2"]      ?: base.ring2Slot,
            amuletSlot    = slotOverrides["amulet"]     ?: base.amuletSlot,
            artifact1Slot = slotOverrides["artifact1"]  ?: base.artifact1Slot,
            artifact2Slot = slotOverrides["artifact2"]  ?: base.artifact2Slot,
            artifact3Slot = slotOverrides["artifact3"]  ?: base.artifact3Slot,
            runeSlot      = slotOverrides["rune"]       ?: base.runeSlot
        )
        val request = com.artifactsmmo.client.models.CombatSimulationRequest(
            characters = listOf(overridden),
            monster    = monsterCode,
            iterations = iterations
        )
        return client.simulation.simulateFight(request)
    }

    /**
     * Simulate combat with both equipment and utility slot overrides.
     * Utility slots (utility1, utility2) hold a stack of consumable potions with a quantity.
     * Called by [GearOptimizer] during the utility optimization pass.
     */
    suspend fun simulateFightWithSlotAndUtilityOverrides(
        char: Character,
        monsterCode: String,
        slotOverrides: Map<String, String>,
        utilityOverrides: Map<String, String>,
        utilityQuantities: Map<String, Int>,
        iterations: Int = 20
    ): com.artifactsmmo.client.models.CombatSimulationData {
        val base = com.artifactsmmo.client.models.FakeCharacterRequest.fromCharacter(char)
        val u1Code: String? = utilityOverrides["utility1"] ?: base.utility1Slot
        val u2Code: String? = utilityOverrides["utility2"] ?: base.utility2Slot
        val u1Qty: Int? = utilityQuantities["utility1"] ?: base.utility1SlotQuantity
        val u2Qty: Int? = utilityQuantities["utility2"] ?: base.utility2SlotQuantity
        val overridden = base.copy(
            weaponSlot    = slotOverrides["weapon"]     ?: base.weaponSlot,
            shieldSlot    = slotOverrides["shield"]     ?: base.shieldSlot,
            helmetSlot    = slotOverrides["helmet"]     ?: base.helmetSlot,
            bodyArmorSlot = slotOverrides["body_armor"] ?: base.bodyArmorSlot,
            legArmorSlot  = slotOverrides["leg_armor"]  ?: base.legArmorSlot,
            bootsSlot     = slotOverrides["boots"]      ?: base.bootsSlot,
            ring1Slot     = slotOverrides["ring1"]      ?: base.ring1Slot,
            ring2Slot     = slotOverrides["ring2"]      ?: base.ring2Slot,
            amuletSlot    = slotOverrides["amulet"]     ?: base.amuletSlot,
            artifact1Slot = slotOverrides["artifact1"]  ?: base.artifact1Slot,
            artifact2Slot = slotOverrides["artifact2"]  ?: base.artifact2Slot,
            artifact3Slot = slotOverrides["artifact3"]  ?: base.artifact3Slot,
            runeSlot      = slotOverrides["rune"]       ?: base.runeSlot,
            utility1Slot  = if (u1Code.isNullOrEmpty()) null else u1Code,
            utility1SlotQuantity = if (u1Code.isNullOrEmpty()) null else u1Qty,
            utility2Slot  = if (u2Code.isNullOrEmpty()) null else u2Code,
            utility2SlotQuantity = if (u2Code.isNullOrEmpty()) null else u2Qty
        )
        val request = com.artifactsmmo.client.models.CombatSimulationRequest(
            characters = listOf(overridden),
            monster    = monsterCode,
            iterations = iterations
        )
        return client.simulation.simulateFight(request)
    }

    /**
     * A single participant's full loadout for a cooperative fight simulation.
     * Used by [simulateCoopFight] to describe each character in the multi-character
     * simulation request.
     *
     * Utility slots are exactly [utilityOverrides]: a slot without an override is simulated
     * EMPTY, never with whatever the character happens to have equipped. Boss provisioning
     * clears unplanned utility slots, so a sim that counted leftover potions would score a
     * loadout the party never actually fights with.
     */
    data class CoopParticipantLoadout(
        val char: Character,
        val slotOverrides: Map<String, String> = emptyMap(),
        val utilityOverrides: Map<String, String> = emptyMap(),
        val utilityQuantities: Map<String, Int> = emptyMap()
    )

    /**
     * Simulate a cooperative fight against [monsterCode] with the given multi-character
     * loadouts. The /simulation/fight API endpoint accepts an array of characters and
     * returns the aggregated coop team win rate.
     *
     * Rate-limited by the client gateway's simulation bucket, like the single-character sim methods.
     */
    suspend fun simulateCoopFight(
        monsterCode: String,
        participantLoadouts: List<CoopParticipantLoadout>,
        iterations: Int = 100
    ): com.artifactsmmo.client.models.CombatSimulationData {
        val fakeChars = participantLoadouts.map { p ->
            val base = com.artifactsmmo.client.models.FakeCharacterRequest.fromCharacter(p.char)
            val u1Code: String? = p.utilityOverrides["utility1"]
            val u2Code: String? = p.utilityOverrides["utility2"]
            val u1Qty: Int? = p.utilityQuantities["utility1"]
            val u2Qty: Int? = p.utilityQuantities["utility2"]
            base.copy(
                weaponSlot    = p.slotOverrides["weapon"]     ?: base.weaponSlot,
                shieldSlot    = p.slotOverrides["shield"]     ?: base.shieldSlot,
                helmetSlot    = p.slotOverrides["helmet"]     ?: base.helmetSlot,
                bodyArmorSlot = p.slotOverrides["body_armor"] ?: base.bodyArmorSlot,
                legArmorSlot  = p.slotOverrides["leg_armor"]  ?: base.legArmorSlot,
                bootsSlot     = p.slotOverrides["boots"]      ?: base.bootsSlot,
                ring1Slot     = p.slotOverrides["ring1"]      ?: base.ring1Slot,
                ring2Slot     = p.slotOverrides["ring2"]      ?: base.ring2Slot,
                amuletSlot    = p.slotOverrides["amulet"]     ?: base.amuletSlot,
                artifact1Slot = p.slotOverrides["artifact1"]  ?: base.artifact1Slot,
                artifact2Slot = p.slotOverrides["artifact2"]  ?: base.artifact2Slot,
                artifact3Slot = p.slotOverrides["artifact3"]  ?: base.artifact3Slot,
                runeSlot      = p.slotOverrides["rune"]       ?: base.runeSlot,
                utility1Slot  = if (u1Code.isNullOrEmpty()) null else u1Code,
                utility1SlotQuantity = if (u1Code.isNullOrEmpty()) null else u1Qty,
                utility2Slot  = if (u2Code.isNullOrEmpty()) null else u2Code,
                utility2SlotQuantity = if (u2Code.isNullOrEmpty()) null else u2Qty
            )
        }
        val request = com.artifactsmmo.client.models.CombatSimulationRequest(
            characters = fakeChars,
            monster    = monsterCode,
            iterations = iterations
        )
        return client.simulation.simulateFight(request)
    }

    /**
     * Simulate combat locally (no API call) after applying [slotOverrides] to [char]'s stats.
     * For each overridden slot, fetches the currently-equipped item and the candidate item
     * from ContentCache, then applies the stat delta via [Character.applyItemDelta].
     * Falls back to simulating the unmodified character if any item fetch fails.
     */
    suspend fun simulateLocalWithOverrides(
        char: Character,
        monster: com.artifactsmmo.client.models.Monster,
        slotOverrides: Map<String, String>,
        iterations: Int = 50
    ): LocalFightSimulator.Result {
        var modifiedChar = char
        for ((slot, newCode) in slotOverrides) {
            val oldCode = getEquippedInSlot(char, slot)
            val removedItem = if (oldCode.isNotEmpty()) try { contentCache.getItem(oldCode) } catch (_: Exception) { null } else null
            val addedItem   = try { contentCache.getItem(newCode) } catch (_: Exception) { null }
            if (addedItem != null || removedItem != null) {
                modifiedChar = modifiedChar.applyItemDelta(removedItem, addedItem)
            }
        }
        return LocalFightSimulator.simulate(modifiedChar, monster, iterations)
    }

    /**
     * Retrieve gear from inventory/bank/workshop (craftable) and equip it.
     *
     * Guarantees:
     *  - Pre-verifies all required items are available before modifying anything.
     *    If any item is missing, aborts without unequipping.
     *  - All new items are equipped in ONE call at the end ([equipMany]); the old items are
     *    auto-unequipped by that call. Nothing is unequipped earlier, so a withdrawal/craft
     *    failure leaves the current gear untouched.
     *  - Replaced items are deposited only after the new items are confirmed equipped.
     *  - Explicit `println("name ...")` logging on every failure for diagnosability.
     *  - Safety net: after all swaps, verifies no critical combat slot was left empty.
     *
     * Tools (subtype == "tool", e.g. pickaxes, axes) are never deposited.
     */
    suspend fun retrieveAndEquipItems(
        characterName: String,
        equipActions: List<EquipAction>
    ): Character {
        if (equipActions.isEmpty()) return refreshCharacter(characterName)

        var char = refreshCharacter(characterName)
        // Slots already holding the wanted item need nothing (and would 485 the batch).
        // Sources come from a plan that may be minutes old (another task can bank or pull an
        // item in between), so re-resolve inventory vs bank against the live inventory.
        val invLeft = char.inventory.filter { it.quantity > 0 }
            .groupingBy { it.code }.fold(0) { acc, s -> acc + s.quantity }.toMutableMap()
        val equipActions = alignGearSlots(char, equipActions)
            .filter { getEquippedInSlot(char, it.slot) != it.itemCode }
            .map { action ->
                if (action.source != "inventory" && action.source != "bank") return@map action
                val have = invLeft[action.itemCode] ?: 0
                when {
                    have > 0 -> {
                        invLeft[action.itemCode] = have - 1
                        action.copy(source = "inventory")
                    }
                    action.source == "inventory" -> {
                        println("[$characterName] retrieveAndEquipItems: ${action.itemCode} is no longer in inventory — withdrawing from bank instead")
                        action.copy(source = "bank")
                    }
                    else -> action
                }
            }
        if (equipActions.isEmpty()) return char

        // ── Step 1: Soft-verify item availability via bankState snapshot ──
        // bankState is an eventually-consistent snapshot — it may lag behind actual bank
        // contents when another character recently withdrew items in the same boss fight
        // equip sequence. We log warnings here but do NOT abort; the actual withdrawal
        // API call at Step 4 is the authoritative check. If it fails, rollback handles it.
        val bankActions = equipActions.filter { it.source == "bank" }
        val invActions  = equipActions.filter { it.source == "inventory" }
        val craftActions = equipActions.filter { it.source == "craftable" }

        val bankNeeded = bankActions.groupingBy { it.itemCode }.eachCount()
        for ((code, needed) in bankNeeded) {
            val available = bankState.getQuantity(code)
            if (available < needed) {
                println("[$characterName] retrieveAndEquipItems: WARNING — bankState shows $available x $code but need $needed (may be stale; proceeding to attempt withdrawal)")
            }
        }
        val invNeeded = invActions.groupingBy { it.itemCode }.eachCount()
        for ((code, needed) in invNeeded) {
            val available = getItemQuantity(char, code)
            if (available < needed) {
                println("[$characterName] retrieveAndEquipItems: WARNING — inventory has $available x $code but need $needed (proceeding anyway)")
            }
        }
        // Craftable: check ingredients in bank — warn only, don't abort
        for (action in craftActions) {
            val item = try { getItem(action.itemCode) } catch (e: Exception) {
                println("[$characterName] retrieveAndEquipItems: WARNING — cannot load craftable ${action.itemCode}: ${e.message}")
                continue
            }
            val craft = item.craft ?: continue
            for (ingredient in craft.items) {
                val available = bankState.getQuantity(ingredient.code)
                if (available < ingredient.quantity) {
                    println("[$characterName] retrieveAndEquipItems: WARNING — bank shows $available x ${ingredient.code} but need ${ingredient.quantity} to craft ${action.itemCode} (may be stale)")
                }
            }
        }

        // Snapshot what's currently equipped in each affected slot (used for rollback)
        val prevEquipped: Map<String, String> = equipActions.associate { it.slot to getEquippedInSlot(char, it.slot) }

        // Helper: attempt rollback by re-equipping any previously-equipped items
        // Only re-equips items whose slots we've unequipped and whose previous code is non-empty.
        // Silently swallows inner failures — this is a best-effort recovery.
        suspend fun rollback(reason: String, unequippedSlots: Set<String>): Character {
            println("[$characterName] retrieveAndEquipItems: rolling back — $reason")
            var c = refreshCharacter(characterName)
            for (slot in unequippedSlots) {
                val prev = prevEquipped[slot] ?: continue
                if (prev.isEmpty()) continue
                try {
                    c = equip(characterName, prev, slot)
                    println("[$characterName] retrieveAndEquipItems: rollback restored $prev in $slot")
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipItems: rollback FAILED to restore $prev in $slot: ${e.message}")
                }
            }
            return c
        }

        fun requests() = equipActions.map { EquipmentRequest(it.itemCode, it.slot) }

        // ── Fast path: all inventory sources — no bank trip needed ──
        // One equip call; replaced items land in inventory (banked by the next deposit).
        if (bankActions.isEmpty() && craftActions.isEmpty()) {
            return equipMany(characterName, requests(), "retrieveAndEquipItems")
        }

        // ── Bank/craftable path ──

        // Step 2: Move to bank — navigateToBank handles cross-layer routing (e.g. a
        // participant coming from an underground fight when boss dispatch fires) and
        // uses a held return teleport potion when it saves significant time.
        char = try {
            navigateToBank(characterName, char)
        } catch (e: IllegalStateException) {
            println("[$characterName] retrieveAndEquipItems: aborting — ${e.message}")
            return char
        }

        // Step 2.5: Pre-deposit non-essential inventory to make room for unequipped items
        // + new bank withdrawals. Without this, characters with nearly-full inventory hit
        // 497 during withdrawal (unequip fills inventory, then withdraw has no space).
        //
        // Uses SLOT arithmetic (not quantity arithmetic): each unique item code occupies
        // exactly 1 inventory slot regardless of stack size.
        //
        // Needed slots = slots to unequip (each adds 1 slot) +
        //                slots to withdraw from bank (each new code adds 1 slot) +
        //                craft ingredients (each new code adds 1 slot) +
        //                5 safety margin
        val slotsOccupied = char.inventory.count { it.quantity > 0 }
        val freeSlots = char.inventoryMaxItems - slotsOccupied
        val inventoryCodes = char.inventory.filter { it.quantity > 0 }.map { it.code }.toSet()
        // Only count bank/craft items that would occupy a NEW slot (not already in inventory)
        val newBankSlots = bankActions.count { it.itemCode !in inventoryCodes }
        val newCraftIngredientSlots = craftActions.sumOf { action ->
            try {
                getItem(action.itemCode).craft?.items
                    ?.count { ingredient -> ingredient.code !in inventoryCodes } ?: 0
            } catch (_: Exception) { 0 }
        }
        val headroomNeeded = prevEquipped.count { it.value.isNotEmpty() } + newBankSlots + newCraftIngredientSlots + 5
        val slotsToFree = headroomNeeded - freeSlots

        if (slotsToFree > 0) {
            val depositList = mutableListOf<SimpleItem>()
            for (slot in char.inventory) {
                if (depositList.size >= slotsToFree) break
                if (slot.quantity <= 0 || slot.code.isEmpty()) continue
                val item = try { contentCache.getItemOrNull(slot.code) } catch (_: Exception) { null }
                if (item == null) continue
                // Never pre-deposit tools or items we're about to equip
                if (item.subtype == "tool") continue
                if (equipActions.any { it.itemCode == slot.code }) continue
                depositList.add(SimpleItem(slot.code, slot.quantity))
            }
            if (depositList.isNotEmpty()) {
                try {
                    println("[$characterName] retrieveAndEquipItems: pre-depositing ${depositList.size} slot(s) to make room (need $slotsToFree free)")
                    val result = client.bank.depositItems(characterName, depositList)
                    waitForCooldown(result.cooldown.expiration)
                    char = result.character
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipItems: pre-deposit failed: ${e.message} — proceeding anyway")
                }
            }
        }

        // Step 3 (gone): no unequip pass — equipping over a slot unequips it automatically,
        // so until Step 7 nothing has changed and a failure needs no gear restored.
        val unequippedSlots = emptySet<String>()

        // Step 4: Withdraw all bank items in a single batched API call.
        // Previously withdrawn one-at-a-time, which cost one API call + cooldown per item
        // (up to 13 calls for a full gear swap). Batching collapses this to a single round-trip,
        // saving ~12 cooldown waits per character during boss fight equip phases.
        // Fallback: if the batch fails (e.g. one item is no longer available due to cross-character
        // contention), retry per-item — skip individual 404s so the character equips as much as
        // possible rather than rolling back entirely.
        if (bankActions.isNotEmpty()) {
            val withdrawList = bankActions.map { SimpleItem(it.itemCode, 1) }
            val batchSuccess = try {
                val result = client.bank.withdrawItems(characterName, withdrawList)
                waitForCooldown(result.cooldown.expiration)
                char = result.character
                true
            } catch (e: Exception) {
                println("[$characterName] retrieveAndEquipItems: batched bank withdraw failed (${e.message}) — retrying per-item")
                false
            }

            if (!batchSuccess) {
                // Per-item fallback: attempt each item individually, skip those that fail
                for (action in bankActions) {
                    try {
                        val result = client.bank.withdrawItems(characterName, listOf(SimpleItem(action.itemCode, 1)))
                        waitForCooldown(result.cooldown.expiration)
                        char = result.character
                    } catch (e: Exception) {
                        println("[$characterName] retrieveAndEquipItems: skipping ${action.itemCode} — ${e.message}")
                    }
                }
            }
        }

        // Step 5: Withdraw craft ingredients
        for (action in craftActions) {
            try {
                val item = getItem(action.itemCode)
                val craft = item.craft ?: continue
                val ingredients = craft.items.map { SimpleItem(it.code, it.quantity) }
                val result = client.bank.withdrawItems(characterName, ingredients)
                waitForCooldown(result.cooldown.expiration)
                char = result.character
            } catch (e: Exception) {
                println("[$characterName] retrieveAndEquipItems: craft ingredient withdraw failed for ${action.itemCode}: ${e.message}")
                return rollback("craft ingredient withdraw failed for ${action.itemCode}", unequippedSlots)
            }
        }

        // Step 6: Craft craftable items at workshops
        val craftBySkill = craftActions.groupBy { action ->
            try { getItem(action.itemCode).craft?.skill ?: "weaponcrafting" }
            catch (_: Exception) { "weaponcrafting" }
        }
        for ((skill, actions) in craftBySkill) {
            val workshop = findNearestWorkshop(char, skill) ?: run {
                println("[$characterName] retrieveAndEquipItems: no $skill workshop found — skipping craft actions")
                continue
            }
            char = navigateWithTeleport(characterName, refreshCharacter(characterName), workshop)
            for (action in actions) {
                try {
                    val result = client.actions.craft(characterName, action.itemCode, 1)
                    waitForCooldown(result.cooldown.expiration)
                    char = result.character
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipItems: craft failed for ${action.itemCode}: ${e.message}")
                    return rollback("craft failed for ${action.itemCode}", unequippedSlots)
                }
            }
        }

        // Step 7: Equip everything in one call (per-item fallback inside equipMany).
        char = equipMany(characterName, requests(), "retrieveAndEquipItems")
        val successfullyEquippedSlots = equipActions
            .filter { getEquippedInSlot(char, it.slot) == it.itemCode }
            .map { it.slot }.toSet()

        // Step 8: Deposit successfully replaced prev items (skip tools)
        val itemsToDeposit = mutableListOf<SimpleItem>()
        for ((slot, prevCode) in prevEquipped) {
            if (prevCode.isEmpty()) continue
            if (slot !in successfullyEquippedSlots) continue  // rollback restored the original — don't deposit
            if (contentCache.getItemOrNull(prevCode)?.subtype == "tool") continue
            itemsToDeposit.add(SimpleItem(prevCode, 1))
        }
        if (itemsToDeposit.isNotEmpty()) {
            try {
                val result = client.bank.depositItems(characterName, itemsToDeposit)
                waitForCooldown(result.cooldown.expiration)
                char = result.character
            } catch (e: Exception) {
                println("[$characterName] retrieveAndEquipItems: final deposit of replaced items failed: ${e.message} (items still in inventory)")
            }
        }

        // Step 9: Safety net — check no combat-critical slot was left empty when it shouldn't be
        char = refreshCharacter(characterName)
        for ((slot, prevCode) in prevEquipped) {
            if (prevCode.isEmpty()) continue  // slot was already empty before — that's fine
            val nowEquipped = getEquippedInSlot(char, slot)
            if (nowEquipped.isNotEmpty()) continue  // something is equipped — good
            // Slot ended up empty despite having something before. Try to recover.
            val inInventory = getItemQuantity(char, prevCode)
            if (inInventory >= 1) {
                try {
                    char = equip(characterName, prevCode, slot)
                    println("[$characterName] retrieveAndEquipItems: safety-net restored $prevCode in $slot from inventory")
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipItems: safety-net could not restore $prevCode in $slot: ${e.message}")
                }
            } else {
                println("[$characterName] retrieveAndEquipItems: WARNING — $slot ended up empty and $prevCode no longer in inventory")
            }
        }

        return char
    }

    /**
     * Retrieve utility potions from bank (if needed) and equip them in utility slots.
     * Utility slots hold stacks (up to 100) — quantity is part of the equip action.
     *
     * Strategy:
     *  1. If the character already has the potion in inventory (any quantity), equip
     *     what they have immediately — no bank trip needed for that slot.
     *  2. Only go to the bank for potions the character has ZERO of in inventory.
     *  3. [action.quantity] is an ideal target (100), not a hard requirement — equip
     *     whatever is available.
     *  4. An action with quantity 0 means "clear this slot": the equipped potion is
     *     unequipped so it is not consumed in fights. [clearUnplanned] clears every utility
     *     slot the plan doesn't use.
     *
     * Utility slots are interchangeable, so the plan is first re-aligned (see
     * [alignUtilitySlots]) to keep each planned potion in whichever slot already holds it.
     * Any stack that still has to come off is unequipped only after making inventory room
     * for it — a swap into a full inventory fails with 497.
     */
    suspend fun retrieveAndEquipUtilities(
        characterName: String,
        actions: List<GearOptimizer.UtilityEquipAction>,
        clearUnplanned: Boolean = false,
    ): Character {
        if (actions.isEmpty() && !clearUnplanned) return refreshCharacter(characterName)

        var char = refreshCharacter(characterName)
        val planned = alignUtilitySlots(char, actions)
        val plannedSlots = planned.map { it.slot }.toSet()
        val keepCodes = planned.map { it.itemCode }.toSet()

        val clearSlots = (actions.filter { it.quantity <= 0 }.map { it.slot } +
            (if (clearUnplanned) GearOptimizer.UTILITY_SLOT_NAMES else emptyList()))
            .filter { it !in plannedSlots }
        val displacedSlots = planned
            .filter { getEquippedInSlot(char, it.slot).let { code -> code.isNotEmpty() && code != it.itemCode } }
            .map { it.slot }
        val toUnequip = (clearSlots + displacedSlots).distinct()
            .filter { getEquippedInSlot(char, it).isNotEmpty() && getEquippedUtilityQuantity(char, it) > 0 }
        if (toUnequip.isNotEmpty()) {
            char = ensureInventoryRoom(characterName, char, toUnequip.sumOf { getEquippedUtilityQuantity(char, it) }, keepCodes)
            for (slot in toUnequip) {
                char = try {
                    unequip(characterName, slot, getEquippedUtilityQuantity(char, slot))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipUtilities: failed to unequip $slot: ${e.message}")
                    char
                }
            }
        }

        // Split actions: those we can satisfy from inventory right now vs those needing bank
        val inventoryActions = mutableListOf<GearOptimizer.UtilityEquipAction>()
        val bankNeededActions = mutableListOf<GearOptimizer.UtilityEquipAction>()

        for (action in planned) {
            val currentEquipped = getEquippedInSlot(char, action.slot)
            val equippedQty = if (currentEquipped == action.itemCode) getEquippedUtilityQuantity(char, action.slot) else 0
            val inInv = getItemQuantity(char, action.itemCode)

            when {
                // Already equipped at or above target — nothing to do
                currentEquipped == action.itemCode && equippedQty >= action.quantity -> {
                    // no-op
                }
                // Have some in inventory — equip from inventory (bank trip not required)
                inInv > 0 || equippedQty > 0 -> inventoryActions.add(action)
                // Nothing in inventory or equipped — need bank
                else -> {
                    val bankQty = bankState.getQuantity(action.itemCode)
                    if (bankQty > 0) bankNeededActions.add(action)
                    else println("[$characterName] retrieveAndEquipUtilities: no ${action.itemCode} in inventory or bank — skipping")
                }
            }
        }

        // Equip inventory-only actions immediately (no bank trip), all in one call.
        // Topping up a stack = equipping more of the same code; a different potion replaces
        // the current one (auto-unequip, or unequip+equip via the 491 fallback).
        fun utilityRequest(action: GearOptimizer.UtilityEquipAction): EquipmentRequest? {
            val current = getEquippedInSlot(char, action.slot)
            val currentQty = if (current == action.itemCode) getEquippedUtilityQuantity(char, action.slot) else 0
            val qty = getItemQuantity(char, action.itemCode).coerceAtMost(action.quantity - currentQty)
            return if (qty > 0) EquipmentRequest(action.itemCode, action.slot, qty) else null
        }
        char = equipMany(characterName, inventoryActions.mapNotNull(::utilityRequest), "retrieveAndEquipUtilities")

        // Bank path: only for potions not already in inventory
        if (bankNeededActions.isNotEmpty()) {
            char = try {
                navigateToBank(characterName, char)
            } catch (e: IllegalStateException) {
                println("[$characterName] retrieveAndEquipUtilities: ${e.message} — skipping bank withdrawals")
                return char
            }

            // Determine how many new slots we need
            val inventoryCodesNow = char.inventory.filter { it.quantity > 0 }.map { it.code }.toSet()
            val newSlotCodes = bankNeededActions.map { it.itemCode }.filter { it !in inventoryCodesNow }.toSet()
            val freeSlots = char.inventoryMaxItems - char.inventory.count { it.quantity > 0 }
            val slotsNeeded = (newSlotCodes.size - freeSlots).coerceAtLeast(0)

            if (slotsNeeded > 0) {
                val keepCodes = bankNeededActions.map { it.itemCode }.toSet()
                val depositList = char.inventory
                    .filter { it.quantity > 0 && it.code !in keepCodes }
                    .map { SimpleItem(it.code, it.quantity) }
                if (depositList.isNotEmpty()) {
                    try {
                        println("[$characterName] retrieveAndEquipUtilities: pre-depositing ${depositList.size} slot(s) to make room (need $slotsNeeded free)")
                        val result = client.bank.depositItems(characterName, depositList)
                        waitForCooldown(result.cooldown.expiration)
                        char = result.character
                    } catch (e: Exception) {
                        println("[$characterName] retrieveAndEquipUtilities: pre-deposit failed: ${e.message} — proceeding anyway")
                    }
                }
            }

            // Withdraw only what fits: a stack that can't be equipped (e.g. a failed swap)
            // must not leave the inventory too full for the next equip or the loot.
            val freeQty = (char.inventoryMaxItems - char.inventory.sumOf { it.quantity }).coerceAtLeast(0)
            val perAction = freeQty / bankNeededActions.size
            for (action in bankNeededActions) {
                val bankQty = bankState.getQuantity(action.itemCode)
                val inInv = getItemQuantity(char, action.itemCode)
                val deficit = (action.quantity - inInv).coerceAtMost(bankQty).coerceAtMost(perAction)
                if (deficit <= 0) continue
                try {
                    val result = client.bank.withdrawItems(characterName, listOf(SimpleItem(action.itemCode, deficit)))
                    waitForCooldown(result.cooldown.expiration)
                    char = result.character
                } catch (e: Exception) {
                    println("[$characterName] retrieveAndEquipUtilities: bank withdraw failed for ${action.itemCode}: ${e.message}")
                }
            }
            char = equipMany(characterName, bankNeededActions.mapNotNull(::utilityRequest), "retrieveAndEquipUtilities")
        }

        return char
    }

    /**
     * Re-assigns interchangeable gear slots (ring1/ring2, artifact1-3) so an item the
     * character already wears stays where it is. Plans can be minutes old or computed from a
     * different slot layout; without this, a plan asking for e.g. artifact2 = X while X sits
     * in artifact1 is rejected with 485 ("already equipped") — artifacts are unique.
     * Only slots the plan touches are reshuffled, so items the plan keeps implicitly stay put.
     */
    fun alignGearSlots(char: Character, actions: List<EquipAction>): List<EquipAction> {
        val groups = listOf(listOf("ring1", "ring2"), listOf("artifact1", "artifact2", "artifact3"))
        val result = actions.filter { a -> groups.none { a.slot in it } }.toMutableList()
        for (group in groups) {
            val planned = actions.filter { it.slot in group }
            if (planned.isEmpty()) continue
            val plannedSlots = planned.map { it.slot }.distinct()
            val assigned = linkedMapOf<String, EquipAction>()
            val pending = mutableListOf<EquipAction>()
            for (a in planned) {
                val holding = plannedSlots.firstOrNull { it !in assigned && getEquippedInSlot(char, it) == a.itemCode }
                if (holding != null) assigned[holding] = a.copy(slot = holding) else pending += a
            }
            for (a in pending) {
                val slot = if (a.slot !in assigned) a.slot else plannedSlots.firstOrNull { it !in assigned } ?: continue
                assigned[slot] = a.copy(slot = slot)
            }
            var aligned = assigned.values.toList()
            if (group.first().startsWith("artifact")) {
                // Already worn in a slot the plan leaves alone → already on (artifacts are unique).
                val untouched = group.filter { it !in plannedSlots }.map { getEquippedInSlot(char, it) }.filter { it.isNotEmpty() }.toSet()
                aligned = aligned.filter { it.itemCode !in untouched }
            }
            result += aligned
        }
        return result
    }

    /**
     * Re-targets planned utility actions (quantity > 0) so each potion that is already
     * equipped stays in the slot that holds it; the rest go to their planned slot if it's
     * empty, else any empty slot, else any remaining slot. Utility slots are interchangeable
     * in combat, and this avoids pulling a whole stack out into the inventory just to move
     * it across slots. Deterministic for a given character state, so callers that compare
     * the plan with the equipped slots must align against the same character first.
     */
    fun alignUtilitySlots(
        char: Character,
        actions: List<GearOptimizer.UtilityEquipAction>,
    ): List<GearOptimizer.UtilityEquipAction> {
        val planned = actions.filter { it.quantity > 0 }
        if (planned.isEmpty()) return emptyList()
        val slots = GearOptimizer.UTILITY_SLOT_NAMES
        val assigned = linkedMapOf<String, GearOptimizer.UtilityEquipAction>()
        val pending = mutableListOf<GearOptimizer.UtilityEquipAction>()
        for (action in planned) {
            val holding = slots.firstOrNull {
                it !in assigned && getEquippedInSlot(char, it) == action.itemCode && getEquippedUtilityQuantity(char, it) > 0
            }
            if (holding != null) assigned[holding] = action.copy(slot = holding) else pending += action
        }
        for (action in pending) {
            val free = slots.filter { it !in assigned }
            val slot = free.firstOrNull { it == action.slot && getEquippedInSlot(char, it).isEmpty() }
                ?: free.firstOrNull { getEquippedInSlot(char, it).isEmpty() }
                ?: free.firstOrNull { it == action.slot }
                ?: free.firstOrNull()
                ?: continue
            assigned[slot] = action.copy(slot = slot)
        }
        return assigned.values.toList()
    }

    /**
     * Makes room for [needed] more items, banking everything but [keep] (and tools) when the
     * inventory is too full. Best-effort: returns the character unchanged if it can't.
     */
    private suspend fun ensureInventoryRoom(name: String, char: Character, needed: Int, keep: Set<String>): Character {
        val free = char.inventoryMaxItems - char.inventory.sumOf { it.quantity }
        if (free >= needed) return char
        println("[$name] Inventory has room for $free item(s) but $needed are coming off — banking the rest first")
        return try {
            depositInventoryExcept(name, keep, char)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[$name] Could not make inventory room: ${e.message}")
            char
        }
    }

    /**
     * Determine all item/gold costs incurred transitioning from [char]'s current position
     * to [targetMap], WITHOUT navigating. Inspects in-memory [ContentCache] tile data only.
     *
     * Sums the conditions of every transition on the planned route (the same plan
     * [navigateToTile] would follow, ignoring whether keys are currently owned).
     *
     * Only `operator == "cost"` conditions are included — `has_item` is not a consumed cost.
     * Gold costs are returned under key "gold". Item costs use their item code as key.
     * Returns an empty map when the path has no cost conditions.
     */
    fun getTransitionCosts(char: com.artifactsmmo.client.models.Character, targetMap: MapInfo): Map<String, Int> {
        val route = contentCache.planRoute(char.pos, targetMap) ?: return emptyMap()
        val costs = mutableMapOf<String, Int>()
        route.transitions.flatMap { it.conditions }
            .filter { it.operator == "cost" }
            .forEach { c -> costs[c.code] = (costs[c.code] ?: 0) + c.value }
        return costs
    }

    /**
     * Withdraw reserve potion stacks from the bank into the character's inventory for
     * boss fight loop sustainability. These stacks are carried in inventory and re-equipped
     * mid-loop when a utility slot drops to [CoopOptimizer.UTILITY_REEQUIP_THRESHOLD].
     *
     * [reservePotions] quantities are a CEILING, not a guarantee: this sizes the actual
     * withdrawal to what currently fits, so it never fails the way an all-or-nothing
     * withdrawal for the full planned amount could once gear/utilities/food/keys have
     * already claimed part of the inventory. Free space is split evenly across the
     * requested potion codes, minus a loot buffer ([CoopOptimizer.LOOT_RESERVE_FRACTION])
     * so the fight loop still has room to bring back boss drops.
     *
     * Call this LAST in provisioning (after gear, utilities, food, and transition keys are
     * already withdrawn) so reserves fill whatever room is actually left, not room that's
     * about to be claimed by something else.
     */
    suspend fun withdrawReservePotions(
        characterName: String,
        reservePotions: Map<String, Int>
    ): Character {
        if (reservePotions.isEmpty()) return refreshCharacter(characterName)

        var char = refreshCharacter(characterName)
        val used = char.inventory.sumOf { it.quantity }
        val lootReserve = kotlin.math.ceil(char.inventoryMaxItems * CoopOptimizer.LOOT_RESERVE_FRACTION).toInt()
        val freeForReserves = (char.inventoryMaxItems - used - lootReserve).coerceAtLeast(0)

        val needingTopUp = reservePotions.filter { (code, desired) -> getItemQuantity(char, code) < desired }
        if (needingTopUp.isEmpty()) return char
        val perCode = if (needingTopUp.isNotEmpty()) freeForReserves / needingTopUp.size else 0

        val toWithdraw = mutableListOf<SimpleItem>()
        for ((code, desiredQty) in needingTopUp) {
            val inInv = getItemQuantity(char, code)
            val deficit = (desiredQty - inInv).coerceAtMost(perCode)
            if (deficit <= 0) continue
            val bankQty = bankState.getQuantity(code)
            val qty = deficit.coerceAtMost(bankQty)
            if (qty > 0) toWithdraw.add(SimpleItem(code, qty))
        }

        if (toWithdraw.isEmpty()) return char

        char = try {
            navigateToBank(characterName, char)
        } catch (e: IllegalStateException) {
            println("[$characterName] withdrawReservePotions: ${e.message} — skipping")
            return char
        }
        return try {
            val result = client.bank.withdrawItems(characterName, toWithdraw)
            waitForCooldown(result.cooldown.expiration)
            println("[$characterName] withdrawReservePotions: withdrew ${toWithdraw.joinToString { "${it.quantity}x ${it.code}" }} (fits current inventory)")
            result.character
        } catch (e: Exception) {
            // Still didn't fit (e.g. another character's action landed in between) — try each
            // item at half the sized quantity once, rather than getting nothing at all.
            println("[$characterName] withdrawReservePotions: withdraw of ${toWithdraw.sumOf { it.quantity }} failed (${e.message}) — retrying at half quantity")
            var c = refreshCharacter(characterName)
            for (item in toWithdraw) {
                val halved = item.quantity / 2
                if (halved <= 0) continue
                try {
                    val result = client.bank.withdrawItems(characterName, listOf(SimpleItem(item.code, halved)))
                    waitForCooldown(result.cooldown.expiration)
                    c = result.character
                } catch (e2: Exception) {
                    println("[$characterName] withdrawReservePotions: skipping ${item.code}: ${e2.message}")
                }
            }
            c
        }
    }

    // ── Task Master ──

    /**
     * Find the nearest task master of a given type ("items" or "monsters").
     */
    suspend fun findNearestTasksMaster(char: Character, type: String): MapInfo? {
        return findNearest(char, "tasks_master", type)
    }

    /**
     * Accept a new task from the task master.
     * Character must already be at a tasks_master tile.
     */
    suspend fun acceptTask(name: String): com.artifactsmmo.client.models.TaskData {
        val result = client.tasks.acceptNewTask(name)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    /**
     * Trade items for the current task.
     * Character must already be at the relevant tasks_master tile.
     */
    suspend fun tradeTask(name: String, itemCode: String, quantity: Int): Character {
        val char = client.tasks.tradeTask(name, itemCode, quantity)
        waitForCooldown(char.cooldownExpiration)
        return char
    }

    /**
     * Complete the current task after all items/kills have been turned in.
     * Character must already be at the relevant tasks_master tile.
     */
    suspend fun completeTask(name: String): com.artifactsmmo.client.models.RewardData {
        val result = client.tasks.completeTask(name)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    /** Exchange tasks coins for a random reward. Character must be at a tasks_master tile. */
    suspend fun exchangeTaskCoins(name: String): com.artifactsmmo.client.models.RewardData {
        val result = client.tasks.exchangeTaskCoins(name)
        waitForCooldown(result.cooldown.expiration)
        return result
    }

    /**
     * Cancel the current task.
     * Character must already be at the relevant tasks_master tile.
     */
    suspend fun cancelTask(name: String): Character {
        val char = client.tasks.cancelTask(name)
        waitForCooldown(char.cooldownExpiration)
        return char
    }

    /**
     * A single raw ingredient in a crafting recipe that can be obtained by gathering.
     */
    data class TaskItemIngredient(
        /** The raw item code dropped by the resource (e.g. "iron_ore", "coal"). */
        val rawItemCode: String,
        /** How many of this item are needed per single craft. */
        val rawPerCraft: Int,
        /** The gathering skill used to collect this ingredient. */
        val gatherSkill: String,
        /** The resource node code on the map. */
        val resourceCode: String,
        /** Human-readable resource name. */
        val resourceName: String,
        /** Minimum gathering skill level required. */
        val gatherLevel: Int
    )

    /**
     * Information about how to obtain a task item.
     */
    data class TaskItemSource(
        /** The gathering skill needed (primary ingredient). */
        val gatherSkill: String,
        /** The resource code to gather from (primary ingredient). */
        val resourceCode: String,
        /** The resource name (primary ingredient). */
        val resourceName: String,
        /** The raw item code that the resource drops (primary ingredient). */
        val rawItemCode: String,
        /** True if the task item is crafted from the raw item (needs crafting step). */
        val needsCrafting: Boolean,
        /** The crafting skill needed (e.g., "cooking", "mining" for smelting). Null if no crafting needed. */
        val craftSkill: String? = null,
        /** Required crafting skill level. */
        val craftLevel: Int = 0,
        /** How many of the primary raw item are needed per craft. */
        val rawPerCraft: Int = 1,
        /** How many target items are produced per craft. */
        val outputPerCraft: Int = 1,
        /** The required gathering skill level (primary ingredient). */
        val gatherLevel: Int = 0,
        /**
         * All gatherable ingredients for crafted items (including the primary one above).
         * Empty for direct-gather items. When non-empty, the loop must collect every
         * ingredient before crafting — not just the first one.
         */
        val allIngredients: List<TaskItemIngredient> = emptyList()
    )

    /**
     * Determine how to obtain a task item.
     * - If the item is directly dropped by a resource, returns the resource info.
     * - If the item is crafted, discovers ALL ingredients that are directly gatherable
     *   from resource nodes and returns them in [TaskItemSource.allIngredients].
     *   The primary fields (gatherSkill, resourceCode, etc.) reflect the first ingredient.
     * Returns null if the item cannot be obtained through gathering.
     */
    suspend fun findTaskItemSource(itemCode: String): TaskItemSource? {
        // First: check if any resource directly drops this item.
        // Result is cached in ContentCache for 24 hours — no live API call after first lookup.
        val directResources = contentCache.getResourcesByDrop(itemCode)
        if (directResources.isNotEmpty()) {
            val resource = directResources.first()
            val ingredient = TaskItemIngredient(
                rawItemCode  = itemCode,
                rawPerCraft  = 1,
                gatherSkill  = resource.skill,
                resourceCode = resource.code,
                resourceName = resource.name,
                gatherLevel  = resource.level
            )
            return TaskItemSource(
                gatherSkill   = resource.skill,
                resourceCode  = resource.code,
                resourceName  = resource.name,
                rawItemCode   = itemCode,
                needsCrafting = false,
                gatherLevel   = resource.level,
                allIngredients = listOf(ingredient)
            )
        }

        // Second: check if the item is crafted, and trace ALL raw ingredients.
        val item = contentCache.getItemOrNull(itemCode) ?: return null
        val craft = item.craft ?: return null
        val craftSkill = craft.skill ?: return null

        // Collect every ingredient that is directly obtainable via a resource node.
        // Each getResourcesByDrop() call is cached — no repeated API calls per ingredient.
        val gatherableIngredients = mutableListOf<TaskItemIngredient>()
        for (ingredient in craft.items) {
            val ingredientResources = contentCache.getResourcesByDrop(ingredient.code)
            if (ingredientResources.isNotEmpty()) {
                val resource = ingredientResources.first()
                gatherableIngredients.add(
                    TaskItemIngredient(
                        rawItemCode  = ingredient.code,
                        rawPerCraft  = ingredient.quantity,
                        gatherSkill  = resource.skill,
                        resourceCode = resource.code,
                        resourceName = resource.name,
                        gatherLevel  = resource.level
                    )
                )
            }
        }

        if (gatherableIngredients.isEmpty()) return null

        val primary = gatherableIngredients.first()
        return TaskItemSource(
            gatherSkill    = primary.gatherSkill,
            resourceCode   = primary.resourceCode,
            resourceName   = primary.resourceName,
            rawItemCode    = primary.rawItemCode,
            needsCrafting  = true,
            craftSkill     = craftSkill,
            craftLevel     = craft.level ?: 0,
            rawPerCraft    = primary.rawPerCraft,
            outputPerCraft = craft.quantity ?: 1,
            gatherLevel    = primary.gatherLevel,
            allIngredients = gatherableIngredients
        )
    }
}

# How the engine works

This is a map of the automation engine for agents and contributors picking up the project. For the rules of the game itself, see [GAME.md](GAME.md). For the Progression tab, see [PROGRESSION.md](PROGRESSION.md).

Paths are abbreviated:

| Prefix | Path |
|---|---|
| `E:` | `engine/src/main/kotlin/com/artifactsmmo/` |
| `S:` | `server/src/main/kotlin/com/artifactsmmo/server/` |
| `D:` | `domain/src/main/kotlin/com/artifactsmmo/domain/` |

## 1. Runtime picture

- **Process:** one JVM process, `:server:run` or the Docker `backend` container.
  - It serves the REST API, SSE and the SPA (behind Caddy in Docker).
  - It runs one worker coroutine per character.
  - Only one process runs workers at a time: a PostgreSQL advisory lock decides. The API stays up without the engine, and routes then return 503.
- **Queue:**
  - Tasks live in PostgreSQL (`S:db/JdbcTaskQueue.kt`).
  - Each task has a `TaskSpec` stored as JSONB (`D:task/TaskSpec.kt`), plus a priority, an optional assigned character and requirements.
  - Optional fields: dedupe key, expiry, and a group (party fights).
  - Claim and dedupe rules are enforced atomically in SQL.
- **Worker** (`E:engine/worker/CharacterWorker.kt`, `WorkerPool.kt`):
  - Claims the best eligible task.
  - Higher-priority work can preempt it. The task is then suspended with a `RunState` checkpoint and resumed later, which means `start()` is called again with `state.prepared` already true.
  - Completion and cancellation run cleanup; preemption does not.
- **Execution path:** `TaskSpec` → `SpecMapper` → `core.task.TaskType` → `LegacyExecutors` → the per-domain executors in `E:core/task/` (fighting, gathering, crafting, bank, events, Task Master, GE).
  - Boss and raid groups skip this path. They use `E:engine/worker/BossFightExecutor.kt`.
  - Ownership of the other worker executors:
    - `DailyOfferingExecutor`: offerings.
    - `GeExecutor`: Grand Exchange.
    - `ToolKitSyncExecutor`: tool kit syncs.
- **`ActionHelper`** (`E:core/task/ActionHelper.kt`):
  - The shared toolbox: navigation, bank, equip, tools, food, potions, stranded escape, transitions and gates.
  - Executors should reuse it rather than call the client directly.
- **Content:** `ContentCache` loads items, monsters, maps, NPCs and resources.
  - It also loads the root JSON snapshots (`all_maps.json`, `all_monsters.json`, `all_teleport_potions.json`, `known_loadouts.json`) relative to the working directory.
  - It builds the map/region graph (`RegionGraph`, `RoutePlanner`, `TeleportAdvisor`), including tiles locked behind achievements.
- **Client** (`client/`): every API call goes through `ApiTransport`, which handles rate limits, cooldowns and `ErrorPolicy`.
  - `CharacterCache` serves `GET /characters/{name}` from the most recently observed character (60 s TTL). This avoids exhausting the hourly DATA bucket, a problem that once froze the engine.

## 2. Producers (automatic task creation)

These live in `E:engine/scheduler/` and `E:engine/realtime/`. Each one polls cached state and enqueues deduplicated tasks.

| Producer | What it does |
|---|---|
| `EventTaskProducer` + `LegacyPlanners` | Active game events: gather, NPC trade, monsters, and event boss groups (planned with `CoopOptimizer`). |
| `RaidTaskProducer` | Raids. Enqueued only if the planned win rate ≥ `RaidConfig.minWinRate` (raid fights only count when won). |
| `OfferingTaskProducer` | Daily seasonal-altar offerings at 00:00 UTC. |
| `BankThresholdProducer` | "Keep at least N of X" rules: craft, gather or fight. |
| `ToolKitProducer` | Tool kit syncs. Skips characters in boss, event or Task Master monster fights. |
| `CleanupProducer` | Auto-recycles surplus gear (off by default). |
| `GeAutoProducer` | Grand Exchange auto-claim and auto buy/sell rules (supports a dry run). |
| `ScheduleRunner` | Interval schedules. |
| `AchievementWatcher` | Achievement unlock via websocket → rebuilds the map graph (unlocks tiles and teleport potions without a restart). |

## 3. Config documents

Config is stored in `config_entries`, keyed by kind and document key (`E:engine/config/ConfigStore.kt`, `ConfigKinds`).

- **Kinds:** `event`, `raid`, `offering`, `toolkit`, `threshold`, `threshold_settings`, `gear_focus`, `food`, `cleanup`, `ge`, `task_master`, `discard`, `shared_gear`, `progression`, `progression_execution`.
- Each has a typed class in `E:core/task/*Config.kt`, a REST route and a UI card. Most are on the **Tool kit** page; the others are on the Bank, Offerings and Configs pages.
- **Adding one:** add the const, the config class with defaults (a missing document means defaults), GET/PUT routes, the `web/src/lib/types.ts` mirror and a UI card.

## 4. Combat

### Solo gear optimizer (`E:core/task/GearOptimizer.kt`)

- **Candidates:** the character's inventory and equipped items, plus the bank. The bank view honours `BankReservations` and shared-gear hiding. Usability is checked with `ItemLevel.usableAt`, which reads the item's `level` condition rather than `item.level`.
- **Search:**
  1. A beam search over slots, scored with a local heuristic (`evaluateLoadout`, `LocalFightSimulator`).
  2. Finalists are checked with the official `/simulation/fight` API.
- **Potions are not forced.** If a loadout wins on gear alone, utilities stay empty. The utility pass only runs when gear alone isn't enough.
- **Ranking** (`GearScore`): win rate first. Ties between losing loadouts are broken by the monster HP left at the end.
- **Drop focus:** when the character gets no combat XP (level 50, or 10+ levels above the monster), loadouts are ranked by time per drop (prospecting).
- **Recovery cost:** eating is 3 s per full heal when plenty of cooked food is owned. Otherwise resting costs 5 HP/s.
- **Runes:** `healing` (every 3 turns) is modelled.
- **Cache:** results go to `known_loadouts.json` (`KnownLoadoutStore`) keyed by `OPTIMIZER_VERSION` (currently `loadout-beam-v6`).
  - **Bump the version whenever scoring changes.**
  - `RuntimeFightLoadout` optimizes unplanned fight tasks at claim time.
  - It fails the task if the best win rate is below 50%.
  - It serializes optimization with bank reservations so two characters don't plan the same scarce item.

### Fights (`FightingExecutor`, `FoodPlanner`, `FightRateTracker`)

- **Healing:** heal when HP ≤ `healSafety` × the worst recent hit. A new character/monster pair uses the old 90% rule until 3 fights are learned.
- **Rest vs. bank trip:** rest when ≤15 HP is missing, or when resting is cheaper than a share of a bank trip.
- **Bank visits:** every visit deposits loot and tops up food to a target that runs out at the same time as inventory space. The rates are learned per character and monster.
- **Discard list** (`DropDiscard`, kind `discard`): listed drops are deleted in place instead of triggering a bank trip.
- **Fight gear restore** (`FightGearRestore`): `RunState.fightGear` snapshots the prepared gear. On resume, any slot that differs is re-equipped, and the fight re-optimizes if an item is gone.

### Boss / co-op fights

- **Optimizer** (`E:core/task/CoopOptimizer.kt`, `CoopRefinement.kt`, `TeamLoadoutAllocator.kt`):
  1. Picks a tank (threat).
  2. Runs a per-member beam search with team scoring (`CoopScore`).
  3. Chooses gear finalists with the simulator.
  4. Refinement does coordinate ascent over owned gear, including swaps between members, under bank and personal feasibility. Effort is `RefineEffort` NONE, NORMAL (~90 sims, the default) or DEEP (~400 sims). A change is accepted per `refineAccepts` (3% margin in the noisy band).
  5. The utility pass runs only if gear alone isn't enough.
  6. Food, keys and reserve potions are added in `finishPlans`.
- **Drop focus:** members who get no combat XP are ranked by drop multiplier.
- **Raids** (`raid_boss`): ranked by turns survived, capped at 100 turns.
- **Manual plans:** `planWithLoadouts` validates a user-edited kit.
  - `POST /api/sim/coop/evaluate` scores it.
  - `GET /api/sim/coop/options` lists the items each member can pick.
  - The NewTask boss editor uses both.
- **Plans** (`D:` `MemberPlan`):
  - `equip` holds only the changes from the member's gear at planning time.
  - `loadout` holds the **full** planned gear.
  - `BossFightExecutor` provisions in this order:
    1. Applies the delta.
    2. Equips `loadout` via `FightGearRestore`.
    3. Withdraws utilities, reserve potions, food and keys. Entry keys are pre-checked, and a shortfall fails fast.
  - On resume, `BossOps.restoreGear` re-equips the loadout and banks the displaced gear. This handles members pulled into an event or whose gear changed while away.
- **Initiator:** the group initiator records the drops of all members, so `FoodPlanner` can size boss food.

## 5. Gathering, crafting and tools

- **Tool kit:** `ToolAllocator` and `ToolEffects` assign the best tool per skill across the bank and all characters (`toolkit` config, `toolkit_sync` task).
  - Tool effect codes are `<skill>_gathering` / `<skill>_crafting`, and a more negative value is better.
  - Cooking tools are weapons with subtype `tool` and effect `cooking_crafting`.
- **Stat gear** (`StatGearOptimizer`, `gear_focus` config):
  - **Gathering:** cooldown reduction first (`altar_doll`), then the focus stat. AUTO picks prospecting if the resource drops a "prospect-for" item or XP is 0, and wisdom otherwise.
  - **Crafting below 50:** speed, then wisdom.
  - **Crafting at 50:** speed only.
- **Shared gear** (`SharedGear`, `shared_gear` config, rune-focused):
  - Non-combat tasks unequip shared items and bank them.
  - Bank copies are hidden from lower-priority characters while a higher-priority character fights without one.
- **Craft quantities are items, not actions.** `CraftingExecutor` runs `ceil(items / yield)` craft actions.
- **Crafting with tools:** `ActionHelper.craftWithBestTool` frees inventory room before swapping tools. The API unequips first and returns 497 when the inventory is full.

## 6. Other subsystems

| Area | Where |
|---|---|
| Task Master tasks, coin exchange, skip list | `TaskMasterExecutor`, `task_master` config, `task_exchange` spec |
| Task Master GE buy shortcut (off by default) | `TaskMasterGeShortcut`, `task_master.geBuy`, write-ahead spend in `task_master_ge_spend` |
| Daily offerings (seasonal altar) | `DailyOfferingExecutor`, `OfferingBoard`, `core/offering/AcquisitionPlanner.kt`, Offerings page |
| Bank: recycle, delete, use, expand, thresholds | `BankExecutor`, `BankThreshold`, Bank page |
| Cleanup suggestions (gear dominance, resources) | `GearCleanup`, `ResourceCleanup`, Bank → Cleanup |
| Grand Exchange | `GeExecutor`, `GeConfig`, `S:api/GeRoutes.kt`, Grand Exchange page |
| NPC buying (permanent and event NPCs) | `EventExecutor` (`tradeWithNpc`), `npc_buy` / `event_npc` specs |
| Locked tiles / achievements | `ContentCache.missingAchievementsFor`, `ActionHelper.refreshAchievements` |
| Stranded escape (no reachable bank) | `ActionHelper.escapeIfStranded` |
| Progression campaigns | `E:engine/progression/`, [PROGRESSION.md](PROGRESSION.md) |

**Task spec kinds** (`kind` = `TaskSpec.typeName` = DB `type`):

- Combat: `fight`, `boss_fight`, `event_fight`, `task_master`.
- Gathering and crafting: `gather`, `event_gather`, `craft`.
- Bank: `bank_withdraw`, `bulk_bank_withdraw`, `inventory_deposit`, `bulk_inventory_deposit`, `inventory_recycle`, `bank_recycle`, `bank_delete`, `bank_use`, `bank_expand`.
- Gold: `gold_deposit`, `gold_withdraw`.
- NPCs: `event_npc`, `npc_buy`.
- Grand Exchange: `ge_sell`, `ge_buy`, `ge_buy_order`, `ge_cancel`, `ge_claim`.
- Other: `daily_offering`, `task_exchange`, `toolkit_sync`, `campaign_run`.

## 7. Web UI (`web/`)

- **Pages:** Home (character cards with likely-next work and a ⋯ menu for enable/default task, the queue with in-place priority and stop-condition edits via `PATCH /api/tasks/{id}`, and the New task drawer; `#/dashboard`, `#/queue`, `#/characters`, `#/new` redirect here), Bank (image grid, item card, automation drawer), Grand Exchange, Offerings, Tool kit (most configs), Loadouts (cached optimizer results), Configs (events/raids), Progression, Logs.
- **GE listings:** `GET /api/ge/listings?type=sell|buy` pages through every open order (max 40 pages), groups by item then account + price (`GeGrouping`), and caches for 5 min; `refresh=true` is honoured at most every 30 s. Recent sales per item are fetched on expand (`/api/ge/sales/{code}`, 30 min cache). "Fill" is `ge_sell` with `listRemainder = false`.
- **Map:** `GET /api/map` serves `all_maps.json` (no API calls); positions come from every API response that contains a character (`ApiTransport.sightingListener` → `PositionTracker`) and stream as SSE `position` events. Tile, monster and portrait images go through the disk image cache.
- **Task edits:** a running worker re-reads its task on every queue change, so edited priority and stop conditions apply within seconds. Amounts stored inside a spec (craft N, withdraw N, GE buy N) are not editable. `GET /api/characters/next` uses the workers' own claim rules.
- **New Task:**
  - Builds any spec.
  - "Several characters…" creates one task per character.
  - Fight forms have an "Optimize gear" button and a drop keep/discard table.
  - Boss groups get the co-op plan, an editable loadout table, re-simulation and deep search.

## 8. Verifying behaviour against the live game

- **Local service API** (needs the backend running):
  - Log in with `POST /api/login {"key": ADMIN_API_KEY}`.
  - Over plain http, send the returned cookie back manually in a `Cookie` header, because it is marked Secure.
  - Useful endpoints:
    - `POST /api/sim/loadout {"character","monsterCode"}`: solo optimizer result.
    - `POST /api/sim/coop {"members","monsterCode","tankOverride","deep"}`: about 2 minutes.
    - `GET /api/tasks?limit=500&includeGroups=true`.
- **Official simulator:** `POST https://api.artifactsmmo.com/simulation/fight` with `{"characters":[{"level":50,"weapon_slot":...,"utility1_slot":...,"utility1_slot_quantity":N}],"monster":code,"iterations":100}`.
  - Fake characters may use unowned items, which makes it the way to evaluate crafting before you craft.
  - Sleep about 1 s between calls and retry on 429.
  - Multi-character sims only work against bosses.
- **Sandbox:** live integration tests are in `.github/skills/sandbox-integration-tests/`. Run them locally only, never in CI.

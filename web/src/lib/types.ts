/**
 * TypeScript mirrors of the backend's JSON (server/.../api/Dto.kt, domain QueueModels/TaskSpec).
 * Hand-written for now; keep in sync when the Kotlin models change.
 *
 * Sealed Kotlin types (TaskSpec, StopCondition) arrive with a `kind` field naming the subtype,
 * which TypeScript models as a "discriminated union": checking `spec.kind === 'gather'`
 * narrows `spec` to the Gather shape.
 */

export type TaskStatus = 'pending' | 'claimed' | 'running' | 'suspended' | 'completed' | 'failed' | 'cancelled'
export type TaskSource = 'raid' | 'event' | 'manual' | 'schedule' | 'filler' | 'system'
export type GroupRole = 'solo' | 'group' | 'initiator' | 'participant'

export interface ItemQty { code: string; quantity: number }
export interface EquipPlan { slot: string; itemCode: string; source: string }
export interface UtilityPlan { slot: string; itemCode: string; quantity: number; source: string }
export interface CoopResult {
  tank: string; baselineWinRate: number; winRate: number; avgWinTurns: number
  winnable: boolean; plans: Record<string, MemberPlan>
  /** member -> slot -> item code (full planned gear). */
  loadouts?: Record<string, Record<string, string>>
  /** member -> utility1/utility2 -> item code. */
  utilityLoadouts?: Record<string, Record<string, string>>
}
/** member -> slot (gear slots + utility1/utility2) -> owned item codes. */
export type CoopOptions = Record<string, Record<string, string[]>>

export interface MemberPlan {
  equip?: EquipPlan[]; utilities?: UtilityPlan[]; reservePotions?: Record<string, number>
  foodCode?: string; foodQuantity?: number; transitionCosts?: Record<string, number>; spareKeys?: Record<string, number>
  /** Full planned gear (slot -> item); restored on provision and resume. */
  loadout?: Record<string, string>
}
export interface EventMap { x: number; y: number; layer: string }
export type DropStrategy = 'COOK_AND_USE' | 'COOK_AND_BANK' | 'BANK_RAW'

export type TaskSpec =
  | { kind: 'campaign_run'; runId: string; helperId?: string | null }
  | { kind: 'gather'; skill: string; resourceCode: string; resourceName?: string; targetItemCode?: string; cookBeforeDeposit?: boolean; gearFocus?: GearFocus; keepItems?: string[] }
  | { kind: 'fight'; monsterCode: string; monsterName?: string; equip?: EquipPlan[]; utilities?: UtilityPlan[]; loadoutOptimized?: boolean; defaultDropStrategy?: DropStrategy; discardItems?: string[]; keepItems?: string[] }
  | { kind: 'craft'; skill: string; itemCode: string; itemName?: string; mode: 'RECYCLE' | 'BANK'; targetQuantity?: number; enhancedRecycle?: boolean }
  | { kind: 'task_master'; taskType: 'items' | 'monsters' }
  | { kind: 'bank_withdraw'; itemCode: string; quantity: number }
  | { kind: 'bank_recycle'; itemCode: string; quantity: number; craftSkill: string; itemName?: string }
  | { kind: 'bank_delete'; itemCode: string; quantity: number; itemName?: string }
  | { kind: 'bank_use'; itemCode: string; quantity: number; itemName?: string }
  | { kind: 'bank_expand'; count: number; maxCost?: number }
  | { kind: 'task_exchange'; count: number; keepCoins?: number }
  | { kind: 'inventory_deposit'; itemCode: string; quantity: number }
  | { kind: 'inventory_recycle'; itemCode: string; quantity: number; craftSkill: string }
  | { kind: 'bulk_bank_withdraw'; items: ItemQty[] }
  | { kind: 'bulk_inventory_deposit'; items: ItemQty[] }
  /** quantity 0 = all of it (carried gold for deposit, bank gold for withdraw). */
  | { kind: 'gold_deposit'; quantity: number }
  | { kind: 'gold_withdraw'; quantity: number }
  /** Buy from a permanent NPC (fixed tile); purchases are banked. */
  | { kind: 'npc_buy'; npcCode: string; npcName?: string; items: ItemQty[] }
  | { kind: 'boss_fight'; monsterCode: string; monsterName?: string; plans?: Record<string, MemberPlan>; raidCode?: string; eventCode?: string; eventMap?: EventMap }
  | { kind: 'event_gather'; eventCode: string; resourceCode: string; skill: string; map: EventMap }
  | { kind: 'event_npc'; eventCode: string; npcCode: string; map: EventMap; sell?: ItemQty[]; buy?: ItemQty[]; npcName?: string }
  | { kind: 'event_fight'; eventCode: string; monsterCode: string; map: EventMap; monsterName?: string; equip?: EquipPlan[]; utilities?: UtilityPlan[]; discardItems?: string[]; keepItems?: string[] }
  | { kind: 'daily_offering'; categories?: string[]; offeringId?: string | null }
  | { kind: 'toolkit_sync' }
  /** Sell from the bank on the GE. price = fixed price, or the floor when undercut is on. */
  | { kind: 'ge_sell'; itemCode: string; quantity: number; price: number; undercut?: boolean; fillBuyOrders?: boolean; buyOrderId?: string | null; itemName?: string; listRemainder?: boolean }
  /** Buy existing GE listings at <= maxPrice (gold from the bank above keepBankGold); purchases are banked. */
  | { kind: 'ge_buy'; itemCode: string; quantity: number; maxPrice: number; orderId?: string | null; itemName?: string; keepBankGold?: number }
  | { kind: 'ge_buy_order'; itemCode: string; quantity: number; price: number; itemName?: string }
  | { kind: 'ge_cancel'; orderId: string; itemCode?: string; itemName?: string }
  /** Empty pendingIds = claim everything pending. */
  | { kind: 'ge_claim'; pendingIds?: string[] }

export type StopCondition =
  | { kind: 'count'; target: number }
  | { kind: 'skill_level'; skill: string; level: number }
  | { kind: 'until'; epochMillis: number }

export interface TaskRequirements { minSkillLevels?: Record<string, number>; minFreeInventorySlots?: number; allowedCharacters?: string[] }

export interface QueuedTask {
  id: number; type: string; spec: TaskSpec; priority: number; source: TaskSource; status: TaskStatus
  assignedCharacter?: string; claimedBy?: string; requirements: TaskRequirements; stopCondition?: StopCondition
  groupId?: number; groupRole: GroupRole; checkpoint?: Record<string, unknown>; lastError?: string
  attempts: number; notBeforeMillis?: number; expiresAtMillis?: number; createdAtMillis: number; updatedAtMillis: number
}

/** Mirrors domain `TaskEdit` (PATCH /api/tasks/{id}). */
export interface TaskEdit { priority?: number; stopCondition?: StopCondition; clearStopCondition?: boolean }
/** Mirrors engine `NextWork` (GET /api/characters/next). */
export interface NextWork { task?: QueuedTask | null; filler?: TaskSpec | null; disabled?: boolean }

export interface TaskEvent { id: number; taskId: number; character?: string; kind: string; message?: string; createdAtMillis: number }

export interface RunState {
  prepared: boolean; gathers: number; fightsWon: number; fightsLost: number; crafted: number
  recycled: number; bankTrips: number; tasksCompleted: number; consecutiveDeaths: number
  fightGear?: Record<string, string>
}

export interface WorkerStatus {
  character: string; state: 'IDLE' | 'RUNNING' | 'DISABLED' | 'PAUSED'; taskId?: number; taskType?: string
  message: string; progress: RunState; lastError?: string; updatedAtMillis: number
}

export interface CharacterSettings { enabled: boolean; allowedTypes?: string[] | null; filler?: TaskSpec | null }
/** Mirrors engine OfferingConfig (config kind `offering`, keyed by character). Missing = enabled, all categories. */
export interface OfferingConfig { character: string; enabled?: boolean; categories?: string[]; priority?: number }
export const OFFERING_CATEGORIES = ['combat', 'mining', 'woodcutting', 'fishing', 'alchemy',
  'weaponcrafting', 'gearcrafting', 'jewelrycrafting', 'cooking'] as const

/** Mirrors client SeasonalOffering (snake_case from the game API). */
export interface SeasonalOffering {
  id: string; category: string; type: string; level_min: number; level_max: number
  requirement: { code: string; quantity: number }
  favor: { target_type: string; target_code: string; xp_multiplier: number; drop_multiplier: number }
}
/** Mirrors engine OfferingOverview / CharacterOfferingRow / SelectedOfferingRow. */
export interface OfferingOverview {
  date: string; expiresAt: string; xpRewardPercent: number
  offerings: SeasonalOffering[]
  characters: {
    name: string; levels: Record<string, number>; completedCategories: string[]; error?: string | null
    selected: { offeringId: string; category: string; status: 'accepted' | 'completed' | string; rewardXp: number }[]
  }[]
}
/** Mirrors engine OfferingPreview. */
export interface OfferingPreview {
  offeringId: string; character: string; kind: 'ready' | 'next' | 'infeasible'
  nextStep?: string | null; estimatedSeconds?: number | null; reason?: string | null
}
export interface CharacterDto { name: string; status?: WorkerStatus; settings: CharacterSettings; level?: number; skills?: Record<string, number>; gold?: number | null }

/**
 * Raw game character (client models/Character.kt, snake_case like the game API). Per-skill
 * fields (`<skill>_level`, `_xp`, `_max_xp`), element fields (`attack_<el>`, `dmg_<el>`,
 * `res_<el>`) and slots (`<slot>_slot`) are read dynamically via the index signature.
 */
export interface CharacterProfile {
  name: string; skin: string; level: number; xp: number; max_xp: number; gold: number
  hp: number; max_hp: number; haste: number; critical_strike: number; wisdom: number
  prospecting: number; initiative: number; threat: number; speed: number; dmg: number
  effects: { code: string; value: number }[]
  task: string; task_type: string; task_progress: number; task_total: number
  inventory_max_items: number; inventory: { slot: number; code: string; quantity: number }[]
  [key: string]: any
}

export interface LogLine { timestampMillis: number; character?: string; message: string }
export interface Me { loggedIn: boolean; engineRunning: boolean; paused?: string }

/** Domain progression models. This milestone is preview-only; it has no executable task payload. */
export interface ProgressionConfig {
  enabled: boolean
  equipmentCrafter: string | null
  leadCook: string | null
  leadAlchemist: string | null
  excludedCharacters: string[]
  levelSpread: number
  /** Minimum predicted solo win rate (0.8–1.0) before automated fights. */
  minWinRate?: number
}
export type ProgressionGoalStatus = 'COMPLETE' | 'PROPOSED' | 'BLOCKED' | 'WAITING_EVENT' | 'WAITING_WORK' | 'NEEDS_REVIEW' | 'UNKNOWN'
export type ProgressionBlocker = 'ROLE' | 'SKILL' | 'MATERIALS' | 'EXISTING_WORK' | 'CHARACTER_ALLOCATION' | 'EVENT' | 'SAFETY_REVIEW' | 'UNKNOWN_DATA'
export interface ProgressionMaterial {
  code: string; required: number; bankAvailable: number; inventoryAvailable: number; bankReserved: number; shortage: number
  pending: number; producingTaskIds: number[]; consumingTaskIds: number[]
}
export interface ProgressionDependency {
  action: string; code: string; quantity?: number | null; skill?: string | null; targetLevel?: number | null; detail: string
}
export interface ProgressionExistingWork {
  taskId: number; type: string; source: string; status: string; priority: number; character?: string | null; code?: string | null
  notBeforeMillis?: number | null; expiresAtMillis?: number | null; understood: boolean
}
export interface ProgressionOfferingPreview {
  character: string; date: string; expiresAtMillis: number; category: string; offeringId: string; accepted: boolean
  status: ProgressionGoalStatus; material: ProgressionMaterial; favorType: string; favorCode: string; goalIds: string[]
  existingTaskIds: number[]; detail: string
}
export interface ProgressionEventWindow {
  code: string; name: string; contentCode: string; contentType: string; expiresAtMillis?: number | null
}
export interface ProgressionCharacter {
  name: string; levels: Record<string, number>; xp: Record<string, number>
  inventory: Record<string, number>; equipped: Record<string, number>
  enabled: boolean; allowedTypes?: string[] | null
  currentTaskId?: number | null; currentTaskType?: string | null; currentTaskPriority?: number | null
}
export interface ProgressionGoal {
  id: string; achievementCode: string; achievementName: string; points: number
  type: string; target?: string | null; total: number; progress?: number | null; remaining?: number | null
  owned: number; status: ProgressionGoalStatus; detail: string
  blockers: ProgressionBlocker[]; materials: ProgressionMaterial[]; dependencies: ProgressionDependency[]; existingTaskIds: number[]
  materialCharacter?: string | null
  ladder?: ProgressionLadder | null
}
export interface ProgressionLadderStage { kind: 'craft' | 'gather'; code: string; skill: string; fromLevel: number; targetLevel: number; maxAttempts: number }
export interface ProgressionSupplierCandidate { character: string; stages: ProgressionLadderStage[]; trainingLevels: number; idle: boolean }
export interface ProgressionSupplierLadder {
  character: string; itemCode: string; quantity: number; maxActions: number; stages: ProgressionLadderStage[]
  candidates: ProgressionSupplierCandidate[]; reason: string
}
export interface ProgressionLadder { character: string; stages: ProgressionLadderStage[]; complete: boolean; notes: string[]; suppliers?: ProgressionSupplierLadder[] }
export interface ProgressionRecommendation {
  character?: string | null; action: string; code: string; skill?: string | null
  quantity?: number | null; targetLevel?: number | null; goalIds: string[]; reason: string
  prerequisites: string[]; priority: number; status: ProgressionGoalStatus
  quantityTarget?: string | null
  materials: ProgressionMaterial[]; existingTaskIds: number[]; blockers: ProgressionBlocker[]
  requiresActionCredit: boolean
}
export interface ProgressionPlan {
  computedAtMillis: number; seasonNumber: number; seasonName: string; gameVersion: string
  points: number; totalPoints: number; completedAchievements: number; totalAchievements: number; finished: boolean
  characters: ProgressionCharacter[]; goals: ProgressionGoal[]; recommendations: ProgressionRecommendation[]
  bankSlots: number; bankUsedSlots: number; bankGold: number; nextExpansionCost: number; warnings: string[]; mode: 'dry_run'
  existingWork: ProgressionExistingWork[]; queueCoverageComplete: boolean; offerings: ProgressionOfferingPreview[]; activeEvents: ProgressionEventWindow[]
}
export interface ProgressionState {
  config: ProgressionConfig; plan?: ProgressionPlan | null; lastAttemptAtMillis?: number | null
  lastError?: string | null; stale: boolean; refreshAfterMillis?: number | null
}
export type CampaignStatus = 'PAUSED' | 'RUNNING' | 'COMPLETED' | 'FAILED'
export interface CampaignStartRequest {
  goalId: string; character: string; previewCapturedAtMillis: number; progressUnits: number; maxActions: number; acknowledgeExecution: boolean
  trainingRecipeCode?: string | null; maxTrainingCrafts?: number
  helpers?: CampaignHelperRequest[]
  stages?: CampaignStageRequest[]
}
export interface CampaignStageRequest { kind: 'craft' | 'gather'; code: string; targetLevel: number; maxAttempts: number }
export interface CampaignStage extends CampaignStageRequest {
  id: string; skill: string; baselineLevel: number; attempts: number; lastLevel?: number | null; lastXp?: number | null
  pending: boolean; noXpObservations: number
}
export interface CampaignHelperRequest { character: string; itemCode: string; quantity: number; maxActions: number; stages?: CampaignStageRequest[] }
export interface CampaignDelivery { quantity: number; inventoryBefore: number; bankBefore: number; attempt: number }
export interface CampaignHelper extends Omit<CampaignHelperRequest, 'stages'> {
  stages?: CampaignStage[]
  id: string; allowedItems: string[]; allowedResources: string[]; taskId?: number | null; status: 'PENDING' | 'DELIVERED'
  deliveredUnits: number; baselineInventory?: number | null; actionAttempts: number; craftAttempts: number; pendingAction: boolean
  pendingDelivery?: CampaignDelivery | null; lastObservation?: string | null; noProgressObservations: number
  materialCommitments: Record<string, number>; materialShortages: Record<string, number>
}
export interface CampaignTraining {
  recipeCode: string; skill: string; baselineLevel: number; targetLevel: number; maxCrafts: number; craftAttempts: number
  lastLevel?: number | null; lastXp?: number | null; pendingCraft: boolean; noXpObservations: number
}
export type CampaignPhase = 'WAITING_HELPERS' | 'PREREQUISITES' | 'SOURCING' | 'TRAINING' | 'OBJECTIVE' | 'VERIFYING' | 'EQUIPPING' | 'RESTING' | 'FIGHTING'
export interface CampaignRecipe { skill: string; level: number; yield: number; ingredients: Record<string, number> }
export interface CampaignRun {
  id: string; goalId: string; season: number; gameVersion: string; achievement: string; objectiveType: string; target: string
  objectiveTotal: number; baselineProgress: number; targetProgress: number; character: string; maxActions: number
  allowedItems: string[]; allowedResources: string[]; createdAtMillis: number; expiresAtMillis: number; status: CampaignStatus
  taskId?: number | null; actionAttempts: number; noProgressObservations: number; lastObservation?: string | null
  pendingAction: boolean; reservedItems: Record<string, number>; lastProgress?: number | null; message: string
  rootYield: number; rootCraftAttempts: number
  training?: CampaignTraining | null; phase: CampaignPhase; recipes: Record<string, CampaignRecipe>
  materialCommitments: Record<string, number>; materialShortages: Record<string, number>
  helpers: CampaignHelper[]
  campaignId?: string | null
  combat?: CampaignCombat | null
  stages?: CampaignStage[]
}
export interface MultiGoalStartRequest { slices: CampaignStartRequest[]; maxActions: number; acknowledgeExecution: boolean }
export interface MultiGoalCampaign {
  id: string; runIds: string[]; maxActions: number; createdAtMillis: number; expiresAtMillis: number; status: CampaignStatus
  actionAttempts: number; activeRunId?: string | null; startedRunIds: string[]; waitingChecks: number; message: string
}
export interface CampaignExecutionState { runs: CampaignRun[]; campaigns: MultiGoalCampaign[] }
export interface RateWindow { limit: number; windowMillis: number; used: number }

export interface Catalog {
  // `reachable`: at least one tile the account can get to (achievement-locked areas and
  // event-only spawns are false).
  monsters: { code: string; name: string; level: number; type: string; reachable: boolean; drops?: string[] }[]
  resources: { code: string; name: string; skill: string; level: number; reachable: boolean }[]
  items: { code: string; name: string; level: number; type: string; craftSkill?: string }[]
  /** `contentType`: what the event spawns ('monster' | 'resource' | 'npc'). */
  events: { code: string; name: string; contentType: string; contentCode: string }[]
  raids: { code: string; name: string; monster: string }[]
  /** `permanent`: fixed map tile (not an event-only merchant); `reachable`: the tile is accessible now. */
  npcs?: { code: string; name: string; type: string; permanent: boolean; reachable: boolean }[]
}

/** What an NPC trades: `buyPrice` = we can buy it, `sellPrice` = we can sell it to them. */
export interface NpcItem { code: string; currency: string; buyPrice: number | null; sellPrice: number | null }
/** GET /api/events/active: a live event, what it spawned and where. */
export interface ActiveEvent {
  code: string; name: string; type: 'npc' | 'monster' | 'resource' | string; contentCode: string
  x: number; y: number; layer: string; expiresAtMillis?: number
}

export const TOOL_SKILLS = ['mining', 'woodcutting', 'fishing', 'alchemy', 'cooking'] as const
/** Mirrors domain `GearFocus`: AUTO = prospecting if the resource drops a `prospectFor` item, else wisdom. */
export type GearFocus = 'AUTO' | 'PROSPECTING' | 'WISDOM'

/** Mirrors engine `GearFocusConfig` (config kind `gear_focus`, key `default`). */
export interface GearFocusConfig { prospectFor: string[] }

/** Mirrors engine `TaskMasterConfig` (config kind `task_master`): item tasks to cancel and re-roll. */
export interface TaskMasterConfig { skipItems: string[]; skipIngredients: boolean; geBuy: TaskMasterGeBuy }
/** Mirrors engine `TaskMasterGeBuy`: buy item-task items on the Grand Exchange instead of gathering. */
export interface TaskMasterGeBuy {
  enabled: boolean
  keepGold: number
  maxPerTask: number
  maxPerDay: number
  maxPricePercent: number
}
/** Mirrors engine `DiscardConfig` (config kind `discard`): drops deleted instead of banked. */
export interface DiscardConfig { items: string[]; fights: boolean; gathering: boolean }
/** Mirrors engine `SharedGearConfig` (config kind `shared_gear`): scarce combat gear (runes) shared by priority. */
export interface SharedGearConfig {
  enabled: boolean
  runes: boolean
  items: string[]
  priority: string[]
  itemPriority: Record<string, string[]>
}
/** One item task the Task Master can hand out (GET /api/task-master-config/tasks). */
export interface ItemTaskDef { code: string; level: number; skill: string | null; minQuantity: number; maxQuantity: number }
/** Mirrors engine `FoodConfig` (config kind `food`, key `default`). maxFood 0 = no cap. */
export interface FoodConfig {
  adaptive: boolean
  lootReserveFights: number
  minFood: number
  maxFood: number
  healSafety: number
  restWhenCheaper: boolean
}

/** Mirrors engine `ToolKitConfig` (config kind `toolkit`, key `default`). */
export interface ToolKitConfig {
  enabled: boolean
  skills: string[]
  /** Claim order; unlisted characters follow in roster order. */
  priority: string[]
  perSkillPriority: Record<string, string[]>
  recycleSurplus: boolean
  spares: number
  syncPriority: number
  recyclePriority: number
}
/** Mirrors engine `ToolKitPlan`. */
export interface ToolKitPlan {
  skills: string[]
  /** character -> skill -> assigned tool code */
  assignments: Record<string, Record<string, string>>
  actions: Record<string, { deposit: Record<string, number>; withdraw: string[] }>
  surplus: Record<string, number>
  computedAtMillis: number
}
export interface ToolKitState { config: ToolKitConfig; plan: ToolKitPlan | null }

/** Mirrors engine `CleanupConfig` (config kind `cleanup`, key `default`). */
export interface CleanupConfig {
  types: string[]
  spares: number
  lookaheadLevels: number
  outlevelMargin: number
  keep: string[]
  protectIngredients: boolean
  protectLoadouts: boolean
  autoRecycle: boolean
  recyclePriority: number
  resourceGearMargin: number
  resourceFoodMargin: number
  resourceXpWindow: number
  resourceThinUses: number
  resourceIgnoreTypes: string[]
}
/** Mirrors engine `CleanupRow`: an owned item beaten on every stat by another owned item. */
export interface CleanupRow {
  code: string
  name: string
  type: string
  level: number
  bank: number
  inventory: number
  equipped: number
  kept: number
  keptFor: string[]
  surplus: number
  recyclable: number
  dominatedBy: string[]
  craftSkill?: string | null
  protectedBy?: string | null
}
/** Mirrors engine `ResourceUse`: something a resource can still become ([path] from the resource). */
export interface ResourceUse {
  code: string
  name: string
  type: string
  level: number
  /** gear | tool | consumable | xp | other | npc | task */
  kind: string
  reason: string
  path: string[]
  perUnit: number
  crafts: number
}
export interface NpcSellOffer { npc: string; npcName: string; price: number; currency: string; permanent: boolean }
/** Mirrors engine `ResourceRow`: verdict `unused` | `no_recipe` | `thin`. */
export interface ResourceRow {
  code: string
  name: string
  subtype: string
  level: number
  bank: number
  inventory: number
  verdict: 'unused' | 'no_recipe' | 'thin'
  uses?: ResourceUse[]
  taskTargets?: ResourceUse[]
  maxRecipeLevel?: number
  npcSell?: NpcSellOffer[]
  protectedBy?: string | null
}
export interface CleanupState {
  config: CleanupConfig
  report: { rows: CleanupRow[]; computedAtMillis: number; resources?: ResourceRow[] } | null
}
/** GET /api/cleanup/ge/{code}: Grand Exchange prices on demand. */
export interface GePrice {
  code: string
  recentSales: { price: number; quantity: number; soldAt: string }[]
  lowestSell?: number | null
  sellQuantity: number
  highestBuy?: number | null
  buyQuantity: number
}

export interface GeOrder { id: string; type: 'sell' | 'buy' | string; account?: string | null; code: string; quantity: number; price: number; createdAt: string; mine: boolean }
export interface GeOrdersPage { orders: GeOrder[]; page: number; pages: number; total: number }
/** GET /api/ge/market/{code}: listings cheapest first, buy orders best first. */
export interface GeMarket { code: string; sells: GeOrder[]; buys: GeOrder[]; recentSales: { price: number; quantity: number; soldAt: string }[] }
export interface GePending { id: string; source: string; description: string; gold: number; items: ItemQty[]; createdAt?: string | null }
export interface GeHistory { orderId: string; seller: string; buyer: string; code: string; quantity: number; price: number; soldAt: string }
/** Mirrors engine `GeSellRule`. */
export interface GeSellRule {
  itemCode: string; itemName?: string; enabled: boolean; keep: number; batch: number; minPrice: number
  undercut: boolean; fillBuyOrders: boolean; maxOpenOrders: number
}
/** Mirrors engine `GeBuyRule`. dailyCap 0 = unlimited. */
export interface GeBuyRule {
  itemCode: string; itemName?: string; enabled: boolean; maxPrice: number; targetQuantity: number; batch: number
  goldFloor: number; dailyCap: number
}
/** Mirrors engine `GeConfig` (config kind `ge`). */
export interface GeConfig {
  autoClaim: boolean; claimPriority: number; autoTrade: boolean; dryRun: boolean; priority: number
  sellRules: GeSellRule[]; buyRules: GeBuyRule[]
}
export interface GeConfigState { config: GeConfig; lastDecisions: string[]; lastTickMillis: number }

/** Mirrors engine `BankThreshold` (config kind `threshold`, keyed by item code). */
export interface BankThreshold {
  itemCode: string
  minQuantity: number
  action: 'craft' | 'gather'
  /** Crafts (craft) or gathers (gather) per queued task. */
  batch: number
  /** null = settings.defaultPriority */
  priority: number | null
  enabled: boolean
  resourceCode: string | null
  allowedCharacters: string[]
  /** Task Master won't take the item from the bank below minQuantity. */
  reserve: boolean
}
export interface ThresholdSettings { enabled: boolean; defaultPriority: number; failureBackoffMinutes: number }
export interface ThresholdStatus {
  itemCode: string
  bankQuantity: number
  state: 'ok' | 'queued' | 'blocked' | 'backoff' | 'disabled'
  detail: string | null
  taskId: number | null
  checkedAtMillis: number
}
export interface ThresholdsState {
  settings: ThresholdSettings
  rules: BankThreshold[]
  statuses: Record<string, ThresholdStatus>
}

/** Mirrors engine `KnownLoadout` (known_loadouts.json, served by /api/loadouts). */
export interface KnownLoadout {
  characterName: string
  exactLevel: number
  monsterCode: string
  optimizerVersion: string
  /** slot ('weapon', 'ring1', ...) -> item code */
  gear: Record<string, string>
  /** slot ('utility1'/'utility2') -> potion and quantity */
  utilities: Record<string, { code: string; quantity: number }>
  requiredItems: Record<string, number>
  validatedWinRate: number
  averageWinTurns?: number | null
  validatedAtEpochMs: number
}

/** Mirrors engine `EventConfig` / `EventGroupConfig` (stored under /configs/event). */
export interface EventGroupConfig {
  initiatorName: string; participantNames: string[]; tankOverride: string | null
  /** Queue priority for every member; null = the event's priority, or the EVENT (80) / RAID (90) default. */
  priority?: number | null
}
export interface EventConfig {
  eventCode: string; enabled: boolean; eligibleCharacters: string[]
  itemsToSell: ItemQty[]; itemsToBuy: ItemQty[]; designatedTrader: string | null
  minWinRate: number
  /** Boss events: one co-op group per party (earlier parties get first pick of the bank). */
  groups: EventGroupConfig[]
  /** Legacy single party; superseded by `groups`. */
  group: EventGroupConfig | null
  /** Queue priority for this event's tasks; null = EVENT default (80). */
  priority: number | null
  /** Per-character overrides of `priority` for solo tasks. */
  characterPriorities: Record<string, number>
}
/** Mirrors engine `RaidConfig` (stored under /configs/raid). */
export interface RaidConfig {
  raidCode: string; enabled: boolean; leadTimeMinutes: number
  /** One co-op group per party (earlier parties get first pick of the bank). */
  parties: EventGroupConfig[]
  /** Parties simulating below this win rate are skipped; 0 = never skip. */
  minWinRate: number
  /** Legacy single-party fields; superseded by `parties`. */
  initiatorName: string | null; participantNames: string[]; tankOverride: string | null
}

export interface CraftableIngredient { code: string; perCraft: number; have: number; missing: number }
export interface NpcBuy { npc: string; item: string; currency: string; priceEach: number; quantity: number }
/** A recipe with how many items can be crafted now (inventory + bank, or bank only). */
export interface Craftable {
  /** `maxCraftable` is in items; one craft action makes `yield` items (e.g. 4 cookies). */
  code: string; name: string; skill: string; level: number; maxCraftable: number; yield?: number
  ingredients: CraftableIngredient[]; npcBuy: NpcBuy[]
}

export const SKILLS = ['mining', 'woodcutting', 'fishing', 'alchemy', 'weaponcrafting', 'gearcrafting', 'jewelrycrafting', 'cooking'] as const
export interface CampaignCombat {
  monster: string; minWinRate: number; maxFightsWithoutProgress: number
  loadout?: Record<string, string> | null; predictedWinRate?: number | null
  fights: number; fightsSinceProgress: number; pendingFight: boolean
}

/** Mirrors server `MapTileDto` (GET /api/map). access: open | locked | blocked. */
export interface MapTile {
  id: number; x: number; y: number; layer: MapLayer; name: string; skin: string
  access: 'open' | 'locked' | 'blocked'
  contentType?: string | null; contentCode?: string | null
  transition?: { x: number; y: number; layer: MapLayer } | null
  missing?: string[]
}
export type MapLayer = 'overworld' | 'underground' | 'interior'
export interface MapData { dataDateMillis: number | null; tiles: MapTile[] }
/** Mirrors engine `CharacterPosition` (SSE `position`, GET /api/map/positions). */
export interface CharacterPosition {
  character: string; x: number; y: number; layer: MapLayer; skin?: string | null
  fromX?: number | null; fromY?: number | null; fromLayer?: MapLayer | null
  reason?: string | null; startedAt?: string | null; expiresAt?: string | null; updatedAtMillis: number
  /** Browser-side: when this update arrived (set by the live store). */
  receivedAtMillis?: number
}

/** GET /api/ge/listings: every open order of one type, grouped by item then account + price. */
export interface GeLine { account: string; price: number; quantity: number; listings: number; mine: boolean; orderIds: string[] }
export interface GeItem { code: string; quantity: number; orders: number; accounts: number; bestPrice: number; mineQuantity: number; lines: GeLine[] }
export interface GeListings { type: 'sell' | 'buy'; fetchedAtMillis: number; partial: boolean; totalOrders: number; items: GeItem[] }
export interface GeSale { price: number; quantity: number; soldAt: string }

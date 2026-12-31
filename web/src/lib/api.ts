/**
 * Tiny fetch wrapper for the backend. Every call is same-origin, so the browser sends the
 * HttpOnly session cookie automatically; we never see or store the key/token in JS.
 */
import type {
  Catalog, CharacterDto, CharacterProfile, CharacterSettings, LogLine, NextWork, TaskEdit, GeListings, GeSale, MapData, CharacterPosition, Me, MemberPlan, QueuedTask, RateWindow,
  StopCondition, TaskEvent, TaskRequirements, TaskSpec, EquipPlan, UtilityPlan, Craftable, CoopResult, CoopOptions, NpcItem,
  OfferingOverview, OfferingPreview, KnownLoadout, ToolKitConfig, ToolKitState, GearFocusConfig, FoodConfig,
  BankThreshold, ThresholdSettings, ThresholdsState, CleanupConfig, CleanupState, GePrice, ActiveEvent,
  GeOrdersPage, GeMarket, GeOrder, GeHistory, GePending, GeConfig, GeConfigState, TaskMasterConfig, DiscardConfig, SharedGearConfig, ItemTaskDef,
  ProgressionConfig, ProgressionState,
  CampaignStartRequest, CampaignExecutionState, MultiGoalStartRequest,
} from './types'

export class ApiError extends Error {
  constructor(public status: number, message: string) { super(message) }
}

/** Set by App.svelte: called on any 401 so the UI can fall back to the login screen. */
export let onUnauthorized: () => void = () => {}
export function setUnauthorizedHandler(fn: () => void) { onUnauthorized = fn }

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const res = await fetch(`/api${path}`, {
    method,
    headers: body !== undefined ? { 'Content-Type': 'application/json' } : undefined,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  })
  if (res.status === 401 && path !== '/login') onUnauthorized()
  if (!res.ok) {
    // Backend errors look like {"error": "..."}.
    const msg = await res.json().then((j) => j.error as string).catch(() => res.statusText)
    throw new ApiError(res.status, msg)
  }
  return res.status === 204 ? (undefined as T) : ((await res.json()) as T)
}

export interface CreateTask {
  spec: TaskSpec; priority?: number; assignedCharacter?: string
  requirements?: TaskRequirements; stopCondition?: StopCondition
  dedupeKey?: string; expiresAtMillis?: number
}

export const api = {
  me: () => request<Me>('GET', '/me'),
  progression: () => request<ProgressionState>('GET', '/progression'),
  refreshProgression: () => request<ProgressionState>('POST', '/progression/refresh'),
  saveProgression: (config: ProgressionConfig) => request<ProgressionState>('PUT', '/progression/config', config),
  campaignExecution: () => request<CampaignExecutionState>('GET', '/progression/execution'),
  approveCampaign: (requestBody: CampaignStartRequest) => request<CampaignExecutionState>('POST', '/progression/execution/approve', requestBody),
  approveMultiGoalCampaign: (body: MultiGoalStartRequest) => request<CampaignExecutionState>('POST', '/progression/execution/campaigns/approve', body),
  controlMultiGoalCampaign: (id: string, operation: 'resume' | 'pause' | 'stop') =>
    request<CampaignExecutionState>('POST', `/progression/execution/campaigns/${encodeURIComponent(id)}/${operation}`),
  controlCampaign: (id: string, operation: 'pause' | 'resume' | 'stop') =>
    request<CampaignExecutionState>('POST', `/progression/execution/${encodeURIComponent(id)}/${operation}`),
  login: (key: string) => request<Me>('POST', '/login', { key }),
  logout: () => request<void>('POST', '/logout'),

  tasks: (query = 'status=pending,claimed,running,suspended') => request<QueuedTask[]>('GET', `/tasks?${query}`),
  task: (id: number) => request<QueuedTask>('GET', `/tasks/${id}`),
  taskEvents: (id: number) => request<TaskEvent[]>('GET', `/tasks/${id}/events`),
  createTask: (t: CreateTask) => request<QueuedTask>('POST', '/tasks', t),
  createGroup: (g: { spec: TaskSpec; slots: { assignedCharacter?: string }[]; priority?: number; stopCondition?: StopCondition; expiresAtMillis?: number }) =>
    request<unknown>('POST', '/tasks/group', g),
  activeEvents: () => request<ActiveEvent[]>('GET', '/events/active'),
  editTask: (id: number, edit: TaskEdit) => request<QueuedTask>('PATCH', `/tasks/${id}`, edit),
  map: () => request<MapData>('GET', '/map'),
  positions: () => request<CharacterPosition[]>('GET', '/map/positions'),
  characterNext: () => request<Record<string, NextWork>>('GET', '/characters/next'),
  cancelTask: (id: number) => request<void>('POST', `/tasks/${id}/cancel`, { reason: 'cancelled from web UI' }),

  characters: () => request<CharacterDto[]>('GET', '/characters'),
  characterProfiles: () => request<CharacterProfile[]>('GET', '/characters/profiles'),
  characterDetails: (name: string) => request<CharacterProfile>('GET', `/characters/${name}/details`),
  saveSettings: (name: string, s: CharacterSettings) => request<CharacterSettings>('PUT', `/characters/${name}/settings`, s),

  configs: (kind: 'event' | 'raid' | 'offering') => request<Record<string, any>>('GET', `/configs/${kind}`),
  saveConfig: (kind: string, key: string, value: unknown) => request<void>('PUT', `/configs/${kind}/${key}`, value),
  deleteConfig: (kind: string, key: string) => request<void>('DELETE', `/configs/${kind}/${key}`),

  offerings: () => request<OfferingOverview>('GET', '/offerings'),
  offeringPreview: (character: string, offeringId: string) =>
    request<OfferingPreview>('GET', `/offerings/${encodeURIComponent(character)}/plan/${encodeURIComponent(offeringId)}`),

  bank: () => request<{ code: string; quantity: number }[]>('GET', '/bank'),
  bankGold: () => request<{ gold: number; slots: number; expansions: number; nextExpansionCost: number }>('GET', '/bank/gold'),

  loadouts: () => request<KnownLoadout[]>('GET', '/loadouts'),
  saveLoadout: (l: KnownLoadout) => request<KnownLoadout>('PUT', '/loadouts', l),
  /** Filters: character, monster, level, version (at least one), or { all: 'true' }. */
  deleteLoadouts: (filter: Record<string, string | number>) =>
    request<{ removed: number }>('DELETE', `/loadouts?${new URLSearchParams(
      Object.entries(filter).map(([k, v]) => [k, String(v)]),
    )}`),
  toolKit: () => request<ToolKitState>('GET', '/toolkit'),
  saveToolKit: (c: ToolKitConfig) => request<ToolKitState>('PUT', '/toolkit', c),
  gearFocus: () => request<GearFocusConfig>('GET', '/gear-focus'),
  saveGearFocus: (c: GearFocusConfig) => request<GearFocusConfig>('PUT', '/gear-focus', c),
  foodConfig: () => request<FoodConfig>('GET', '/food-config'),
  saveFoodConfig: (c: FoodConfig) => request<FoodConfig>('PUT', '/food-config', c),
  taskMasterConfig: () => request<TaskMasterConfig>('GET', '/task-master-config'),
  saveTaskMasterConfig: (c: TaskMasterConfig) => request<TaskMasterConfig>('PUT', '/task-master-config', c),
  discardConfig: () => request<DiscardConfig>('GET', '/discard-config'),
  saveDiscardConfig: (c: DiscardConfig) => request<DiscardConfig>('PUT', '/discard-config', c),
  sharedGearConfig: () => request<SharedGearConfig>('GET', '/shared-gear-config'),
  saveSharedGearConfig: (c: SharedGearConfig) => request<SharedGearConfig>('PUT', '/shared-gear-config', c),
  taskMasterItemTasks: () => request<ItemTaskDef[]>('GET', '/task-master-config/tasks'),
  refreshToolKit: () => request<ToolKitState>('POST', '/toolkit/refresh'),
  thresholds: () => request<ThresholdsState>('GET', '/thresholds'),
  refreshThresholds: () => request<ThresholdsState>('POST', '/thresholds/refresh'),
  saveThresholdSettings: (s: ThresholdSettings) => request<ThresholdsState>('PUT', '/thresholds/settings', s),
  saveThreshold: (t: BankThreshold) =>
    request<ThresholdsState>('PUT', `/thresholds/${encodeURIComponent(t.itemCode)}`, t),
  deleteThreshold: (itemCode: string) =>
    request<ThresholdsState>('DELETE', `/thresholds/${encodeURIComponent(itemCode)}`),
  rates: () => request<{ buckets: Record<string, RateWindow[]>; topPaths?: { key: string; count: number }[] }>('GET', '/rates'),
  cleanup: () => request<CleanupState>('GET', '/cleanup'),
  refreshCleanup: () => request<CleanupState>('POST', '/cleanup/refresh'),
  saveCleanup: (c: CleanupConfig) => request<CleanupState>('PUT', '/cleanup', c),
  gePrice: (code: string) => request<GePrice>('GET', `/cleanup/ge/${code}`),
  geOrders: (type: 'sell' | 'buy', code = '', page = 1) =>
    request<GeOrdersPage>('GET', `/ge/orders?type=${type}&page=${page}${code ? `&code=${encodeURIComponent(code)}` : ''}`),
  geMarket: (code: string) => request<GeMarket>('GET', `/ge/market/${encodeURIComponent(code)}`),
  geListings: (type: 'sell' | 'buy', refresh = false) => request<GeListings>('GET', `/ge/listings?type=${type}${refresh ? '&refresh=true' : ''}`),
  geSales: (code: string) => request<GeSale[]>('GET', `/ge/sales/${encodeURIComponent(code)}`),
  geMyOrders: () => request<GeOrder[]>('GET', '/ge/my-orders'),
  geHistory: () => request<GeHistory[]>('GET', '/ge/history'),
  gePending: () => request<GePending[]>('GET', '/ge/pending'),
  geConfig: () => request<GeConfigState>('GET', '/ge/config'),
  saveGeConfig: (c: GeConfig) => request<GeConfigState>('PUT', '/ge/config', c),
  runGeAuto: () => request<GeConfigState>('POST', '/ge/config/run'),
  logs: (character?: string) => request<LogLine[]>('GET', `/logs?limit=300${character ? `&character=${character}` : ''}`),
  resume: () => request<void>('POST', '/control/resume'),

  content: () => request<Catalog>('GET', '/content'),
  npcItems: (npcCode: string) => request<NpcItem[]>('GET', `/content/npcs/${encodeURIComponent(npcCode)}/items`),
  /** Recipes + max craftable. No character = bank only. `all` = include above-level recipes. */
  craftable: (character: string, all = false) =>
    request<Craftable[]>('GET', `/craftable?skill=all&all=${all}${character ? `&character=${encodeURIComponent(character)}` : ''}`),
  simLoadout: (character: string, monsterCode: string) =>
    request<{ baselineWinRate: number; winRate: number; equip: EquipPlan[]; utilities: UtilityPlan[] }>(
      'POST', '/sim/loadout', { character, monsterCode }),
  simCoop: (members: string[], monsterCode: string, tankOverride?: string, deep = false) =>
    request<CoopResult>('POST', '/sim/coop', { members, monsterCode, tankOverride: tankOverride || undefined, deep }),
  evaluateCoop: (members: string[], monsterCode: string, tankOverride: string | undefined,
    loadouts: Record<string, Record<string, string>>, utilities: Record<string, Record<string, string>>) =>
    request<CoopResult>('POST', '/sim/coop/evaluate', { members, monsterCode, tankOverride: tankOverride || undefined, loadouts, utilities }),
  coopOptions: (members: string[]) =>
    request<CoopOptions>('GET', `/sim/coop/options?members=${encodeURIComponent(members.join(','))}`),
}

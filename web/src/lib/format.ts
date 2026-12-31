/** Small display helpers. */
import type { QueuedTask, TaskSpec } from './types'

const dropNote = (s: { discardItems?: string[]; keepItems?: string[] }) =>
  (s.discardItems?.length ? ` (discard ${s.discardItems.join(', ')})` : '') + (s.keepItems?.length ? ` (keep ${s.keepItems.join(', ')})` : '')

export function describeSpec(s: TaskSpec): string {
  switch (s.kind) {
    case 'gather': return `Gather ${s.resourceCode}${s.targetItemCode ? ` → ${s.targetItemCode}` : ''}`
    case 'fight': return `Fight ${s.monsterCode}${dropNote(s)}`
    case 'craft': return `Craft ${s.itemCode} (${s.mode.toLowerCase()}${s.enhancedRecycle ? ', enhanced' : ''}${s.targetQuantity ? ` ×${s.targetQuantity}` : ''})`
    case 'task_master': return `Task master (${s.taskType})`
    case 'bank_withdraw': return `Withdraw ${s.quantity}× ${s.itemCode}`
    case 'bank_recycle': return `Recycle ${s.quantity}× ${s.itemCode} from bank`
    case 'bank_delete': return `Delete ${s.quantity}× ${s.itemCode} from bank`
    case 'bank_use': return `Use ${s.quantity}× ${s.itemCode} from bank`
    case 'bank_expand': return `Buy ${s.count} bank expansion${s.count === 1 ? '' : 's'}${s.maxCost ? ` (≤ ${s.maxCost.toLocaleString()} gold each)` : ''}`
    case 'task_exchange': return `Exchange tasks coins ×${s.count} at the Task Master${s.keepCoins ? ` (keep ${s.keepCoins} in bank)` : ''}`
    case 'inventory_deposit': return `Deposit ${s.quantity}× ${s.itemCode}`
    case 'inventory_recycle': return `Recycle ${s.quantity}× ${s.itemCode}`
    case 'bulk_bank_withdraw': return `Withdraw ${s.items.length} items`
    case 'bulk_inventory_deposit': return `Deposit ${s.items.length} items`
    case 'gold_deposit': return `Deposit ${s.quantity > 0 ? s.quantity : 'all'} gold`
    case 'gold_withdraw': return `Withdraw ${s.quantity > 0 ? s.quantity : 'all'} gold`
    case 'npc_buy': return `Buy ${s.items.map((i) => `${i.quantity}× ${i.code}`).join(', ')} from ${s.npcName ?? s.npcCode}`
    case 'boss_fight': return `${s.raidCode ? 'Raid' : s.eventCode ? 'Event boss' : 'Boss'} ${s.monsterCode}`
    case 'event_gather': return `Event gather ${s.resourceCode}`
    case 'event_npc': return `Event NPC ${s.npcName ?? s.npcCode}${s.buy?.length ? `: buy ${s.buy.map((b) => `${b.quantity}× ${b.code}`).join(', ')}` : ''}`
    case 'event_fight': return `Event fight ${s.monsterName ?? s.monsterCode}${dropNote(s)}`
    case 'daily_offering': return s.offeringId
      ? `Offering ${s.offeringId}`
      : `Daily offerings${s.categories?.length ? ` (${s.categories.join(', ')})` : ''}`
    case 'toolkit_sync': return 'Sync tool kit'
    case 'campaign_run': return `Campaign slice ${s.runId}${s.helperId ? ` · ${s.helperId}` : ''}`
    case 'ge_sell': return `GE ${s.listRemainder === false ? 'fill' : 'sell'} ${s.quantity}× ${s.itemCode} ${s.listRemainder === false && !s.buyOrderId ? `into buy orders ≥${s.price}` : s.buyOrderId ? `into order @${s.price}` : s.undercut === false ? `@${s.price}` : `(undercut, min ${s.price})`}`
    case 'ge_buy': return `GE buy ${s.quantity}× ${s.itemCode} ≤${s.maxPrice}`
    case 'ge_buy_order': return `GE buy order ${s.quantity}× ${s.itemCode} @${s.price}`
    case 'ge_cancel': return `GE cancel order${s.itemCode ? ` (${s.itemCode})` : ''}`
    case 'ge_claim': return s.pendingIds?.length ? `Claim ${s.pendingIds.length} pending item(s)` : 'Claim all pending items'
  }
}

export function describeTask(t: QueuedTask): string {
  const role = t.groupRole === 'initiator' ? ' [initiator]' : t.groupRole === 'participant' ? ' [participant]' : ''
  return describeSpec(t.spec) + role
}

/** Pass `now` from a reactive clock so the label re-renders as time passes. */
export function ago(ms: number, now: number = Date.now()): string {
  const s = Math.max(0, Math.round((now - ms) / 1000))
  if (s < 60) return `${s}s ago`
  if (s < 3600) return `${Math.round(s / 60)}m ago`
  return `${Math.round(s / 3600)}h ago`
}

export const time = (ms: number) => new Date(ms).toLocaleTimeString()

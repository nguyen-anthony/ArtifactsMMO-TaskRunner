<!-- Bank contents with a search box, plus quick "withdraw to character" and API rate usage. -->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import { live } from '../lib/live.svelte'
  import BankThresholds from '../components/BankThresholds.svelte'
  import BankCleanup from '../components/BankCleanup.svelte'
  import GeSellDialog from '../components/GeSellDialog.svelte'
  import GeRules from '../components/GeRules.svelte'
  import type { CharacterDto, RateWindow } from '../lib/types'

  let thresholdEdit = $state<string | null>(null)
  let selling = $state<string | null>(null)

  let items = $state<{ code: string; quantity: number }[]>([])
  let rates = $state<Record<string, RateWindow[]>>({})
  let characters = $state<CharacterDto[]>([])
  let filter = $state('')
  let target = $state('')
  let taskPriority = $state(60)
  let message = $state('')
  let error = $state('')

  // Re-read whenever the stream reports a bank change (reading live.bankTick subscribes).
  $effect(() => {
    live.bankTick
    api.bank().then((b) => (items = b)).catch((e) => (error = e.message))
  })
  api.characters().then((c) => { characters = c; target = c[0]?.name ?? '' })

  // ── Gold ── (bank gold isn't in the item snapshot; refreshed on bank ticks and on demand)
  let bankGold = $state<number | null>(null)
  let bankInfo = $state<{ slots: number; expansions: number; nextExpansionCost: number } | null>(null)
  const loadGold = () => {
    api.bankGold().then((g) => { bankGold = g.gold; bankInfo = g }).catch(() => {})
    api.characters().then((c) => (characters = c)).catch(() => {})
  }
  $effect(() => { live.bankTick; loadGold() })
  const carriedGold = $derived(characters.reduce((s, c) => s + (c.gold ?? 0), 0))

  async function depositGold(names: string[]) {
    try {
      const ids: number[] = []
      for (const n of names) {
        const t = await api.createTask({ spec: { kind: 'gold_deposit', quantity: 0 }, assignedCharacter: n, priority: Number(taskPriority) || 60 })
        ids.push(t.id)
      }
      message = `Queued gold deposit for ${names.join(', ')} (${ids.map((i) => `#${i}`).join(', ')})`
    } catch (e: any) { error = e.message }
  }

  async function buyExpansion() {
    if (!bankInfo || !target) return
    const cost = bankInfo.nextExpansionCost
    const n = Number(prompt(
      `Buy how many 20-slot bank expansions with ${target}?\nNext one costs ${cost.toLocaleString()} gold (later ones cost more). ` +
      `Gold is taken from ${target}, topped up from the bank.`, '1'))
    if (!Number.isFinite(n) || n < 1) return
    try {
      // A single purchase is capped at the price shown, so a price change can't surprise you.
      const spec = { kind: 'bank_expand' as const, count: Math.floor(n), maxCost: n === 1 ? cost : 0 }
      const t = await api.createTask({ spec, assignedCharacter: target, priority: Number(taskPriority) || 60 })
      message = `Queued bank expansion task #${t.id}`
    } catch (e: any) { error = e.message }
  }

  async function exchangeCoins() {
    if (!target) return
    const have = items.find((i) => i.code === 'tasks_coin')?.quantity ?? 0
    const n = Number(prompt(
      `Exchange tasks coins at the Task Master with ${target}: how many exchanges?\n` +
      `Each costs ${COINS_PER_EXCHANGE} coins for a random reward (bank has ${have}, enough for ${Math.floor(have / COINS_PER_EXCHANGE)}).`,
      String(Math.max(1, Math.floor(have / COINS_PER_EXCHANGE)))))
    if (!Number.isFinite(n) || n < 1) return
    const keep = Number(prompt('Keep how many tasks coins in the bank (e.g. for cancelling tasks)?', '0'))
    if (!Number.isFinite(keep) || keep < 0) return
    try {
      const t = await api.createTask({
        spec: { kind: 'task_exchange', count: Math.floor(n), keepCoins: Math.floor(keep) },
        assignedCharacter: target, priority: Number(taskPriority) || 60,
      })
      message = `Queued tasks coin exchange task #${t.id} (${Math.floor(n)} exchanges, rewards banked)`
    } catch (e: any) { error = e.message }
  }
  const COINS_PER_EXCHANGE = 6

  async function withdrawGold() {
    const q = Number(prompt(`Withdraw how much gold to ${target}? (0 = all ${bankGold ?? ''})`, '0'))
    if (!Number.isFinite(q) || q < 0) return
    try {
      const t = await api.createTask({ spec: { kind: 'gold_withdraw', quantity: Math.floor(q) }, assignedCharacter: target, priority: Number(taskPriority) || 60 })
      message = `Queued gold withdraw task #${t.id}`
    } catch (e: any) { error = e.message }
  }
  const loadRates = () => api.rates().then((r) => (rates = r.buckets)).catch(() => {})
  loadRates()
  $effect(() => { const t = setInterval(loadRates, 5000); return () => clearInterval(t) })

  // $derived recomputes only when `items` or `filter` change.
  const shown = $derived(items.filter((i) => i.code.includes(filter.toLowerCase())))

  async function withdraw(code: string) {
    const q = Number(prompt(`Withdraw how many ${code} to ${target}?`, '1'))
    if (!q) return
    try {
      const t = await api.createTask({ spec: { kind: 'bank_withdraw', itemCode: code, quantity: q }, assignedCharacter: target, priority: Number(taskPriority) || 60 })
      message = `Queued withdraw task #${t.id}`
    } catch (e: any) { error = e.message }
  }

  // Only weapon/gear/jewelry crafts can be recycled; code -> { name, craftSkill }.
  const RECYCLABLE = new Set(['weaponcrafting', 'gearcrafting', 'jewelrycrafting'])
  let recyclable = $state<Record<string, { name: string; craftSkill: string }>>({})
  let itemNames = $state<Record<string, string>>({})
  let consumables = $state<Set<string>>(new Set())
  catalog().then((c) => {
    itemNames = Object.fromEntries(c.items.map((i) => [i.code, i.name]))
    consumables = new Set(c.items.filter((i) => i.type === 'consumable').map((i) => i.code))
    recyclable = Object.fromEntries(
      c.items.filter((i) => i.craftSkill && RECYCLABLE.has(i.craftSkill))
        .map((i) => [i.code, { name: i.name, craftSkill: i.craftSkill! }]),
    )
  }).catch(() => {})

  async function recycle(code: string, have: number) {
    const info = recyclable[code]
    if (!info) return
    const q = Math.min(Number(prompt(`Recycle how many ${info.name} (bank has ${have}) with ${target}?`, String(have))), have)
    if (!q || q < 1) return
    try {
      const t = await api.createTask({
        spec: { kind: 'bank_recycle', itemCode: code, itemName: info.name, quantity: q, craftSkill: info.craftSkill },
        assignedCharacter: target, priority: Number(taskPriority) || 60,
      })
      message = `Queued recycle task #${t.id} (${q}× ${info.name}, batched to fit ${target}'s inventory)`
    } catch (e: any) { error = e.message }
  }

  async function useItem(code: string, have: number) {
    const name = itemNames[code] ?? code
    const q = Math.min(Number(prompt(`Use how many ${name} (bank has ${have}) with ${target}?`, String(have))), have)
    if (!q || q < 1) return
    try {
      const t = await api.createTask({
        spec: { kind: 'bank_use', itemCode: code, itemName: name, quantity: Math.floor(q) },
        assignedCharacter: target, priority: Number(taskPriority) || 60,
      })
      message = `Queued use task #${t.id} (${Math.floor(q)}× ${name}, batched to fit ${target}'s inventory)`
    } catch (e: any) { error = e.message }
  }

  const windowLabel = (ms: number) => (ms >= 3_600_000 ? '/h' : ms >= 60_000 ? '/min' : '/s')
</script>

<div class="panel" style="margin-bottom:12px">
  <strong>API rate usage</strong>
  <div class="row">
    {#each Object.entries(rates) as [bucket, windows]}
      <div><span class="muted">{bucket}</span> {windows.map((w) => `${w.used}/${w.limit}${windowLabel(w.windowMillis)}`).join(' · ')}</div>
    {/each}
  </div>
</div>

<div class="panel" style="margin-bottom:12px">
  <div class="row" style="justify-content:space-between">
    <strong>Gold — bank: {bankGold ?? '…'} · characters: {carriedGold}</strong>
    <div class="row">
      <label title="Priority for gold deposit/withdraw tasks (shared with the Priority box below)">Priority <input type="number" style="width:60px" bind:value={taskPriority} /></label>
      <button onclick={() => depositGold(characters.filter((c) => (c.gold ?? 0) > 0).map((c) => c.name))}
              disabled={!characters.some((c) => (c.gold ?? 0) > 0)}>Deposit all characters' gold</button>
      <button onclick={withdrawGold} disabled={!target}>Withdraw to {target || '…'}</button>
      <button onclick={loadGold} title="Refresh gold">↻</button>
    </div>
  </div>
  {#if bankInfo}
    <div class="row">
      <span>Bank slots: {items.length} / {bankInfo.slots} ({bankInfo.expansions} expansions) · next expansion {bankInfo.nextExpansionCost.toLocaleString()} gold</span>
      <button onclick={buyExpansion} disabled={!target}
              title="Queue a task for the selected character to buy a 20-slot bank expansion">Buy expansion with {target || '…'}</button>
      <button onclick={exchangeCoins} disabled={!target || (items.find((i) => i.code === 'tasks_coin')?.quantity ?? 0) < COINS_PER_EXCHANGE}
              title="Trade tasks coins at the Task Master for random rewards (gems, crystals, …); rewards go to the bank">Exchange tasks coins with {target || '…'}</button>
    </div>
  {/if}
  <div class="row">
    {#each characters as c}
      <span>{c.name}: {c.gold ?? '?'}
        {#if (c.gold ?? 0) > 0}<button class="small" onclick={() => depositGold([c.name])}>Deposit</button>{/if}
      </span>
    {/each}
  </div>
</div>

<BankThresholds bind:editCode={thresholdEdit} characters={characters.map((c) => c.name)} />

<BankCleanup {target} />

<GeRules mode="sell" />

<div class="row" style="margin-bottom:12px">
  <label>Search <input bind:value={filter} placeholder="item code" /></label>
  <label>Character
    <select bind:value={target}>{#each characters as c}<option>{c.name}</option>{/each}</select>
  </label>
  <label title="Priority for Withdraw/Recycle/Use and gold tasks">Priority <input type="number" style="width:60px" bind:value={taskPriority} /></label>
  {#if message}<span>{message}</span>{/if}
  {#if error}<span class="error">{error}</span>{/if}
</div>

<div class="panel">
  <table>
    <thead><tr><th>Item</th><th>Quantity</th><th></th></tr></thead>
    <tbody>
      {#each shown as i (i.code)}
        <tr><td>{i.code}</td><td>{i.quantity}</td><td>
          <button onclick={() => withdraw(i.code)}>Withdraw</button>
          {#if recyclable[i.code]}<button onclick={() => recycle(i.code, i.quantity)}>Recycle</button>{/if}
          {#if consumables.has(i.code)}<button onclick={() => useItem(i.code, i.quantity)}>Use</button>{/if}
          <button onclick={() => (selling = i.code)}>Sell on GE</button>
          <button onclick={() => { thresholdEdit = i.code; window.scrollTo({ top: 0, behavior: 'smooth' }) }}>Threshold</button>
        </td></tr>
      {/each}
    </tbody>
  </table>
</div>

{#if selling}
  <GeSellDialog code={selling} name={itemNames[selling] ?? selling} have={items.find((i) => i.code === selling)?.quantity ?? 0}
    characters={characters.map((c) => c.name)} bind:target bind:priority={taskPriority}
    onclose={() => (selling = null)} onqueued={(m) => (message = m)} />
{/if}

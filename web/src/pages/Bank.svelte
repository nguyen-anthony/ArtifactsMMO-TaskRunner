<!--
  Bank: searchable image grid of the bank (the main view), an item card for actions, gold/account
  actions in a menu, and restock/cleanup/auto-sell rules in a side drawer.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import { live } from '../lib/live.svelte'
  import { prefs } from '../lib/prefs.svelte'
  import { ITEM_CATEGORIES, itemCategory, itemImage, shortQty, type ItemCategory } from '../lib/images'
  import BankAutomationDrawer, { type AutomationTab } from '../components/BankAutomationDrawer.svelte'
  import BankItemCard from '../components/BankItemCard.svelte'
  import GeSellDialog from '../components/GeSellDialog.svelte'
  import type { BankThreshold, CharacterDto, ThresholdStatus } from '../lib/types'

  let thresholdEdit = $state<string | null>(null)
  let selling = $state<string | null>(null)

  let items = $state<{ code: string; quantity: number }[]>([])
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
  async function withdraw(code: string, q: number) {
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
  let itemTypes = $state<Record<string, string>>({})
  catalog().then((c) => {
    itemNames = Object.fromEntries(c.items.map((i) => [i.code, i.name]))
    itemTypes = Object.fromEntries(c.items.map((i) => [i.code, i.type]))
    consumables = new Set(c.items.filter((i) => i.type === 'consumable').map((i) => i.code))
    recyclable = Object.fromEntries(
      c.items.filter((i) => i.craftSkill && RECYCLABLE.has(i.craftSkill))
        .map((i) => [i.code, { name: i.name, craftSkill: i.craftSkill! }]),
    )
  }).catch(() => {})

  async function recycle(code: string, q: number) {
    const info = recyclable[code]
    if (!info || !q || q < 1) return
    try {
      const t = await api.createTask({
        spec: { kind: 'bank_recycle', itemCode: code, itemName: info.name, quantity: q, craftSkill: info.craftSkill },
        assignedCharacter: target, priority: Number(taskPriority) || 60,
      })
      message = `Queued recycle task #${t.id} (${q}× ${info.name}, batched to fit ${target}'s inventory)`
    } catch (e: any) { error = e.message }
  }

  async function useItem(code: string, q: number) {
    const name = itemNames[code] ?? code
    if (!q || q < 1) return
    try {
      const t = await api.createTask({
        spec: { kind: 'bank_use', itemCode: code, itemName: name, quantity: Math.floor(q) },
        assignedCharacter: target, priority: Number(taskPriority) || 60,
      })
      message = `Queued use task #${t.id} (${Math.floor(q)}× ${name}, batched to fit ${target}'s inventory)`
    } catch (e: any) { error = e.message }
  }

  // ── Grid: search, category, sort ──
  let category = $state<ItemCategory | 'All'>('All')
  let sort = $state<'category' | 'name' | 'quantity'>('category')
  let searchBox = $state<HTMLInputElement | null>(null)
  const nameOf = (code: string) => itemNames[code] ?? code
  const catOf = (code: string) => itemCategory(itemTypes[code])
  const counts = $derived(items.reduce<Record<string, number>>((m, i) => { const c = catOf(i.code); m[c] = (m[c] ?? 0) + 1; return m }, {}))
  const shown = $derived.by(() => {
    const q = filter.trim().toLowerCase()
    const list = items.filter((i) => (category === 'All' || catOf(i.code) === category) &&
      (!q || i.code.includes(q.replace(/\s+/g, '_')) || nameOf(i.code).toLowerCase().includes(q)))
    const byName = (a: { code: string }, b: { code: string }) => nameOf(a.code).localeCompare(nameOf(b.code))
    if (sort === 'name') return list.sort(byName)
    if (sort === 'quantity') return list.sort((a, b) => b.quantity - a.quantity)
    return list.sort((a, b) => ITEM_CATEGORIES.indexOf(catOf(a.code)) - ITEM_CATEGORIES.indexOf(catOf(b.code)) || byName(a, b))
  })

  // "/" focuses the search box (unless typing somewhere already).
  function onkeydown(e: KeyboardEvent) {
    const t = e.target as HTMLElement
    if (e.key === '/' && !['INPUT', 'TEXTAREA', 'SELECT'].includes(t.tagName)) { e.preventDefault(); searchBox?.focus() }
  }

  // ── Markers: restock thresholds and GE auto-sell rules ──
  let thresholds = $state<Record<string, BankThreshold>>({})
  let thresholdStatus = $state<Record<string, ThresholdStatus>>({})
  let sellRules = $state<Set<string>>(new Set())
  const loadMarkers = () => {
    api.thresholds().then((t) => {
      thresholds = Object.fromEntries(t.rules.map((r) => [r.itemCode, r]))
      thresholdStatus = t.statuses
    }).catch(() => {})
    api.geConfig().then((g) => (sellRules = new Set(g.config.sellRules.filter((r) => r.enabled).map((r) => r.itemCode)))).catch(() => {})
  }
  $effect(() => { live.bankTick; loadMarkers() })
  const below = (code: string, qty: number) => { const t = thresholds[code]; return !!t?.enabled && qty < t.minQuantity }

  // ── Item card and automation drawer ──
  let opened = $state<string | null>(null)
  const openedItem = $derived(opened ? items.find((i) => i.code === opened) ?? null : null)
  let drawer = $state(false)
  let drawerTab = $state<AutomationTab>('restock')
  function openAutomation(tab: AutomationTab, code: string | null = null) {
    drawerTab = tab
    thresholdEdit = code
    opened = null
    drawer = true
  }
  function closeAutomation() { drawer = false; loadMarkers() }
</script>

<svelte:window {onkeydown} />

<div class="bar panel">
  <div class="row top">
    <input class="search" bind:this={searchBox} bind:value={filter} placeholder="Search items…  ( / )" aria-label="Search items" />
    <div class="summary">
      <span>{items.length} / {bankInfo?.slots ?? '…'} slots</span>
      <details class="menu">
        <summary>{(bankGold ?? 0).toLocaleString()} gold <span class="muted">+ {carriedGold.toLocaleString()} carried</span></summary>
        <div class="panel dropdown">
          <div class="row">
            <button onclick={() => depositGold(characters.filter((c) => (c.gold ?? 0) > 0).map((c) => c.name))}
                    disabled={!characters.some((c) => (c.gold ?? 0) > 0)}>Deposit everyone's gold</button>
            <button onclick={withdrawGold} disabled={!target}>Withdraw to {target || '…'}</button>
            <button onclick={loadGold} title="Refresh gold">↻</button>
          </div>
          <table class="compact">
            <tbody>
              {#each characters as c (c.name)}
                <tr><td>{c.name}</td><td>{(c.gold ?? 0).toLocaleString()}</td>
                  <td>{#if (c.gold ?? 0) > 0}<button class="small" onclick={() => depositGold([c.name])}>Deposit</button>{/if}</td></tr>
              {/each}
            </tbody>
          </table>
          {#if bankInfo}
            <div class="row">
              <button onclick={buyExpansion} disabled={!target}
                      title="{bankInfo.expansions} expansions so far">Buy bank expansion ({bankInfo.nextExpansionCost.toLocaleString()} gold)</button>
              <button onclick={exchangeCoins} disabled={!target || (items.find((i) => i.code === 'tasks_coin')?.quantity ?? 0) < COINS_PER_EXCHANGE}
                      title="Trade tasks coins at the Task Master for random rewards; rewards go to the bank">Exchange tasks coins</button>
            </div>
          {/if}
          <label title="Priority of the tasks queued from this page">Task priority <input type="number" style="width:70px" bind:value={taskPriority} /></label>
        </div>
      </details>
      <label class="inline">Acting as
        <select bind:value={target}>{#each characters as c (c.name)}<option>{c.name}</option>{/each}</select>
      </label>
      <button onclick={() => openAutomation('restock')}>⚙ Automation</button>
    </div>
  </div>
  <div class="row filters">
    <div class="chips">
      <button class:active={category === 'All'} onclick={() => (category = 'All')}>All <span class="muted">{items.length}</span></button>
      {#each ITEM_CATEGORIES as c (c)}
        {#if counts[c]}<button class:active={category === c} onclick={() => (category = c)}>{c} <span class="muted">{counts[c]}</span></button>{/if}
      {/each}
    </div>
    <div class="row">
      <label class="inline">Sort
        <select bind:value={sort}><option value="category">Category</option><option value="name">Name</option><option value="quantity">Quantity</option></select>
      </label>
      <div class="chips" title="Tile size">
        <button class:active={prefs.bankTileSize === 48} onclick={() => (prefs.bankTileSize = 48)}>Compact</button>
        <button class:active={prefs.bankTileSize === 64} onclick={() => (prefs.bankTileSize = 64)}>Comfortable</button>
      </div>
    </div>
  </div>
  {#if message}<div>{message}</div>{/if}
  {#if error}<div class="error">{error}</div>{/if}
</div>

<div class="tiles" style="--tile:{prefs.bankTileSize}px">
  {#each shown as i (i.code)}
    {@const t = thresholds[i.code]}
    <button class="tile" class:selected={opened === i.code} onclick={() => (opened = i.code)}
            title="{nameOf(i.code)}: {i.quantity.toLocaleString()}{t ? ` · restock below ${t.minQuantity}` : ''}{sellRules.has(i.code) ? ' · auto-sell' : ''}">
      <img src={itemImage(i.code)} alt={nameOf(i.code)} loading="lazy" width={prefs.bankTileSize - 8} height={prefs.bankTileSize - 8} />
      <span class="qty">{shortQty(i.quantity)}</span>
      {#if t}<span class="dot" class:low={below(i.code, i.quantity)} class:queued={thresholdStatus[i.code]?.state === 'queued'}></span>{/if}
      {#if sellRules.has(i.code)}<span class="tag">GE</span>{/if}
    </button>
  {:else}
    <p class="muted">{items.length ? 'No items match.' : 'Loading…'}</p>
  {/each}
</div>

{#if openedItem}
  <BankItemCard code={openedItem.code} name={nameOf(openedItem.code)} quantity={openedItem.quantity} {target}
    canRecycle={!!recyclable[openedItem.code]} canUse={consumables.has(openedItem.code)}
    threshold={thresholds[openedItem.code] ?? null}
    onwithdraw={(q) => { withdraw(openedItem.code, q); opened = null }}
    onrecycle={(q) => { recycle(openedItem.code, q); opened = null }}
    onuse={(q) => { useItem(openedItem.code, q); opened = null }}
    onsell={() => { selling = openedItem.code; opened = null }}
    onthreshold={() => openAutomation('restock', openedItem.code)}
    onclose={() => (opened = null)} />
{/if}

{#if drawer}
  <BankAutomationDrawer bind:tab={drawerTab} bind:editCode={thresholdEdit} characters={characters.map((c) => c.name)} {target}
    onclose={closeAutomation} />
{/if}

{#if selling}
  <GeSellDialog code={selling} name={itemNames[selling] ?? selling} have={items.find((i) => i.code === selling)?.quantity ?? 0}
    characters={characters.map((c) => c.name)} bind:target bind:priority={taskPriority}
    onclose={() => (selling = null)} onqueued={(m) => (message = m)} />
{/if}

<style>
  .bar { position: sticky; top: 0; z-index: 5; margin-bottom: 12px; display: flex; flex-direction: column; gap: 8px; }
  .top { justify-content: space-between; align-items: center; }
  .search { flex: 1; min-width: 220px; font-size: 15px; padding: 8px 10px; }
  .summary { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
  .inline { flex-direction: row; align-items: center; gap: 6px; }
  .filters { justify-content: space-between; align-items: center; }
  .chips { display: flex; gap: 4px; flex-wrap: wrap; }
  .chips button { border-radius: 14px; padding: 3px 10px; font-size: 13px; }
  .chips button.active { border-color: var(--accent); color: var(--accent); }
  .menu { position: relative; }
  .menu summary { cursor: pointer; list-style: none; padding: 4px 8px; border: 1px solid var(--border); border-radius: 6px; }
  .menu summary::-webkit-details-marker { display: none; }
  .dropdown { position: absolute; right: 0; top: calc(100% + 4px); z-index: 6; width: 360px; display: flex; flex-direction: column; gap: 8px; }
  .compact td { padding: 3px 6px; }
  .small { font-size: 12px; }

  .tiles { display: grid; grid-template-columns: repeat(auto-fill, var(--tile)); gap: 6px; }
  .tile {
    position: relative; width: var(--tile); height: var(--tile); padding: 0; display: flex; align-items: center; justify-content: center;
    background: var(--panel); border: 1px solid var(--border); border-radius: 6px;
  }
  .tile:hover, .tile.selected { border-color: var(--accent); }
  .tile img { image-rendering: pixelated; object-fit: contain; }
  .qty {
    position: absolute; right: 3px; bottom: 1px; font-size: 11px; font-weight: 600;
    text-shadow: 0 0 3px #000, 0 0 3px #000;
  }
  .dot { position: absolute; left: 4px; top: 4px; width: 7px; height: 7px; border-radius: 50%; background: var(--ok); }
  .dot.low { background: var(--bad); }
  .dot.queued { background: var(--warn); }
  .tag { position: absolute; right: 2px; top: 1px; font-size: 8px; color: var(--accent); font-weight: 700; }
</style>

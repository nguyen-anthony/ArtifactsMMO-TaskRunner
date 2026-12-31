<!--
  Grand Exchange: every open listing (or buy order), one row per item, expanding to each
  seller's/buyer's orders grouped by price. Buy / fill straight from the table (queued as tasks).
  My orders, pending items, history and auto rules live in a side drawer.
  Listings come from a server-side snapshot (5 min cache, manual refresh) to spare the rate limit.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import { live } from '../lib/live.svelte'
  import { ITEM_CATEGORIES, itemCategory, itemImage, shortQty, type ItemCategory } from '../lib/images'
  import GeTradeCard from '../components/GeTradeCard.svelte'
  import GeDrawer, { type GeDrawerTab } from '../components/GeDrawer.svelte'
  import GeSellDialog from '../components/GeSellDialog.svelte'
  import type { GeItem, GeLine, GeListings, GeOrder, GePending, GeSale, TaskSpec } from '../lib/types'

  // ── Shared: who acts, names, bank, gold ──
  let characters = $state<string[]>([])
  let carriedGold = $state(0)
  let target = $state('')
  let priority = $state(60)
  let message = $state('')
  let error = $state('')
  let names = $state<Record<string, string>>({})
  let types = $state<Record<string, string>>({})
  let bank = $state<Record<string, number>>({})
  let bankGold = $state(0)

  api.characters().then((c) => {
    characters = c.map((x) => x.name); target ||= characters[0] ?? ''
    carriedGold = c.reduce((s, x) => s + (x.gold ?? 0), 0)
  }).catch(() => {})
  catalog().then((c) => {
    names = Object.fromEntries(c.items.map((i) => [i.code, i.name]))
    types = Object.fromEntries(c.items.map((i) => [i.code, i.type]))
  }).catch(() => {})
  $effect(() => {
    live.bankTick
    api.bank().then((b) => (bank = Object.fromEntries(b.map((i) => [i.code, i.quantity])))).catch(() => {})
    api.bankGold().then((g) => (bankGold = g.gold)).catch(() => {})
  })
  const nameOf = (code: string) => names[code] ?? code

  async function queue(spec: TaskSpec, label: string) {
    error = ''
    try {
      const t = await api.createTask({ spec, assignedCharacter: target || undefined, priority: Number(priority) || 60 })
      message = `Queued ${label} (#${t.id}) for ${target}`
    } catch (e: any) { error = e.message }
  }

  // ── Listings ──
  let side = $state<'sell' | 'buy'>('sell')
  let listings = $state<Record<'sell' | 'buy', GeListings | null>>({ sell: null, buy: null })
  let loading = $state(false)
  async function load(refresh = false) {
    loading = true; error = ''
    const which = side
    try { listings[which] = await api.geListings(which, refresh) } catch (e: any) { error = e.message } finally { loading = false }
  }
  $effect(() => { if (!listings[side]) load() })
  const current = $derived(listings[side])

  // Re-render "updated x ago".
  let now = $state(Date.now())
  $effect(() => { const t = setInterval(() => (now = Date.now()), 15_000); return () => clearInterval(t) })
  const ago = (ms: number) => { const m = Math.floor((now - ms) / 60_000); return m < 1 ? 'just now' : `${m} min ago` }

  // ── Filters ──
  let query = $state('')
  let category = $state<ItemCategory | 'All'>('All')
  let onlyInBank = $state(false)
  let sort = $state<'name' | 'quantity' | 'accounts' | 'price'>('name')
  const catOf = (code: string) => itemCategory(types[code])
  const counts = $derived((current?.items ?? []).reduce<Record<string, number>>((m, i) => { const c = catOf(i.code); m[c] = (m[c] ?? 0) + 1; return m }, {}))
  const shown = $derived.by(() => {
    const q = query.trim().toLowerCase()
    const list = (current?.items ?? []).filter((i) =>
      (category === 'All' || catOf(i.code) === category) &&
      (!onlyInBank || side !== 'buy' || (bank[i.code] ?? 0) > 0) &&
      (!q || i.code.includes(q.replace(/\s+/g, '_')) || nameOf(i.code).toLowerCase().includes(q)))
    const byName = (a: GeItem, b: GeItem) => nameOf(a.code).localeCompare(nameOf(b.code))
    switch (sort) {
      case 'quantity': return list.sort((a, b) => b.quantity - a.quantity)
      case 'accounts': return list.sort((a, b) => b.accounts - a.accounts || byName(a, b))
      case 'price': return list.sort((a, b) => (side === 'sell' ? a.bestPrice - b.bestPrice : b.bestPrice - a.bestPrice) || byName(a, b))
      default: return list.sort(byName)
    }
  })

  // ── Expanded item: lines + recent sales + create buy order / sell from bank ──
  let open = $state<string | null>(null)
  let sales = $state<Record<string, GeSale[]>>({})
  function toggle(code: string) {
    open = open === code ? null : code
    if (open && !sales[code]) api.geSales(code).then((s) => (sales[code] = s)).catch(() => (sales[code] = []))
  }
  function avgSale(code: string): number | null {
    const s = sales[code]
    if (!s?.length) return null
    const q = s.reduce((n, x) => n + x.quantity, 0)
    return q ? s.reduce((n, x) => n + x.price * x.quantity, 0) / q : null
  }
  let orderQty = $state(100)
  let orderPrice = $state(1)
  function createBuyOrder(code: string) {
    if (orderQty < 1 || orderPrice < 1) return
    queue({ kind: 'ge_buy_order', itemCode: code, itemName: nameOf(code), quantity: Math.floor(orderQty), price: Math.floor(orderPrice) },
      `buy order ${orderQty}× ${nameOf(code)} @${orderPrice} (${(orderQty * orderPrice).toLocaleString()} gold locked)`)
  }
  let selling = $state<string | null>(null)

  // ── Trade card ──
  let trade = $state<{ item: GeItem; line: GeLine | null } | null>(null)

  // ── Drawer: my orders, pending, history, rules ──
  let myOrders = $state<GeOrder[]>([])
  let pending = $state<GePending[]>([])
  const loadMine = () => {
    api.geMyOrders().then((o) => (myOrders = o)).catch(() => {})
    api.gePending().then((p) => (pending = p)).catch(() => {})
  }
  $effect(() => { live.taskTick; loadMine() })
  let drawer = $state<GeDrawerTab | null>(null)
  let drawerTab = $state<GeDrawerTab>('orders')
  function openDrawer(t: GeDrawerTab) { drawerTab = t; drawer = t }
</script>

<div class="bar panel">
  <div class="row top">
    <div class="tabs" role="tablist">
      <button role="tab" aria-selected={side === 'sell'} class:active={side === 'sell'} onclick={() => { side = 'sell'; open = null }}>Sell orders</button>
      <button role="tab" aria-selected={side === 'buy'} class:active={side === 'buy'} onclick={() => { side = 'buy'; open = null }}>Buy orders</button>
    </div>
    <input class="search" bind:value={query} placeholder="Search items…" aria-label="Search items" />
    <div class="row mine">
      <label class="inline">Acting as <select bind:value={target}>{#each characters as c (c)}<option>{c}</option>{/each}</select></label>
      <button onclick={() => openDrawer('orders')}>My orders <span class="muted">{myOrders.length}</span></button>
      <button onclick={() => openDrawer('pending')}>Pending {#if pending.length}<span class="count">{pending.length}</span>{/if}</button>
      <button onclick={() => openDrawer('rules')}>⚙ Auto rules</button>
    </div>
  </div>
  <div class="row filters">
    <div class="chips">
      <button class:active={category === 'All'} onclick={() => (category = 'All')}>All <span class="muted">{current?.items.length ?? 0}</span></button>
      {#each ITEM_CATEGORIES as c (c)}
        {#if counts[c]}<button class:active={category === c} onclick={() => (category = c)}>{c} <span class="muted">{counts[c]}</span></button>{/if}
      {/each}
      {#if side === 'buy'}<label class="inline"><input type="checkbox" bind:checked={onlyInBank} /> Only items I have</label>{/if}
    </div>
    <div class="row">
      <label class="inline">Sort
        <select bind:value={sort}>
          <option value="name">Name</option>
          <option value="price">{side === 'sell' ? 'Lowest price' : 'Highest price'}</option>
          <option value="quantity">Quantity</option>
          <option value="accounts">{side === 'sell' ? 'Sellers' : 'Buyers'}</option>
        </select>
      </label>
      <span class="muted small">
        {#if current}{current.totalOrders.toLocaleString()} orders · updated {ago(current.fetchedAtMillis)}{current.partial ? ' · partial' : ''}{/if}
      </span>
      <button onclick={() => load(true)} disabled={loading} title="Refresh (at most every 30 s)">{loading ? '…' : '↻'}</button>
    </div>
  </div>
  {#if message}<div>{message}</div>{/if}
  {#if error}<div class="error">{error}</div>{/if}
</div>

<div class="panel list">
  <div class="head-row muted small">
    <span></span><span>Item</span><span>{side === 'sell' ? 'Listed' : 'Wanted'}</span><span>{side === 'sell' ? 'Sellers' : 'Buyers'}</span>
    <span>{side === 'sell' ? 'From' : 'Up to'}</span><span>In bank</span><span></span>
  </div>
  {#each shown as i (i.code)}
    {@const have = bank[i.code] ?? 0}
    <div class="item" class:open={open === i.code}>
      <div class="item-row" role="button" tabindex="0" onclick={() => toggle(i.code)} onkeydown={(e) => e.key === 'Enter' && toggle(i.code)}>
        <img src={itemImage(i.code)} alt="" width="36" height="36" loading="lazy" />
        <span class="name">{nameOf(i.code)}{#if i.mineQuantity}<span class="tag">yours {shortQty(i.mineQuantity)}</span>{/if}</span>
        <span>{i.quantity.toLocaleString()}</span>
        <span>{i.accounts}</span>
        <span><strong>{i.bestPrice.toLocaleString()}g</strong></span>
        <span class="muted">{have ? have.toLocaleString() : '—'}</span>
        <span>
          {#if side === 'sell'}
            <button class="small-btn" disabled={!target} onclick={(e) => { e.stopPropagation(); trade = { item: i, line: null } }}>Buy…</button>
          {:else}
            <button class="small-btn" disabled={!target || !have} onclick={(e) => { e.stopPropagation(); trade = { item: i, line: null } }}>Fill…</button>
          {/if}
        </span>
      </div>

      {#if open === i.code}
        {@const avg = avgSale(i.code)}
        <div class="details">
          <table class="lines">
            <thead><tr><th>Price</th><th>Quantity</th><th>{side === 'sell' ? 'Seller' : 'Buyer'}</th><th></th></tr></thead>
            <tbody>
              {#each i.lines as l (l.account + l.price)}
                <tr class:mine={l.mine}>
                  <td><strong>{l.price.toLocaleString()}g</strong></td>
                  <td>{l.quantity.toLocaleString()}{#if l.listings > 1} <span class="muted small">({l.listings} orders)</span>{/if}</td>
                  <td>{l.account}{#if l.mine} <span class="tag">you</span>{/if}</td>
                  <td>
                    {#if !l.mine}
                      {#if side === 'sell'}<button class="small-btn" disabled={!target} onclick={() => (trade = { item: i, line: l })}>Buy…</button>
                      {:else}<button class="small-btn" disabled={!target || !have} onclick={() => (trade = { item: i, line: l })}>Fill…</button>{/if}
                    {/if}
                  </td>
                </tr>
              {/each}
            </tbody>
          </table>

          <div class="market">
            <div>
              <strong class="small">Recent sales</strong>
              {#if !sales[i.code]}<p class="muted small">Loading…</p>
              {:else if !sales[i.code].length}<p class="muted small">No recent sales.</p>
              {:else}
                <p class="small">Average <strong>{Math.round(avg ?? 0)}g</strong>
                  {#if avg && side === 'sell' && i.bestPrice < avg}<span class="deal">cheapest is {Math.round((1 - i.bestPrice / avg) * 100)}% below</span>{/if}
                  {#if avg && side === 'buy' && i.bestPrice > avg}<span class="deal">best order pays {Math.round((i.bestPrice / avg - 1) * 100)}% above</span>{/if}
                </p>
                <p class="muted small">{sales[i.code].slice(0, 10).map((s) => `${s.quantity}×${s.price}g`).join(' · ')}</p>
              {/if}
            </div>
            <div class="row actions">
              <label>Buy order qty <input type="number" min="1" bind:value={orderQty} style="width:80px" /></label>
              <label>Price <input type="number" min="1" bind:value={orderPrice} style="width:70px" /></label>
              <button disabled={!target} onclick={() => createBuyOrder(i.code)} title="Locks {(orderQty * orderPrice).toLocaleString()} gold until filled or cancelled">Create buy order</button>
              {#if have}<button onclick={() => (selling = i.code)}>Sell from bank…</button>{/if}
            </div>
          </div>
        </div>
      {/if}
    </div>
  {:else}
    <p class="muted">{loading || !current ? 'Loading listings…' : 'No matching items.'}</p>
  {/each}
</div>

{#if trade}
  <GeTradeCard mode={side === 'sell' ? 'buy' : 'fill'} item={trade.item} line={trade.line} name={nameOf(trade.item.code)}
    bank={bank[trade.item.code] ?? 0} gold={bankGold + carriedGold} {target} bind:priority
    onqueue={(s, l) => { queue(s, l); trade = null }} onclose={() => (trade = null)} />
{/if}

{#if drawer}
  <GeDrawer bind:tab={drawerTab} {myOrders} {pending} {nameOf} {target} onqueue={queue} onrefresh={loadMine}
    onclose={() => (drawer = null)} />
{/if}

{#if selling}
  <GeSellDialog code={selling} name={nameOf(selling)} have={bank[selling] ?? 0} {characters} bind:target bind:priority
    onclose={() => (selling = null)} onqueued={(m) => (message = m)} />
{/if}

<style>
  .bar { position: sticky; top: 0; z-index: 5; margin-bottom: 12px; display: flex; flex-direction: column; gap: 8px; }
  .top { align-items: center; justify-content: space-between; }
  .tabs { display: flex; gap: 4px; }
  .tabs button.active { border-color: var(--accent); color: var(--accent); }
  .search { flex: 1; min-width: 200px; font-size: 15px; padding: 7px 10px; }
  .mine { align-items: center; }
  .inline { flex-direction: row; align-items: center; gap: 6px; }
  .filters { justify-content: space-between; align-items: center; }
  .chips { display: flex; gap: 4px; flex-wrap: wrap; align-items: center; }
  .chips button { border-radius: 14px; padding: 3px 10px; font-size: 13px; }
  .chips button.active { border-color: var(--accent); color: var(--accent); }
  .count { background: var(--accent); color: #0b1320; border-radius: 8px; padding: 0 6px; font-size: 11px; }
  .list { padding: 0; }
  .head-row, .item-row {
    display: grid; grid-template-columns: 44px minmax(0, 1fr) 100px 80px 90px 80px 80px; gap: 10px; align-items: center; padding: 6px 12px;
  }
  .head-row { border-bottom: 1px solid var(--border); }
  .item { border-bottom: 1px solid var(--border); }
  .item.open { background: rgba(255, 255, 255, .02); }
  .item-row { cursor: pointer; }
  .item-row:hover { background: rgba(255, 255, 255, .03); }
  .item-row img { image-rendering: pixelated; }
  .name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .tag { margin-left: 6px; font-size: 10px; border: 1px solid var(--accent); color: var(--accent); border-radius: 8px; padding: 0 5px; }
  .details { padding: 4px 12px 12px 66px; display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 16px; }
  @media (max-width: 1000px) { .details { grid-template-columns: 1fr; padding-left: 12px; } }
  .lines td, .lines th { padding: 3px 8px; }
  .lines tr.mine td { color: var(--muted); }
  .market { display: flex; flex-direction: column; gap: 8px; }
  .market p { margin: 2px 0; }
  .deal { margin-left: 8px; color: var(--ok); font-weight: 600; }
  .actions { align-items: end; }
  .small { font-size: 12px; }
  .small-btn { padding: 2px 10px; font-size: 12px; }
  @media (max-width: 800px) {
    .head-row, .item-row { grid-template-columns: 36px minmax(0, 1fr) 70px 70px 70px; }
    .head-row > :nth-child(4), .item-row > :nth-child(4), .head-row > :nth-child(6), .item-row > :nth-child(6) { display: none; }
  }
</style>

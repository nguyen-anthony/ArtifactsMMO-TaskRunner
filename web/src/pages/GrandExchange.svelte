<!--
  Grand Exchange: browse listings, buy (task), create buy orders, sell from the bank, manage my
  orders and pending items, and edit the auto-buy rules.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import { live } from '../lib/live.svelte'
  import GeRules from '../components/GeRules.svelte'
  import GeSellDialog from '../components/GeSellDialog.svelte'
  import type { GeHistory, GeMarket, GeOrder, GePending, TaskSpec } from '../lib/types'

  let characters = $state<string[]>([])
  let target = $state('')
  let priority = $state(60)
  let message = $state('')
  let error = $state('')
  let names = $state<Record<string, string>>({})
  let bank = $state<Record<string, number>>({})

  api.characters().then((c) => { characters = c.map((x) => x.name); target ||= characters[0] ?? '' }).catch(() => {})
  catalog().then((c) => (names = Object.fromEntries(c.items.map((i) => [i.code, i.name])))).catch(() => {})
  $effect(() => { live.bankTick; api.bank().then((b) => (bank = Object.fromEntries(b.map((i) => [i.code, i.quantity])))).catch(() => {}) })
  const nameOf = (code: string) => names[code] ?? code

  async function queue(spec: TaskSpec, label: string) {
    error = ''
    try {
      const t = await api.createTask({ spec, assignedCharacter: target || undefined, priority: Number(priority) || 60 })
      message = `Queued ${label} (#${t.id})`
    } catch (e: any) { error = e.message }
  }

  // ── Market for one item ──
  let search = $state('')
  let market = $state<GeMarket | null>(null)
  let marketLoading = $state(false)
  let buyQty = $state(1)
  let buyMax = $state(1)
  let orderQty = $state(100)
  let orderPrice = $state(1)
  let keepBankGold = $state(0)

  async function openMarket(code = search.trim()) {
    if (!code) return
    search = code; marketLoading = true; error = ''
    try {
      market = await api.geMarket(code)
      const asks = market.sells.filter((o) => !o.mine)
      buyMax = asks.length ? Math.min(...asks.map((o) => o.price)) : 1
      buyQty = Math.min(100, asks.reduce((s, o) => s + o.quantity, 0)) || 1
      orderPrice = 1
    } catch (e: any) { error = e.message } finally { marketLoading = false }
  }

  const affordable = $derived(market
    ? market.sells.filter((o) => !o.mine && o.price <= buyMax).reduce((s, o) => s + o.quantity, 0) : 0)

  function buyCheapest() {
    if (!market || buyQty < 1 || buyMax < 1) return
    queue({ kind: 'ge_buy', itemCode: market.code, itemName: nameOf(market.code), quantity: Math.floor(buyQty), maxPrice: Math.floor(buyMax),
      keepBankGold: Math.max(0, Math.floor(keepBankGold)) }, `GE buy ${buyQty}× ${nameOf(market.code)} ≤${buyMax}`)
  }
  function buyListing(o: GeOrder) {
    const q = Math.min(Number(prompt(`Buy how many ${nameOf(o.code)} at ${o.price} (listing has ${o.quantity})?`, String(o.quantity))), o.quantity)
    if (!q || q < 1) return
    queue({ kind: 'ge_buy', itemCode: o.code, itemName: nameOf(o.code), quantity: Math.floor(q), maxPrice: o.price, orderId: o.id,
      keepBankGold: Math.max(0, Math.floor(keepBankGold)) }, `GE buy ${q}× ${nameOf(o.code)} @${o.price}`)
  }
  function createBuyOrder() {
    if (!market || orderQty < 1 || orderPrice < 1) return
    queue({ kind: 'ge_buy_order', itemCode: market.code, itemName: nameOf(market.code), quantity: Math.floor(orderQty), price: Math.floor(orderPrice) },
      `buy order ${orderQty}× ${nameOf(market.code)} @${orderPrice} (${orderQty * orderPrice} gold locked)`)
  }

  // ── Browse all listings ──
  let browseType = $state<'sell' | 'buy'>('sell')
  let browse = $state<GeOrder[]>([])
  let browsePage = $state(1)
  let browsePages = $state(1)
  async function loadBrowse(page = 1) {
    try {
      const r = await api.geOrders(browseType, '', page)
      browse = r.orders; browsePage = r.page; browsePages = r.pages
    } catch (e: any) { error = e.message }
  }

  // ── Mine: orders, pending, history ──
  let myOrders = $state<GeOrder[]>([])
  let pending = $state<GePending[]>([])
  let history = $state<GeHistory[]>([])
  const loadMine = () => {
    api.geMyOrders().then((o) => (myOrders = o)).catch((e) => (error = e.message))
    api.gePending().then((p) => (pending = p)).catch(() => {})
  }
  loadMine()
  const loadHistory = () => api.geHistory().then((h) => (history = h)).catch((e) => (error = e.message))

  const cancel = (o: GeOrder) => {
    if (!confirm(`Cancel your ${o.type} order for ${o.quantity}× ${nameOf(o.code)} @${o.price}?`)) return
    queue({ kind: 'ge_cancel', orderId: o.id, itemCode: o.code, itemName: nameOf(o.code) }, `cancel ${o.type} order ${nameOf(o.code)}`)
  }
  const claim = (ids: string[]) => queue({ kind: 'ge_claim', pendingIds: ids }, ids.length ? `claim ${ids.length} pending item(s)` : 'claim all pending items')

  let selling = $state<string | null>(null)
</script>

<div class="row" style="margin-bottom:12px">
  <label>Character <select bind:value={target}>{#each characters as c}<option>{c}</option>{/each}</select></label>
  <label>Priority <input type="number" style="width:60px" bind:value={priority} /></label>
  <label title="Buy tasks never take bank gold below this">Keep bank gold <input type="number" min="0" style="width:90px" bind:value={keepBankGold} /></label>
  {#if message}<span>{message}</span>{/if}
  {#if error}<span class="error">{error}</span>{/if}
</div>

<div class="panel" style="margin-bottom:12px">
  <div class="row">
    <strong>Market</strong>
    <input list="ge-items" bind:value={search} placeholder="item code" onkeydown={(e) => e.key === 'Enter' && openMarket()} />
    <datalist id="ge-items">{#each Object.entries(names) as [c, n]}<option value={c}>{n}</option>{/each}</datalist>
    <button onclick={() => openMarket()} disabled={!search.trim() || marketLoading}>{marketLoading ? 'Loading…' : 'Show'}</button>
    {#if market}
      <span class="muted">Bank has {bank[market.code] ?? 0}</span>
      {#if (bank[market.code] ?? 0) > 0}<button onclick={() => (selling = market!.code)}>Sell from bank…</button>{/if}
    {/if}
  </div>
  {#if market}
    <div class="cols">
      <div>
        <h4>Listings (sell orders)</h4>
        <div class="row">
          <label>Qty <input type="number" min="1" style="width:70px" bind:value={buyQty} /></label>
          <label>Max price <input type="number" min="1" style="width:80px" bind:value={buyMax} /></label>
          <button onclick={buyCheapest} disabled={!target}>Buy cheapest</button>
        </div>
        <p class="muted">{affordable} available at ≤{buyMax} · est. {Math.min(buyQty, affordable) * buyMax} gold max. Gold comes from the bank.</p>
        {#if market.sells.length === 0}<p class="muted">Nobody is selling this item.</p>{:else}
          <table>
            <thead><tr><th>Price</th><th>Qty</th><th>Seller</th><th></th></tr></thead>
            <tbody>
              {#each market.sells as o (o.id)}
                <tr><td>{o.price}</td><td>{o.quantity}</td><td>{o.account ?? ''}{o.mine ? ' (you)' : ''}</td>
                  <td>{#if !o.mine}<button class="small" onclick={() => buyListing(o)} disabled={!target}>Buy</button>{/if}</td></tr>
              {/each}
            </tbody>
          </table>
        {/if}
      </div>
      <div>
        <h4>Buy orders</h4>
        <div class="row">
          <label>Qty <input type="number" min="1" style="width:80px" bind:value={orderQty} /></label>
          <label>Price <input type="number" min="1" style="width:80px" bind:value={orderPrice} /></label>
          <button onclick={createBuyOrder} disabled={!target}>Create buy order</button>
        </div>
        <p class="muted">Locks {orderQty * orderPrice} gold (taken from the bank). Filled items arrive as pending items.</p>
        {#if market.buys.length === 0}<p class="muted">No buy orders.</p>{:else}
          <table>
            <thead><tr><th>Price</th><th>Wanted</th><th>Buyer</th></tr></thead>
            <tbody>
              {#each market.buys as o (o.id)}<tr><td>{o.price}</td><td>{o.quantity}</td><td>{o.account ?? ''}{o.mine ? ' (you)' : ''}</td></tr>{/each}
            </tbody>
          </table>
        {/if}
        {#if market.recentSales.length}
          <h4>Recent sales</h4>
          <p class="muted">{market.recentSales.slice(0, 10).map((s) => `${s.quantity}×${s.price}`).join(' · ')}</p>
        {/if}
      </div>
    </div>
  {/if}
</div>

<div class="panel" style="margin-bottom:12px">
  <div class="row" style="justify-content:space-between">
    <strong>My orders ({myOrders.length}/100)</strong>
    <button onclick={loadMine}>↻</button>
  </div>
  {#if myOrders.length === 0}<p class="muted">No open orders.</p>{:else}
    <table>
      <thead><tr><th>Type</th><th>Item</th><th>Qty</th><th>Price</th><th>Created</th><th></th></tr></thead>
      <tbody>
        {#each myOrders as o (o.id)}
          <tr><td>{o.type}</td><td><a href="#/ge" onclick={(e) => { e.preventDefault(); openMarket(o.code) }}>{nameOf(o.code)}</a></td>
            <td>{o.quantity}</td><td>{o.price}</td><td>{new Date(o.createdAt).toLocaleString()}</td>
            <td><button class="small" onclick={() => cancel(o)} disabled={!target}>Cancel</button></td></tr>
        {/each}
      </tbody>
    </table>
  {/if}
</div>

<div class="panel" style="margin-bottom:12px">
  <div class="row" style="justify-content:space-between">
    <strong>Pending items ({pending.length})</strong>
    <div class="row">
      <button onclick={() => claim([])} disabled={!target || pending.length === 0}>Claim all</button>
      <button onclick={loadMine}>↻</button>
    </div>
  </div>
  <p class="muted">Filled buy orders and other rewards wait here until claimed; claimed items are banked. Auto-claim is in the rules below.</p>
  {#if pending.length}
    <table>
      <thead><tr><th>Source</th><th>Contents</th><th>Description</th><th></th></tr></thead>
      <tbody>
        {#each pending as p (p.id)}
          <tr><td>{p.source}</td>
            <td>{[...p.items.map((i) => `${i.quantity}× ${nameOf(i.code)}`), ...(p.gold ? [`${p.gold} gold`] : [])].join(', ')}</td>
            <td class="muted">{p.description}</td>
            <td><button class="small" onclick={() => claim([p.id])} disabled={!target}>Claim</button></td></tr>
        {/each}
      </tbody>
    </table>
  {/if}
</div>

<GeRules mode="buy" />

<div class="panel" style="margin-bottom:12px">
  <div class="row">
    <strong>Browse all</strong>
    <select bind:value={browseType}><option value="sell">Listings</option><option value="buy">Buy orders</option></select>
    <button onclick={() => loadBrowse(1)}>Load</button>
    {#if browse.length}
      <button class="small" disabled={browsePage <= 1} onclick={() => loadBrowse(browsePage - 1)}>‹</button>
      <span class="muted">page {browsePage}/{browsePages}</span>
      <button class="small" disabled={browsePage >= browsePages} onclick={() => loadBrowse(browsePage + 1)}>›</button>
    {/if}
  </div>
  {#if browse.length}
    <table>
      <thead><tr><th>Item</th><th>Qty</th><th>Price</th><th>Account</th></tr></thead>
      <tbody>
        {#each browse as o (o.id)}
          <tr><td><a href="#/ge" onclick={(e) => { e.preventDefault(); openMarket(o.code); window.scrollTo({ top: 0, behavior: 'smooth' }) }}>{nameOf(o.code)}</a></td>
            <td>{o.quantity}</td><td>{o.price}</td><td>{o.account ?? ''}{o.mine ? ' (you)' : ''}</td></tr>
        {/each}
      </tbody>
    </table>
  {/if}
</div>

<div class="panel">
  <div class="row"><strong>My trade history</strong><button onclick={loadHistory}>Load</button></div>
  {#if history.length}
    <table>
      <thead><tr><th>When</th><th>Item</th><th>Qty</th><th>Price</th><th>Seller</th><th>Buyer</th></tr></thead>
      <tbody>
        {#each history as h}
          <tr><td>{new Date(h.soldAt).toLocaleString()}</td><td>{nameOf(h.code)}</td><td>{h.quantity}</td><td>{h.price}</td><td>{h.seller}</td><td>{h.buyer}</td></tr>
        {/each}
      </tbody>
    </table>
  {/if}
</div>

{#if selling}
  <GeSellDialog code={selling} name={nameOf(selling)} have={bank[selling] ?? 0} {characters} bind:target bind:priority
    onclose={() => (selling = null)} onqueued={(m) => (message = m)} />
{/if}

<style>
  .cols { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
  @media (max-width: 900px) { .cols { grid-template-columns: 1fr; } }
</style>

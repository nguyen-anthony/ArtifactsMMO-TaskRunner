<!--
  Grand Exchange side drawer: my orders (grouped by item and price), pending items, my trade
  history, and the auto-buy / auto-sell rules. The listings stay visible behind it.
-->
<script lang="ts" module>
  export type GeDrawerTab = 'orders' | 'pending' | 'history' | 'rules'
</script>

<script lang="ts">
  import { api } from '../lib/api'
  import { itemImage } from '../lib/images'
  import GeRules from './GeRules.svelte'
  import type { GeHistory, GeOrder, GePending, TaskSpec } from '../lib/types'

  let { tab = $bindable('orders'), myOrders, pending, nameOf, target, onqueue, onrefresh, onclose }: {
    tab?: GeDrawerTab; myOrders: GeOrder[]; pending: GePending[]; nameOf: (code: string) => string; target: string
    onqueue: (spec: TaskSpec, label: string) => void; onrefresh: () => void; onclose: () => void
  } = $props()

  const TABS: { id: GeDrawerTab; label: string }[] = [
    { id: 'orders', label: 'My orders' }, { id: 'pending', label: 'Pending' }, { id: 'history', label: 'History' }, { id: 'rules', label: 'Auto rules' },
  ]

  /** My orders: item -> lines of (type, price) with every order id. */
  const grouped = $derived.by(() => {
    const items = new Map<string, Map<string, { type: string; price: number; quantity: number; orders: GeOrder[] }>>()
    for (const o of myOrders) {
      const lines = items.get(o.code) ?? new Map()
      const key = `${o.type}:${o.price}`
      const l = lines.get(key) ?? { type: o.type, price: o.price, quantity: 0, orders: [] }
      l.quantity += o.quantity; l.orders.push(o)
      lines.set(key, l); items.set(o.code, lines)
    }
    return [...items.entries()].map(([code, lines]) => ({
      code, lines: [...lines.values()].sort((a, b) => a.type.localeCompare(b.type) || a.price - b.price),
    })).sort((a, b) => nameOf(a.code).localeCompare(nameOf(b.code)))
  })

  function cancelOrders(orders: GeOrder[]) {
    const o = orders[0]
    const what = `${orders.length > 1 ? `${orders.length} ${o.type} orders` : `your ${o.type} order`} for ${nameOf(o.code)} @${o.price}`
    if (!confirm(`Cancel ${what}?`)) return
    for (const x of orders) onqueue({ kind: 'ge_cancel', orderId: x.id, itemCode: x.code, itemName: nameOf(x.code) }, `cancel ${x.type} order ${nameOf(x.code)}`)
  }
  const claim = (ids: string[]) => onqueue({ kind: 'ge_claim', pendingIds: ids }, ids.length ? `claim ${ids.length} pending item(s)` : 'claim all pending items')

  let history = $state<GeHistory[] | null>(null)
  $effect(() => { if (tab === 'history' && history === null) api.geHistory().then((h) => (history = h)).catch(() => (history = [])) })

  function onkeydown(e: KeyboardEvent) { if (e.key === 'Escape') onclose() }
</script>

<svelte:window {onkeydown} />

<aside class="drawer panel" aria-label="Grand Exchange: mine">
  <div class="head">
    <strong>My Grand Exchange</strong>
    <div class="row">
      <button onclick={onrefresh} title="Refresh">↻</button>
      <button onclick={onclose} title="Close (Esc)">✕</button>
    </div>
  </div>
  <div class="tabs" role="tablist">
    {#each TABS as t (t.id)}
      <button role="tab" aria-selected={tab === t.id} class:active={tab === t.id} onclick={() => (tab = t.id)}>
        {t.label}{#if t.id === 'orders'} <span class="muted">{myOrders.length}/100</span>{/if}{#if t.id === 'pending' && pending.length} <span class="count">{pending.length}</span>{/if}
      </button>
    {/each}
  </div>

  {#if tab === 'orders'}
    {#each grouped as g (g.code)}
      <div class="item">
        <div class="item-head"><img src={itemImage(g.code)} alt="" width="28" height="28" /> <strong>{nameOf(g.code)}</strong></div>
        {#each g.lines as l (l.type + l.price)}
          <div class="line">
            <span class="badge">{l.type}</span>
            <span>{l.quantity.toLocaleString()} @ {l.price}g</span>
            <span class="muted small">{l.orders.length > 1 ? `${l.orders.length} orders` : new Date(l.orders[0].createdAt).toLocaleDateString()}</span>
            <button class="small-btn" disabled={!target} onclick={() => cancelOrders(l.orders)}>Cancel</button>
          </div>
        {/each}
      </div>
    {:else}<p class="muted">No open orders.</p>{/each}
  {:else if tab === 'pending'}
    <div class="row"><button disabled={!target || !pending.length} onclick={() => claim([])}>Claim all</button></div>
    <p class="muted small">Filled buy orders and other rewards wait here; claimed items are banked.</p>
    {#each pending as p (p.id)}
      <div class="line">
        <span>{[...p.items.map((i) => `${i.quantity}× ${nameOf(i.code)}`), ...(p.gold ? [`${p.gold} gold`] : [])].join(', ')}</span>
        <span class="muted small">{p.source}</span>
        <button class="small-btn" disabled={!target} onclick={() => claim([p.id])}>Claim</button>
      </div>
    {:else}<p class="muted">Nothing pending.</p>{/each}
  {:else if tab === 'history'}
    {#if history === null}<p class="muted">Loading…</p>
    {:else}
      <table>
        <thead><tr><th>When</th><th>Item</th><th>Qty</th><th>Price</th><th>Seller → buyer</th></tr></thead>
        <tbody>
          {#each history as h, i (i)}
            <tr><td class="muted">{new Date(h.soldAt).toLocaleString()}</td><td>{nameOf(h.code)}</td><td>{h.quantity}</td><td>{h.price}</td><td class="muted">{h.seller} → {h.buyer}</td></tr>
          {:else}<tr><td colspan="5" class="muted">No trades yet.</td></tr>{/each}
        </tbody>
      </table>
    {/if}
  {:else}
    <GeRules mode="buy" />
    <GeRules mode="sell" />
  {/if}
</aside>

<style>
  .drawer {
    position: fixed; top: 0; right: 0; bottom: 0; width: min(560px, 100vw); overflow-y: auto; z-index: 11;
    border-radius: 0; display: flex; flex-direction: column; gap: 8px; box-shadow: -8px 0 24px rgba(0, 0, 0, .35);
  }
  .head { display: flex; justify-content: space-between; align-items: center; }
  .head strong { font-size: 16px; }
  .tabs { display: flex; gap: 4px; border-bottom: 1px solid var(--border); }
  .tabs button { border: none; border-bottom: 2px solid transparent; border-radius: 0; background: none; }
  .tabs button.active { border-bottom-color: var(--accent); color: var(--accent); }
  .count { background: var(--accent); color: #0b1320; border-radius: 8px; padding: 0 6px; font-size: 11px; }
  .item { border-bottom: 1px solid var(--border); padding: 6px 0; }
  .item-head { display: flex; gap: 8px; align-items: center; }
  .item-head img { image-rendering: pixelated; }
  .line { display: grid; grid-template-columns: auto 1fr auto auto; gap: 8px; align-items: center; padding: 3px 0 3px 36px; }
  .small { font-size: 12px; }
  .small-btn { padding: 1px 8px; font-size: 12px; }
</style>

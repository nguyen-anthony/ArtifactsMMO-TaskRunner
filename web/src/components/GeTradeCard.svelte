<!--
  Buy from sell orders, or fill buy orders, for one GE item (optionally starting from one
  seller/price line). Shows what the task would take and cost before queueing it.
-->
<script lang="ts">
  import { untrack } from 'svelte'
  import { itemImage } from '../lib/images'
  import type { GeItem, GeLine, TaskSpec } from '../lib/types'

  let { mode, item, line = null, name, bank, gold, target, priority = $bindable(60), onqueue, onclose }: {
    mode: 'buy' | 'fill'
    item: GeItem
    line?: GeLine | null
    name: string
    /** Bank quantity of the item. */
    bank: number
    /** Bank + carried gold. */
    gold: number
    target: string
    priority?: number
    onqueue: (spec: TaskSpec, label: string) => void
    onclose: () => void
  } = $props()

  const buy = $derived(mode === 'buy')
  const others = $derived(item.lines.filter((l) => !l.mine))
  // Price: a max for buying, a min for filling. Starts at the chosen line, else the best offer.
  let price = $state(untrack(() => line?.price ?? item.bestPrice))
  let keepBankGold = $state(0)

  /** Orders the task could use at this price, best first. */
  const usable = $derived(buy ? others.filter((l) => l.price <= price) : others.filter((l) => l.price >= price))
  const available = $derived(usable.reduce((n, l) => n + l.quantity, 0))
  const cap = $derived(buy ? available : Math.min(available, bank))
  let qty = $state(untrack(() => Math.min(line?.quantity ?? 100, 100)))
  $effect(() => { if (qty > cap && cap > 0) qty = cap })

  /** Gold spent (buy) or received (fill) taking the best lines first. */
  const total = $derived.by(() => {
    let left = qty, sum = 0
    for (const l of usable) { const q = Math.min(left, l.quantity); sum += q * l.price; left -= q; if (left <= 0) break }
    return sum
  })
  const affordable = $derived(!buy || total <= gold - keepBankGold)
  const valid = $derived(qty >= 1 && qty <= cap && price >= 1 && affordable && !!target)

  function queue() {
    const q = Math.floor(qty), p = Math.floor(price)
    if (buy) onqueue({ kind: 'ge_buy', itemCode: item.code, itemName: name, quantity: q, maxPrice: p, keepBankGold: Math.max(0, Math.floor(keepBankGold)) },
      `buy ${q}× ${name} ≤${p}g`)
    else onqueue({ kind: 'ge_sell', itemCode: item.code, itemName: name, quantity: q, price: p, undercut: false, fillBuyOrders: true, listRemainder: false },
      `fill ${q}× ${name} ≥${p}g`)
  }
  function onkeydown(e: KeyboardEvent) { if (e.key === 'Escape') onclose() }
</script>

<svelte:window {onkeydown} />

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={onclose}></div>
<div class="card panel" role="dialog" aria-label="{buy ? 'Buy' : 'Fill'} {name}">
  <div class="top">
    <img src={itemImage(item.code)} alt="" width="48" height="48" />
    <div class="grow">
      <strong>{buy ? 'Buy' : 'Fill buy orders:'} {name}</strong>
      <span class="muted small">{buy ? `${available.toLocaleString()} listed at ≤ ${price}g` : `${available.toLocaleString()} wanted at ≥ ${price}g · you have ${bank.toLocaleString()} in the bank`}</span>
    </div>
    <button onclick={onclose} title="Close (Esc)">✕</button>
  </div>

  <div class="row">
    <label>{buy ? 'Max price' : 'Min price'} <input type="number" min="1" bind:value={price} style="width:90px" /></label>
    <label>Quantity <input type="number" min="1" max={cap} bind:value={qty} style="width:100px" /></label>
  </div>
  <div class="quick">
    {#each [1, 10, 100].filter((n) => n < cap) as n (n)}<button class:active={qty === n} onclick={() => (qty = n)}>{n}</button>{/each}
    {#if cap > 0}<button class:active={qty === cap} onclick={() => (qty = cap)}>All ({cap.toLocaleString()})</button>{/if}
  </div>

  <div class="summary">
    {#if cap === 0}
      <span class="warn">{buy ? 'Nothing listed at that price.' : bank === 0 ? 'None in the bank to sell.' : 'No buy orders at that price.'}</span>
    {:else}
      <span>{buy ? 'Costs about' : 'Earns about'} <strong>{total.toLocaleString()}g</strong> ({qty > 0 ? Math.round(total / qty) : 0}g each)</span>
      {#if buy && !affordable}<span class="warn">Not enough gold ({gold.toLocaleString()}g{keepBankGold ? `, keeping ${keepBankGold.toLocaleString()}` : ''}).</span>{/if}
    {/if}
  </div>

  <details>
    <summary class="muted small">Advanced</summary>
    <div class="row">
      <label>Priority <input type="number" min="0" max="100" bind:value={priority} style="width:70px" /></label>
      {#if buy}<label title="Never take bank gold below this">Keep bank gold <input type="number" min="0" bind:value={keepBankGold} style="width:100px" /></label>{/if}
    </div>
  </details>

  <button class="primary" disabled={!valid} onclick={queue}>{buy ? 'Queue buy' : 'Queue fill'} for {target || '…'}</button>
  <p class="muted small">{buy ? 'Buys cheapest first, never above the max price; purchases go to the bank.'
    : 'Sells into the best-paying orders first, never below the min price; nothing is listed.'}</p>
</div>

<style>
  .backdrop { position: fixed; inset: 0; background: rgba(0, 0, 0, .4); z-index: 20; }
  .card {
    position: fixed; top: 50%; left: 50%; transform: translate(-50%, -50%); z-index: 21;
    width: min(400px, calc(100vw - 24px)); display: flex; flex-direction: column; gap: 10px;
  }
  .top { display: flex; gap: 12px; align-items: flex-start; }
  .top img { image-rendering: pixelated; }
  .grow { flex: 1; display: flex; flex-direction: column; gap: 2px; }
  .quick { display: flex; gap: 6px; flex-wrap: wrap; }
  .quick button.active { border-color: var(--accent); color: var(--accent); }
  .summary { display: flex; flex-direction: column; gap: 2px; }
  .small { font-size: 12px; }
  .warn { color: var(--warn); }
  summary { cursor: pointer; }
</style>

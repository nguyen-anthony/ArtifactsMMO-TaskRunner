<!--
  Bank item card: big image, name, quantity and Withdraw (the main action) with quick amounts,
  then the item's other actions. Every action queues a task for the selected character.
-->
<script lang="ts">
  import { itemImage } from '../lib/images'

  let { code, name, quantity, target, canRecycle = false, canUse = false, threshold = null, onwithdraw, onrecycle, onuse, onsell, onthreshold, onclose }: {
    code: string; name: string; quantity: number; target: string
    canRecycle?: boolean; canUse?: boolean
    threshold?: { minQuantity: number; enabled: boolean } | null
    onwithdraw: (q: number) => void; onrecycle: (q: number) => void; onuse: (q: number) => void
    onsell: () => void; onthreshold: () => void; onclose: () => void
  } = $props()

  let qty = $state(1)
  const amounts = $derived([1, 10, 100].filter((n) => n < quantity))
  const valid = $derived(Number.isFinite(qty) && qty >= 1 && qty <= quantity)
  function onkeydown(e: KeyboardEvent) { if (e.key === 'Escape') onclose() }
</script>

<svelte:window {onkeydown} />

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={onclose}></div>
<div class="card panel" role="dialog" aria-label={name}>
  <div class="top">
    <img src={itemImage(code)} alt="" width="64" height="64" />
    <div class="grow">
      <strong>{name}</strong>
      <span class="muted small">{code}</span>
      <span>{quantity.toLocaleString()} in bank</span>
      {#if threshold}
        <span class="muted small">Restock below {threshold.minQuantity.toLocaleString()}{threshold.enabled ? '' : ' (off)'}</span>
      {/if}
    </div>
    <button onclick={onclose} title="Close (Esc)">✕</button>
  </div>

  <div class="qty">
    {#each amounts as n (n)}<button class:active={qty === n} onclick={() => (qty = n)}>{n}</button>{/each}
    <button class:active={qty === quantity} onclick={() => (qty = quantity)}>All</button>
    <input type="number" min="1" max={quantity} bind:value={qty} aria-label="Quantity" />
  </div>
  <button class="primary" disabled={!valid || !target} onclick={() => onwithdraw(qty)}>Withdraw {valid ? qty : ''} to {target || '…'}</button>

  <div class="more">
    {#if canUse}<button disabled={!valid || !target} onclick={() => onuse(qty)}>Use {valid ? qty : ''}</button>{/if}
    {#if canRecycle}<button disabled={!valid || !target} onclick={() => onrecycle(qty)}>Recycle {valid ? qty : ''}</button>{/if}
    <button onclick={onsell}>Sell on GE…</button>
    <button onclick={onthreshold}>{threshold ? 'Edit restock' : 'Set restock'}…</button>
  </div>
</div>

<style>
  .backdrop { position: fixed; inset: 0; background: rgba(0, 0, 0, .4); z-index: 20; }
  .card {
    position: fixed; top: 50%; left: 50%; transform: translate(-50%, -50%); z-index: 21;
    width: min(360px, calc(100vw - 24px)); display: flex; flex-direction: column; gap: 10px;
  }
  .top { display: flex; gap: 12px; align-items: flex-start; }
  .top img { image-rendering: pixelated; }
  .grow { flex: 1; display: flex; flex-direction: column; gap: 2px; }
  .qty { display: flex; gap: 6px; flex-wrap: wrap; align-items: center; }
  .qty input { width: 90px; }
  .qty button.active { border-color: var(--accent); color: var(--accent); }
  .more { display: flex; gap: 6px; flex-wrap: wrap; }
  .small { font-size: 12px; }
</style>

<!--
  "Sell on GE" dialog for one bank item: list it (default 1 below the cheapest other listing,
  never below the min price), or sell straight into an existing buy order. Can also save the
  settings as an auto-sell rule.
-->
<script lang="ts">
  import { untrack } from 'svelte'
  import { api } from '../lib/api'
  import type { GeMarket } from '../lib/types'

  let { code, name = code, have, characters, target = $bindable(''), priority = $bindable(60), onclose, onqueued }: {
    code: string; name?: string; have: number; characters: string[]
    target?: string; priority?: number; onclose: () => void; onqueued?: (msg: string) => void
  } = $props()

  let market = $state<GeMarket | null>(null)
  let error = $state('')
  let quantity = $state(untrack(() => Math.min(have, 100)))
  let price = $state(1)
  let undercut = $state(true)
  let fillBuyOrders = $state(false)
  let keep = $state(0)

  const otherAsks = $derived(market?.sells.filter((o) => !o.mine) ?? [])
  const lowestAsk = $derived(otherAsks.length ? Math.min(...otherAsks.map((o) => o.price)) : null)
  const listPrice = $derived(undercut && lowestAsk != null ? Math.max(price, lowestAsk - 1) : price)

  api.geMarket(untrack(() => code)).then((m) => {
    market = m
    const asks = m.sells.filter((o) => !o.mine).map((o) => o.price)
    price = asks.length ? Math.max(1, Math.min(...asks) - 1) : (m.recentSales[0]?.price ?? 1)
  }).catch((e) => (error = e.message))

  async function queue(spec: Parameters<typeof api.createTask>[0]['spec'], label: string) {
    error = ''
    try {
      const t = await api.createTask({ spec, assignedCharacter: target || undefined, priority: Number(priority) || 60 })
      onqueued?.(`Queued ${label} (#${t.id})`)
      onclose()
    } catch (e: any) { error = e.message }
  }

  const sell = () => {
    const q = Math.min(Math.floor(quantity), have)
    if (q < 1 || price < 1) return
    queue({ kind: 'ge_sell', itemCode: code, itemName: name, quantity: q, price: Math.floor(price), undercut, fillBuyOrders },
      `GE sell ${q}× ${name}`)
  }

  const sellInto = (orderId: string, orderQty: number, orderPrice: number) => {
    const q = Math.min(have, orderQty, Math.floor(quantity) || orderQty)
    if (q < 1) return
    queue({ kind: 'ge_sell', itemCode: code, itemName: name, quantity: q, price: orderPrice, undercut: false, buyOrderId: orderId },
      `sell ${q}× ${name} into buy order @${orderPrice}`)
  }

  async function saveRule() {
    error = ''
    try {
      const s = await api.geConfig()
      const rule = { itemCode: code, itemName: name, enabled: true, keep: Math.max(0, Math.floor(keep)), batch: 100,
        minPrice: Math.max(1, Math.floor(price)), undercut, fillBuyOrders, maxOpenOrders: 1 }
      await api.saveGeConfig({ ...s.config, sellRules: [...s.config.sellRules.filter((r) => r.itemCode !== code), rule] })
      onqueued?.(`Saved auto-sell rule for ${name}${s.config.autoTrade ? '' : ' (auto trading is off: enable it in GE rules)'}`)
      onclose()
    } catch (e: any) { error = e.message }
  }
</script>

<div class="backdrop" onclick={onclose} role="presentation"></div>
<div class="dialog panel">
  <div class="row" style="justify-content:space-between">
    <strong>Sell {name} on the GE</strong>
    <button onclick={onclose}>✕</button>
  </div>
  <p class="muted">Bank has {have}. Each listing holds at most 100; larger amounts are split.</p>

  <div class="row">
    <label>Character <select bind:value={target}>{#each characters as c}<option>{c}</option>{/each}</select></label>
    <label>Priority <input type="number" style="width:60px" bind:value={priority} /></label>
  </div>
  <div class="row">
    <label>Quantity <input type="number" min="1" max={have} step="100" style="width:90px" bind:value={quantity} /></label>
    <button class="small" onclick={() => (quantity = have)}>max</button>
    <label title="Fixed price, or the lowest price when undercutting">{undercut ? 'Min price' : 'Price'} <input type="number" min="1" style="width:90px" bind:value={price} /></label>
    <label><input type="checkbox" bind:checked={undercut} /> Undercut cheapest by 1</label>
    <label title="Sell into buy orders paying at least the min price before listing"><input type="checkbox" bind:checked={fillBuyOrders} /> Fill buy orders first</label>
  </div>
  <p class="muted">
    {#if market}
      Cheapest other listing: {lowestAsk ?? 'none'} · would list at <strong>{listPrice}</strong> each
      ({Math.min(quantity, have) * listPrice} gold before tax){#if market.recentSales.length} · last sale {market.recentSales[0].price}{/if}
    {:else}Loading market…{/if}
  </p>
  <div class="row">
    <button onclick={sell} disabled={!target || quantity < 1}>Queue sell</button>
    <label title="Bank copies the auto rule never sells">Keep <input type="number" min="0" style="width:70px" bind:value={keep} /></label>
    <button onclick={saveRule}>Save as auto-sell rule (batches of 100)</button>
  </div>

  {#if market}
    <h4>Buy orders</h4>
    {#if market.buys.length === 0}<p class="muted">No buy orders for this item.</p>{:else}
      <table>
        <thead><tr><th>Price</th><th>Wanted</th><th>Account</th><th></th></tr></thead>
        <tbody>
          {#each market.buys as o (o.id)}
            <tr><td>{o.price}</td><td>{o.quantity}</td><td>{o.account ?? ''}{o.mine ? ' (you)' : ''}</td>
              <td>{#if !o.mine}<button class="small" onclick={() => sellInto(o.id, o.quantity, o.price)} disabled={!target}>
                Sell {Math.min(have, o.quantity, Math.floor(quantity) || o.quantity)} into</button>{/if}</td></tr>
          {/each}
        </tbody>
      </table>
    {/if}
    <h4>Listings</h4>
    {#if market.sells.length === 0}<p class="muted">Nobody is selling this item.</p>{:else}
      <table>
        <thead><tr><th>Price</th><th>Qty</th><th>Account</th></tr></thead>
        <tbody>
          {#each market.sells.slice(0, 10) as o (o.id)}
            <tr><td>{o.price}</td><td>{o.quantity}</td><td>{o.account ?? ''}{o.mine ? ' (you)' : ''}</td></tr>
          {/each}
        </tbody>
      </table>
    {/if}
  {/if}
  {#if error}<p class="error">{error}</p>{/if}
</div>

<style>
  .backdrop { position: fixed; inset: 0; background: rgba(0, 0, 0, .4); z-index: 10; }
  .dialog { position: fixed; top: 6vh; left: 50%; transform: translateX(-50%); width: min(720px, 94vw);
    max-height: 88vh; overflow: auto; z-index: 11; }
</style>

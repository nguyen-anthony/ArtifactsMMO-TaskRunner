<!--
  Grand Exchange automation settings (config kind `ge`). `mode` picks which rule list is edited
  here; the global switches are shared, so both the Bank (sell) and GE (buy) pages show them.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import type { GeBuyRule, GeConfig, GeSellRule } from '../lib/types'

  let { mode }: { mode: 'sell' | 'buy' } = $props()

  let config = $state<GeConfig | null>(null)
  let decisions = $state<string[]>([])
  let lastTick = $state(0)
  let message = $state('')
  let error = $state('')
  let names = $state<Record<string, string>>({})
  let newCode = $state('')

  const apply = (s: { config: GeConfig; lastDecisions: string[]; lastTickMillis: number }) => {
    config = s.config; decisions = s.lastDecisions; lastTick = s.lastTickMillis
  }
  const load = () => api.geConfig().then(apply).catch((e) => (error = e.message))
  load()
  catalog().then((c) => (names = Object.fromEntries(c.items.map((i) => [i.code, i.name])))).catch(() => {})

  async function save() {
    if (!config) return
    error = ''
    try { apply(await api.saveGeConfig(config)); message = 'Saved' } catch (e: any) { error = e.message }
  }
  async function run() {
    error = ''
    try { apply(await api.runGeAuto()); message = 'Ran auto rules' } catch (e: any) { error = e.message }
  }

  function addRule() {
    const code = newCode.trim()
    if (!config || !code) return
    const itemName = names[code] ?? code
    if (mode === 'sell') {
      if (config.sellRules.some((r) => r.itemCode === code)) return
      config.sellRules.push({ itemCode: code, itemName, enabled: true, keep: 0, batch: 100, minPrice: 1, undercut: true, fillBuyOrders: false, maxOpenOrders: 1 } satisfies GeSellRule)
    } else {
      if (config.buyRules.some((r) => r.itemCode === code)) return
      config.buyRules.push({ itemCode: code, itemName, enabled: true, maxPrice: 1, targetQuantity: 100, batch: 100, goldFloor: 0, dailyCap: 0 } satisfies GeBuyRule)
    }
    newCode = ''
  }
  const removeSell = (code: string) => config && (config.sellRules = config.sellRules.filter((r) => r.itemCode !== code))
  const removeBuy = (code: string) => config && (config.buyRules = config.buyRules.filter((r) => r.itemCode !== code))

  const relevant = $derived(decisions.filter((d) => !d.startsWith(mode === 'sell' ? 'buy ' : 'sell ')))
</script>

<div class="panel" style="margin-bottom:12px">
  <div class="row" style="justify-content:space-between">
    <strong>GE auto-{mode} rules</strong>
    <div class="row">
      <button onclick={run}>Run now</button>
      <button onclick={save} disabled={!config}>Save</button>
    </div>
  </div>
  {#if config}
    <div class="row">
      <label title="Master switch for all auto-sell and auto-buy rules"><input type="checkbox" bind:checked={config.autoTrade} /> Auto trading on</label>
      <label title="Only log what would be queued"><input type="checkbox" bind:checked={config.dryRun} /> Dry run</label>
      <label>Rule task priority <input type="number" style="width:60px" bind:value={config.priority} /></label>
      <label title="Queue a claim task whenever items/gold are waiting in pending items (e.g. filled buy orders)"><input type="checkbox" bind:checked={config.autoClaim} /> Auto-claim pending items</label>
      <label>Claim priority <input type="number" style="width:60px" bind:value={config.claimPriority} /></label>
    </div>

    {#if mode === 'sell'}
      <p class="muted">Lists bank stock above "keep" in batches (one task per batch), 1 below the cheapest listing, never under the min price.</p>
      <table>
        <thead><tr><th>On</th><th>Item</th><th>Keep</th><th>Batch</th><th>Min price</th><th>Undercut</th><th>Fill buy orders</th><th>Max open orders</th><th></th></tr></thead>
        <tbody>
          {#each config.sellRules as r (r.itemCode)}
            <tr>
              <td><input type="checkbox" bind:checked={r.enabled} /></td>
              <td>{r.itemName ?? r.itemCode}</td>
              <td><input type="number" min="0" style="width:70px" bind:value={r.keep} /></td>
              <td><input type="number" min="1" step="100" style="width:70px" bind:value={r.batch} /></td>
              <td><input type="number" min="1" style="width:80px" bind:value={r.minPrice} /></td>
              <td><input type="checkbox" bind:checked={r.undercut} /></td>
              <td><input type="checkbox" bind:checked={r.fillBuyOrders} /></td>
              <td><input type="number" min="1" style="width:60px" bind:value={r.maxOpenOrders} /></td>
              <td><button class="small" onclick={() => removeSell(r.itemCode)}>Remove</button></td>
            </tr>
          {/each}
        </tbody>
      </table>
    {:else}
      <p class="muted">Keeps the bank at the target by buying existing listings at or under the max price, with bank gold above the floor. Daily cap 0 = unlimited.</p>
      <table>
        <thead><tr><th>On</th><th>Item</th><th>Max price</th><th>Target in bank</th><th>Batch</th><th>Gold floor</th><th>Daily cap</th><th></th></tr></thead>
        <tbody>
          {#each config.buyRules as r (r.itemCode)}
            <tr>
              <td><input type="checkbox" bind:checked={r.enabled} /></td>
              <td>{r.itemName ?? r.itemCode}</td>
              <td><input type="number" min="1" style="width:80px" bind:value={r.maxPrice} /></td>
              <td><input type="number" min="0" style="width:80px" bind:value={r.targetQuantity} /></td>
              <td><input type="number" min="1" step="100" style="width:70px" bind:value={r.batch} /></td>
              <td><input type="number" min="0" style="width:90px" bind:value={r.goldFloor} /></td>
              <td><input type="number" min="0" style="width:90px" bind:value={r.dailyCap} /></td>
              <td><button class="small" onclick={() => removeBuy(r.itemCode)}>Remove</button></td>
            </tr>
          {/each}
        </tbody>
      </table>
    {/if}
    <div class="row">
      <input list="ge-rule-items-{mode}" bind:value={newCode} placeholder="item code" />
      <datalist id="ge-rule-items-{mode}">{#each Object.entries(names) as [c, n]}<option value={c}>{n}</option>{/each}</datalist>
      <button onclick={addRule} disabled={!newCode.trim()}>Add {mode} rule</button>
      <span class="muted">Remember to Save.</span>
    </div>
    {#if lastTick}
      <details>
        <summary class="muted">Last run {new Date(lastTick).toLocaleTimeString()} — {relevant.length} decision(s)</summary>
        <ul>{#each relevant as d}<li>{d}</li>{/each}</ul>
      </details>
    {/if}
  {/if}
  {#if message}<span>{message}</span>{/if}
  {#if error}<span class="error">{error}</span>{/if}
</div>

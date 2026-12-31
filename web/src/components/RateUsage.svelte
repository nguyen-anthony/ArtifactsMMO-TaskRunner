<!-- Game API rate-limit usage: one bar per bucket and window, colored by how close it is to the limit. -->
<script lang="ts">
  import { api } from '../lib/api'
  import type { RateWindow } from '../lib/types'

  let { compact = false }: { compact?: boolean } = $props()
  let expanded = $state(false)
  let rates = $state<Record<string, RateWindow[]>>({})
  const load = () => api.rates().then((r) => (rates = r.buckets)).catch(() => {})
  load()
  $effect(() => { const t = setInterval(load, 5000); return () => clearInterval(t) })

  const per = (ms: number) => (ms >= 3_600_000 ? 'hour' : ms >= 60_000 ? 'minute' : 'second')
  const title = (b: string) => b.replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase())
  const pct = (w: RateWindow) => (w.limit > 0 ? Math.min(100, (w.used / w.limit) * 100) : 0)
  const level = (p: number) => (p >= 90 ? 'bad' : p >= 70 ? 'warn' : 'ok')
  const busiest = $derived(Math.max(0, ...Object.values(rates).flat().map(pct)))
</script>

<svelte:window onclick={() => (expanded = false)} onkeydown={(e) => e.key === 'Escape' && (expanded = false)} />

{#if compact && Object.keys(rates).length}
  <div class="compact">
    <button class="pill" title="Busiest game API limit" onclick={(e) => { e.stopPropagation(); expanded = !expanded }}>
      API <span class="mini"><span class={level(busiest)} style="width:{busiest}%"></span></span> {busiest.toFixed(0)}%
    </button>
  </div>
{/if}
{#if (!compact || expanded) && Object.keys(rates).length}
  <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
  <div class="panel rates" class:pop={compact} onclick={(e) => e.stopPropagation()}>
    <div class="title">
      <strong>Game API usage</strong>
      {#if compact}<button class="close" onclick={() => (expanded = false)} title="Close (Esc)">✕</button>{/if}
    </div>
    <div class="buckets">
      {#each Object.entries(rates) as [bucket, windows] (bucket)}
        <div class="bucket">
          <span class="name">{title(bucket)}</span>
          {#each windows as w (w.windowMillis)}
            {@const p = pct(w)}
            <div class="win" title="{w.used} of {w.limit} requests used this {per(w.windowMillis)}">
              <div class="bar"><div class={level(p)} style="width:{p}%"></div></div>
              <span class="muted small">{w.used} / {w.limit} per {per(w.windowMillis)}</span>
            </div>
          {/each}
        </div>
      {/each}
    </div>
  </div>
{/if}

<style>
  .title { display: flex; justify-content: space-between; align-items: center; }
  .close { padding: 0 8px; }
  .compact { position: relative; display: inline-block; }
  .pill { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; }
  .mini { width: 48px; height: 6px; background: var(--bg); border-radius: 3px; overflow: hidden; display: inline-block; }
  .mini span { display: block; height: 100%; }
  .pop { position: absolute; right: 12px; z-index: 7; width: min(560px, calc(100vw - 24px)); }
  .rates { margin-bottom: 12px; display: flex; flex-direction: column; gap: 8px; }
  .buckets { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 12px; }
  .bucket { display: flex; flex-direction: column; gap: 4px; }
  .name { font-weight: 500; }
  .win { display: flex; flex-direction: column; gap: 2px; }
  .bar { height: 6px; background: var(--bg); border-radius: 3px; overflow: hidden; }
  .bar div { height: 100%; }
  .ok { background: var(--ok); }
  .warn { background: var(--warn); }
  .bad { background: var(--bad); }
  .small { font-size: 12px; }
</style>

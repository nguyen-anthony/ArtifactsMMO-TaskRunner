<!--
  Bank automation in a right-side drawer: restock thresholds, cleanup and GE auto-sell rules.
  The bank grid stays visible (and searchable) behind it.
-->
<script lang="ts" module>
  export type AutomationTab = 'restock' | 'cleanup' | 'sell'
</script>

<script lang="ts">
  import BankThresholds from './BankThresholds.svelte'
  import BankCleanup from './BankCleanup.svelte'
  import GeRules from './GeRules.svelte'

  let { tab = $bindable('restock'), editCode = $bindable(null), characters = [], target = '', onclose }: {
    tab?: AutomationTab; editCode?: string | null; characters?: string[]; target?: string; onclose: () => void
  } = $props()

  const TABS: { id: AutomationTab; label: string }[] = [
    { id: 'restock', label: 'Restock' }, { id: 'cleanup', label: 'Cleanup' }, { id: 'sell', label: 'GE auto-sell' },
  ]
  function onkeydown(e: KeyboardEvent) { if (e.key === 'Escape') onclose() }
</script>

<svelte:window {onkeydown} />

<aside class="drawer panel" aria-label="Bank automation">
  <div class="head">
    <strong>Bank automation</strong>
    <button onclick={onclose} title="Close (Esc)">✕</button>
  </div>
  <div class="tabs" role="tablist">
    {#each TABS as t (t.id)}
      <button role="tab" aria-selected={tab === t.id} class:active={tab === t.id} onclick={() => (tab = t.id)}>{t.label}</button>
    {/each}
  </div>
  <div class="body">
    {#if tab === 'restock'}<BankThresholds bind:editCode {characters} />
    {:else if tab === 'cleanup'}<BankCleanup {target} />
    {:else}<GeRules mode="sell" />{/if}
  </div>
</aside>

<style>
  /* No backdrop: the bank grid stays usable while editing rules. */
  .drawer {
    position: fixed; top: 0; right: 0; bottom: 0; width: min(560px, 100vw); overflow-y: auto;
    z-index: 11; border-radius: 0; display: flex; flex-direction: column; gap: 8px;
    box-shadow: -8px 0 24px rgba(0, 0, 0, .35);
  }
  .head { display: flex; justify-content: space-between; align-items: center; }
  .head strong { font-size: 16px; }
  .tabs { display: flex; gap: 4px; border-bottom: 1px solid var(--border); }
  .tabs button { border: none; border-bottom: 2px solid transparent; border-radius: 0; background: none; }
  .tabs button.active { border-bottom-color: var(--accent); color: var(--accent); }
  .body { display: flex; flex-direction: column; gap: 12px; }
</style>

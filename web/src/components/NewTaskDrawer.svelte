<!--
  Right-side drawer for creating a task or boss group (or editing a character's default task).
  Boss groups open wide for the co-op loadout table.
-->
<script lang="ts">
  import NewTaskForm from './NewTaskForm.svelte'
  import type { CharacterDto } from '../lib/types'

  let { initialCharacter = '', fillerFor = null, onclose, onqueued = () => {} }: {
    initialCharacter?: string; fillerFor?: CharacterDto | null; onclose: () => void; onqueued?: (m: string) => void
  } = $props()

  let mode = $state<'solo' | 'boss'>('solo')
  function onkeydown(e: KeyboardEvent) { if (e.key === 'Escape') onclose() }
</script>

<svelte:window {onkeydown} />

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
<div class="backdrop" onclick={onclose}></div>
<aside class="drawer panel" class:wide={mode === 'boss'} aria-label="New task">
  <div class="head">
    <strong>{fillerFor ? `${fillerFor.name}: default task` : initialCharacter ? `New task for ${initialCharacter}` : 'New task'}</strong>
    <button onclick={onclose} title="Close (Esc)">✕</button>
  </div>
  <NewTaskForm {initialCharacter} {fillerFor} bind:mode {onqueued} />
</aside>

<style>
  .backdrop { position: fixed; inset: 0; background: rgba(0, 0, 0, .4); z-index: 10; }
  .drawer {
    position: fixed; top: 0; right: 0; bottom: 0; width: min(620px, 100vw); overflow-y: auto;
    z-index: 11; border-radius: 0; display: flex; flex-direction: column; gap: 8px;
    transition: width .15s ease;
  }
  .drawer.wide { width: min(1100px, 100vw); }
  .head { display: flex; justify-content: space-between; align-items: center; }
  .head strong { font-size: 16px; }
</style>

<script lang="ts">
  import { untrack } from 'svelte'
  import { api } from '../lib/api'
  import type { ProgressionConfig, ProgressionState } from '../lib/types'
  let { state: progression, roster, onSaved }: { state: ProgressionState; roster: string[]; onSaved: (s: ProgressionState) => void } = $props()

  const copy = (c: ProgressionConfig): ProgressionConfig => ({ ...c, equipmentCrafter: c.equipmentCrafter ?? null,
    leadCook: c.leadCook ?? null, leadAlchemist: c.leadAlchemist ?? null, minWinRate: c.minWinRate ?? 0.95, excludedCharacters: [...c.excludedCharacters] })
  let config = $state<ProgressionConfig>(untrack(() => copy(progression.config)))
  let busy = $state(false)
  let error = $state('')
  let message = $state('')

  function exclude(name: string, excluded: boolean) {
    config.excludedCharacters = excluded ? [...new Set([...config.excludedCharacters, name])] : config.excludedCharacters.filter((c) => c !== name)
  }
  async function save() {
    busy = true; error = ''; message = ''
    try {
      const next = await api.saveProgression({ ...config, levelSpread: Number(config.levelSpread), minWinRate: Number(config.minWinRate) })
      config = copy(next.config)
      onSaved(next)
      message = 'Saved.'
    } catch (e: any) { error = e.message } finally { busy = false }
  }
</script>

<section class="card">
  <h3>Progression settings</h3>
  {#if error}<p class="bad" role="alert">{error}</p>{/if}
  {#if message}<p class="muted" role="status">{message}</p>{/if}
  <label class="toggle"><input type="checkbox" bind:checked={config.enabled} /> Plan from my account <span class="muted">(read-only; turning this off also stops running plans)</span></label>
  <h4>Roles</h4>
  <div class="row">
    <label>Equipment crafter
      <select bind:value={config.equipmentCrafter}><option value={null}>Unassigned</option>{#each roster as name}<option value={name}>{name}</option>{/each}</select>
      <span class="muted">Only this character crafts weapons, gear and jewelry.</span>
    </label>
    <label>Lead cook
      <select bind:value={config.leadCook}><option value={null}>No preference</option>{#each roster as name}<option value={name}>{name}</option>{/each}</select>
      <span class="muted">Preferred, not required.</span>
    </label>
    <label>Lead alchemist
      <select bind:value={config.leadAlchemist}><option value={null}>No preference</option>{#each roster as name}<option value={name}>{name}</option>{/each}</select>
      <span class="muted">Preferred, not required.</span>
    </label>
    <label>Keep levels within
      <input type="number" min="0" max="20" bind:value={config.levelSpread} />
      <span class="muted">Soft preference when picking helpers.</span>
    </label>
    <label>Fight only when wins are at least
      <select bind:value={config.minWinRate}>{#each [0.9, 0.95, 0.98, 0.99] as r}<option value={r}>{Math.round(r * 100)}%</option>{/each}</select>
      <span class="muted">Predicted at full HP before every fight.</span>
    </label>
  </div>
  <h4>Leave out of plans</h4>
  <div class="row">
    {#each roster as name}
      <label class="toggle"><input type="checkbox" checked={config.excludedCharacters.includes(name)} onchange={(e) => exclude(name, e.currentTarget.checked)} /> {name}</label>
    {/each}
  </div>
  <p class="muted">Left-out characters keep running their own tasks; they just aren't picked for plans.</p>
  <button disabled={busy} onclick={save}>Save settings</button>
</section>

<style>
  .row { display: flex; flex-wrap: wrap; gap: 20px; align-items: start; margin-bottom: 12px; }
  .row label:not(.toggle) { display: flex; flex-direction: column; gap: 4px; max-width: 220px; }
  input[type='number'] { width: 90px; }
</style>

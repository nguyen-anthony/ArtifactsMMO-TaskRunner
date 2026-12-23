<script lang="ts">
  import { untrack } from 'svelte'
  import { api } from '../lib/api'
  import type { CampaignExecutionState, CampaignHelperRequest, CampaignStageRequest, CampaignStartRequest,
    ProgressionGoal, ProgressionLadderStage, ProgressionState } from '../lib/types'

  let { goal, preview, inCampaign, onApproved, onAdd, onRefresh, onClose }: {
    goal: ProgressionGoal; preview: ProgressionState; inCampaign: boolean
    onApproved: (s: CampaignExecutionState) => void; onAdd: (r: CampaignStartRequest) => void
    onRefresh: () => Promise<void>; onClose: () => void
  } = $props()

  const EFFORTS = [{ label: 'Small', n: 50 }, { label: 'Medium', n: 100 }, { label: 'Large', n: 200 }]
  const toRequest = (s: ProgressionLadderStage): CampaignStageRequest =>
    ({ kind: s.kind, code: s.code, targetLevel: s.targetLevel, maxAttempts: s.maxAttempts })
  // The form is seeded once from the suggestion; later edits are the user's.
  const ladder = untrack(() => goal.ladder ?? null)
  const characters = $derived(preview.plan?.characters ?? [])
  const combat = $derived(goal.type === 'combat_kill' || goal.type === 'combat_drop')

  let character = $state(untrack(() => ladder?.character ?? goal.materialCharacter ?? preview.plan?.characters[0]?.name ?? ''))
  let stages = $state<CampaignStageRequest[]>(ladder?.stages.map(toRequest) ?? [])
  let helpers = $state<CampaignHelperRequest[]>((ladder?.suppliers ?? []).map((s) => ({
    character: s.character, itemCode: s.itemCode, quantity: s.quantity, maxActions: s.maxActions, stages: s.stages.map(toRequest) })))
  let units = $state(1)
  let trainingRecipe = $state('')
  let trainingCrafts = $state(0)
  const caps = $derived(stages.reduce((n, s) => n + Number(s.maxAttempts), 0) + Number(trainingCrafts) +
    helpers.reduce((n, h) => n + (h.stages ?? []).reduce((m, s) => m + Number(s.maxAttempts), 0), 0))
  let budget = $state(EFFORTS.find((e) => e.n >= caps + 20)?.n ?? 200)
  let confirm = $state(false)
  let busy = $state(false)
  let error = $state('')

  const crew = $derived([character, ...helpers.map((h) => h.character)].filter(Boolean))
  const stale = $derived(!preview.plan || Date.now() - preview.plan.computedAtMillis > 110_000)
  const fits = $derived(caps <= Number(budget))
  const supplierFor = (code: string) => ladder?.suppliers?.find((s) => s.itemCode === code)
  const step = (s: CampaignStageRequest) => `${s.kind === 'gather' ? 'Gather' : 'Craft'} ${s.code} until level ${s.targetLevel} (up to ${s.maxAttempts} tries)`

  function changeSpecialist(name: string) {
    character = name
    // Suggested training was computed for the suggested character only.
    stages = name === ladder?.character ? ladder.stages.map(toRequest) : []
    confirm = false
  }
  function changeSupplier(i: number, name: string) {
    const h = helpers[i]
    const pick = supplierFor(h.itemCode)?.candidates.find((c) => c.character === name)
    const old = (h.stages ?? []).reduce((n, s) => n + Number(s.maxAttempts), 0)
    const next = pick ? pick.stages.reduce((n, s) => n + s.maxAttempts, 0) : old
    helpers[i] = { ...h, character: name, maxActions: Math.min(200, Number(h.maxActions) - old + next), stages: pick ? pick.stages.map(toRequest) : h.stages }
    confirm = false
  }
  function request(): CampaignStartRequest {
    const num = (s: CampaignStageRequest) => ({ ...s, targetLevel: Number(s.targetLevel), maxAttempts: Number(s.maxAttempts) })
    return { goalId: goal.id, character, previewCapturedAtMillis: preview.plan?.computedAtMillis ?? 0,
      progressUnits: Number(units), maxActions: Number(budget), acknowledgeExecution: true,
      trainingRecipeCode: trainingRecipe.trim() || null, maxTrainingCrafts: trainingRecipe.trim() ? Number(trainingCrafts) : 0,
      stages: stages.map(num),
      helpers: helpers.map((h) => ({ ...h, quantity: Number(h.quantity), maxActions: Number(h.maxActions), stages: (h.stages ?? []).map(num) })) }
  }
  async function approve() {
    busy = true; error = ''
    try { onApproved(await api.approveCampaign(request())) } catch (e: any) { error = e.message } finally { busy = false }
  }
  async function refresh() {
    busy = true; error = ''
    try { await onRefresh() } catch (e: any) { error = e.message } finally { busy = false }
  }
</script>

<section class="card review">
  <div class="head">
    <div>
      <h3>{goal.achievementName}</h3>
      <p class="muted">{goal.type} {goal.target} · {goal.progress ?? '?'} / {goal.total} · {goal.points} points</p>
    </div>
    <button onclick={onClose}>Close</button>
  </div>
  {#if error}<p class="bad" role="alert">{error}</p>{/if}

  <h4>The plan</h4>
  <div class="lane">
    <label>Final craft by
      <select value={character} onchange={(e) => changeSpecialist(e.currentTarget.value)}>
        {#each characters as c}<option value={c.name}>{c.name}{c.name === ladder?.character ? ' (suggested)' : ''}</option>{/each}
      </select>
    </label>
    <ol>
      {#each stages as s}<li>{step(s)}</li>{/each}
      {#if helpers.length}<li>Wait for {helpers.map((h) => `${h.quantity} ${h.itemCode}`).join(' and ')}</li>{/if}
      {#if combat}
        <li>Equip the best gear it already owns (checked once when the plan starts)</li>
        <li>Rest to full HP, confirm at least {Math.round((preview.config.minWinRate ?? 0.95) * 100)}% predicted wins, then fight</li>
        <li><strong>{goal.type === 'combat_kill' ? `Kill ${goal.target}` : `Fight for ${goal.target} drops`}</strong> for official credit · stops after one loss</li>
      {:else}
        <li><strong>{goal.type === 'crafting' ? 'Craft' : 'Gather'} {goal.target}</strong> for official credit</li>
      {/if}
    </ol>
    {#if ladder && character !== ladder.character}<p class="muted">Training was suggested for {ladder.character}. Add steps for {character} under Advanced if needed.</p>{/if}
  </div>
  {#each helpers as h, i}
    {@const sup = supplierFor(h.itemCode)}
    <div class="lane">
      <label>{h.itemCode} supplied by
        <select value={h.character} onchange={(e) => changeSupplier(i, e.currentTarget.value)}>
          {#each sup?.candidates ?? [] as c}<option value={c.character}>{c.character}{c.character === sup?.character ? ' (suggested)' : ''} · {c.trainingLevels ? `${c.trainingLevels} levels to train` : 'ready'}{c.idle ? '' : ' · busy'}</option>{/each}
          {#if !sup}<option value={h.character}>{h.character}</option>{/if}
        </select>
      </label>
      <ol>
        {#each h.stages ?? [] as s}<li>{step(s)}</li>{/each}
        <li>Make and bank {h.quantity} {h.itemCode}</li>
      </ol>
    </div>
  {/each}
  {#each ladder?.notes.filter((n) => !n.startsWith('Attempt caps are editable')) ?? [] as note}<p class="muted">{note}</p>{/each}

  <h4>How much</h4>
  <div class="row">
    <label>Achievement units <input type="number" min="1" max="25" bind:value={units} /></label>
    <div class="efforts" role="group" aria-label="Effort limit">
      {#each EFFORTS as e}
        <button class:selected={Number(budget) === e.n} onclick={() => (budget = e.n)}>{e.label} · {e.n} actions</button>
      {/each}
    </div>
  </div>
  {#if !fits}<p class="bad">Training alone may use {caps} actions. Pick a larger effort or trim training under Advanced.</p>{/if}

  <details>
    <summary>Advanced</summary>
    {#if combat}<p class="muted">Fight plans have no training steps or helpers yet.</p>{/if}
    <label>Exact action limit (1–200) <input type="number" min="1" max="200" bind:value={budget} /></label>
    <h5>{character} training steps (max 4, 3 per skill, 10 levels each)</h5>
    {#each stages as s, i}
      <div class="row">
        <select bind:value={s.kind}><option value="gather">Gather</option><option value="craft">Craft</option></select>
        <input bind:value={s.code} placeholder={s.kind === 'gather' ? 'resource code' : 'recipe code'} />
        <label>to level <input type="number" min="1" bind:value={s.targetLevel} /></label>
        <label>max tries <input type="number" min="1" max="100" bind:value={s.maxAttempts} /></label>
        <button onclick={() => (stages = stages.filter((_, n) => n !== i))}>Remove</button>
      </div>
    {/each}
    <button disabled={stages.length >= 4} onclick={() => (stages = [...stages, { kind: 'craft', code: '', targetLevel: 1, maxAttempts: 25 }])}>Add step</button>
    <div class="row">
      <label>Final skill-up recipe <input bind:value={trainingRecipe} placeholder="optional" /></label>
      <label>max crafts <input type="number" min="0" max="100" bind:value={trainingCrafts} /></label>
    </div>
    {#each helpers as h, i}
      <h5>{h.character || 'Helper'} → {h.itemCode}</h5>
      <div class="row">
        <label>Character <select bind:value={h.character}>{#each characters as c}<option value={c.name}>{c.name}</option>{/each}</select></label>
        <label>Item <input bind:value={h.itemCode} /></label>
        <label>Quantity <input type="number" min="1" max="100" bind:value={h.quantity} /></label>
        <label>Action limit <input type="number" min="1" max="200" bind:value={h.maxActions} /></label>
        <button onclick={() => (helpers = helpers.filter((_, n) => n !== i))}>Remove helper</button>
      </div>
      {#each h.stages ?? [] as s, j}
        <div class="row">
          <select bind:value={s.kind}><option value="gather">Gather</option><option value="craft">Craft</option></select>
          <input bind:value={s.code} />
          <label>to level <input type="number" min="1" bind:value={s.targetLevel} /></label>
          <label>max tries <input type="number" min="1" max="100" bind:value={s.maxAttempts} /></label>
          <button onclick={() => (h.stages = (h.stages ?? []).filter((_, n) => n !== j))}>Remove</button>
        </div>
      {/each}
      <button disabled={(h.stages ?? []).length >= 4} onclick={() => (h.stages = [...(h.stages ?? []), { kind: 'gather', code: '', targetLevel: 1, maxAttempts: 25 }])}>Add step</button>
    {/each}
    <button disabled={helpers.length >= 2 || goal.type !== 'crafting'} onclick={() => (helpers = [...helpers, { character: '', itemCode: '', quantity: 1, maxActions: 50, stages: [] }])}>Add helper</button>
  </details>

  <details class="help">
    <summary>What the plan will and won't do</summary>
    <ul>
      <li>Only gathering, crafting, solo fights against ordinary monsters, gear swaps, resting, walking and bank moves. No buying, selling, food or potions, teleports or deleting items.</li>
      <li>Never goes over the action limit or any step's tries, even after a restart.</li>
      <li>Switches recipes only when the game shows the new level; skips steps you've already reached.</li>
      <li>Stops and asks you if something changes, nothing improves for 3 tries, or a limit runs out. It never picks other characters or recipes itself.</li>
      <li>Your manual, event and raid tasks still come first. Plans expire after 6 hours.</li>
    </ul>
  </details>

  {#if stale}
    <p class="muted">Plans must be approved from data less than 2 minutes old. <button disabled={busy} onclick={refresh}>Refresh now</button></p>
  {/if}
  <label class="confirm"><input type="checkbox" bind:checked={confirm} /> Run this plan on {crew.join(' and ') || 'the chosen characters'}</label>
  <div class="row">
    <button class="primary" disabled={busy || !confirm || stale || !character || !fits} onclick={approve}>Approve (starts paused)</button>
    <button disabled={busy || stale || !character || !fits || inCampaign} onclick={() => onAdd(request())}>{inCampaign ? 'In campaign' : 'Add to campaign instead'}</button>
  </div>
</section>

<style>
  .review { border: 1px solid var(--border); }
  .head { display: flex; justify-content: space-between; align-items: start; }
  .head h3 { margin: 0; }
  .lane { border-left: 3px solid var(--border); padding: 4px 12px; margin: 10px 0; }
  .lane label { display: flex; gap: 8px; align-items: center; }
  .row { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; margin: 10px 0; }
  .efforts { display: flex; gap: 6px; }
  .efforts .selected, .primary { font-weight: bold; outline: 2px solid currentColor; }
  input[type='number'] { width: 80px; }
  details { margin: 12px 0; }
  summary { cursor: pointer; }
  .confirm { display: block; margin-top: 12px; }
</style>

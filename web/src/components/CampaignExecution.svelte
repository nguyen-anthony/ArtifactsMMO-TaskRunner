<script lang="ts">
  import { api } from '../lib/api'
  import type { CampaignExecutionState, CampaignHelperRequest, CampaignRun, CampaignStage, CampaignStageRequest, CampaignStartRequest, ProgressionState } from '../lib/types'
  let { preview }: { preview: ProgressionState | null } = $props()
  let execution = $state<CampaignExecutionState | null>(null)
  let goalId = $state('')
  let character = $state('')
  let units = $state(1)
  let budget = $state(100)
  let train = $state(false)
  let trainingRecipe = $state('')
  let trainingBudget = $state(25)
  let helpers = $state<CampaignHelperRequest[]>([])
  let acknowledge = $state(false)
  let busy = $state(false)
  let error = $state('')
  let slices = $state<CampaignStartRequest[]>([])
  let campaignBudget = $state(200)
  let stages = $state<CampaignStageRequest[]>([])
  const selectedGoal = $derived((preview?.plan?.goals ?? []).find((g) => g.id === goalId))
  const ladder = $derived(selectedGoal?.ladder ?? null)
  const stageCaps = $derived(stages.reduce((n, s) => n + Number(s.maxAttempts), 0) + (train ? Number(trainingBudget) : 0))
  const activeCampaign = $derived(execution?.campaigns?.find((c) => c.status === 'RUNNING' || c.status === 'PAUSED'))
  const choices = $derived((preview?.plan?.goals ?? []).filter((g) => ['gathering', 'crafting'].includes(g.type)
    && (g.remaining ?? 0) > 0 && !g.existingTaskIds.length))
  const current = $derived(execution?.runs.find((r) => r.status === 'RUNNING' || r.status === 'PAUSED'))
  const trainingChoices = $derived((preview?.plan?.recommendations ?? []).filter((r) =>
    r.action === 'train_craft' && r.goalIds.includes(goalId) && r.character === character))
  const stock = (items: Record<string, number>) => Object.entries(items).map(([code, n]) => `${n} ${code}`).join(', ') || 'none'
  const date = (n: number) => new Date(n).toLocaleString()

  async function refresh() {
    try { execution = await api.campaignExecution(); error = '' } catch (e: any) { error = e.message }
  }
  refresh()
  const stageRequests = () => stages.map((s) => ({ ...s, targetLevel: Number(s.targetLevel), maxAttempts: Number(s.maxAttempts) }))
  function useSuggestedLadder() {
    if (!ladder) return
    character = ladder.character
    stages = ladder.stages.map(({ kind, code, targetLevel, maxAttempts }) => ({ kind, code, targetLevel, maxAttempts }))
    helpers = (ladder.suppliers ?? []).map((s) => ({ character: s.character, itemCode: s.itemCode, quantity: s.quantity, maxActions: s.maxActions,
      stages: s.stages.map(({ kind, code, targetLevel, maxAttempts }) => ({ kind, code, targetLevel, maxAttempts })) }))
    acknowledge = false
  }
  const supplierFor = (itemCode: string) => (ladder?.suppliers ?? []).find((s) => s.itemCode === itemCode)
  function chooseSupplier(i: number, name: string) {
    const h = helpers[i]
    const suggestion = supplierFor(h.itemCode)
    const pick = suggestion?.candidates.find((c) => c.character === name)
    const oldCaps = (h.stages ?? []).reduce((n, s) => n + Number(s.maxAttempts), 0)
    const caps = pick ? pick.stages.reduce((n, s) => n + s.maxAttempts, 0) : oldCaps
    helpers[i] = { ...h, character: name, maxActions: Math.min(200, Number(h.maxActions) - oldCaps + caps),
      stages: pick ? pick.stages.map(({ kind, code, targetLevel, maxAttempts }) => ({ kind, code, targetLevel, maxAttempts })) : h.stages }
    acknowledge = false
  }
  const helperCaps = $derived(helpers.reduce((n, h) => n + (h.stages ?? []).reduce((m, s) => m + Number(s.maxAttempts), 0), 0))
  function stageState(run: CampaignRun, s: CampaignStage): string {
    const level = s.lastLevel
    if (level != null && level >= s.targetLevel) return s.attempts === 0 ? 'skipped — already satisfied' : 'done'
    const first = (run.stages ?? []).find((x) => x.lastLevel == null || x.lastLevel < x.targetLevel)
    return first?.id === s.id && run.phase === 'PREREQUISITES' ? 'active' : 'waiting'
  }
  function selection(): CampaignStartRequest {
    return { goalId, character, previewCapturedAtMillis: preview?.plan?.computedAtMillis ?? 0,
      progressUnits: Number(units), maxActions: Number(budget), acknowledgeExecution: true,
      trainingRecipeCode: train ? trainingRecipe : null, maxTrainingCrafts: train ? Number(trainingBudget) : 0,
      helpers: helpers.map((h) => ({ ...h, quantity: Number(h.quantity), maxActions: Number(h.maxActions), stages: (h.stages ?? []).map((s) => ({ ...s, targetLevel: Number(s.targetLevel), maxAttempts: Number(s.maxAttempts) })) })), stages: stageRequests() }
  }
  function addSlice() {
    slices = [...slices, selection()]
    acknowledge = false
  }
  async function approveMulti() {
    busy = true; error = ''
    try {
      execution = await api.approveMultiGoalCampaign({ slices, maxActions: Number(campaignBudget), acknowledgeExecution: acknowledge })
      slices = []; acknowledge = false
    } catch (e: any) { error = e.message } finally { busy = false }
  }
  async function controlMulti(id: string, operation: 'resume' | 'pause' | 'stop') {
    busy = true; error = ''
    try { execution = await api.controlMultiGoalCampaign(id, operation) }
    catch (e: any) { error = e.message } finally { busy = false }
  }
  async function approve() {
    if (!preview?.plan) return
    busy = true; error = ''
    try {
      execution = await api.approveCampaign({ goalId, character, previewCapturedAtMillis: preview.plan.computedAtMillis,
        progressUnits: Number(units), maxActions: Number(budget), acknowledgeExecution: acknowledge,
        trainingRecipeCode: train ? trainingRecipe : null, maxTrainingCrafts: train ? Number(trainingBudget) : 0,
        helpers: helpers.map((h) => ({ ...h, quantity: Number(h.quantity), maxActions: Number(h.maxActions), stages: (h.stages ?? []).map((s) => ({ ...s, targetLevel: Number(s.targetLevel), maxAttempts: Number(s.maxAttempts) })) })), stages: stageRequests() })
      acknowledge = false
    } catch (e: any) { error = e.message } finally { busy = false }
  }
  async function control(id: string, operation: 'resume' | 'pause' | 'stop') {
    busy = true; error = ''
    try { execution = await api.controlCampaign(id, operation) }
    catch (e: any) { error = e.message } finally { busy = false }
  }
</script>

<section class="card">
  <h3>Bounded campaign execution · opt-in</h3>
  <p>Previewing is read-only. This separate control can create <strong>one paused objective task and up to two explicitly approved helper tasks</strong>. Only <strong>Resume</strong> authorizes real game actions.</p>
  <p class="muted">The selected specialist handles training and the achievement craft; optional helpers supply fixed material quotas first. Ordinary gathering, qualified crafting, walking-only routes, and related bank transfers only. No purchases, paid travel, gear changes, combat, events, offerings, recycling or deletion. Manual/event/raid work retains its existing priority.</p>
  {#if error}<p class="bad" role="alert">{error}</p>{/if}
  <button disabled={busy} onclick={refresh}>Refresh execution status</button>
  {#if !current && !activeCampaign}
    <div class="row">
      <label>Reviewed objective
        <select bind:value={goalId}><option value="">Choose a goal</option>{#each choices as g}<option value={g.id}>{g.achievementName} · {g.type} {g.target}</option>{/each}</select>
      </label>
      <label>Character
        <select bind:value={character}><option value="">Choose a character</option>{#each preview?.plan?.characters ?? [] as c}<option value={c.name}>{c.name}</option>{/each}</select>
      </label>
      <label>Progress units (1–25)<input type="number" min="1" max="25" bind:value={units} /></label>
      <label>All action attempts (1–200)<input type="number" min="1" max="200" bind:value={budget} /></label>
    </div>
    <h4>Prerequisite ladder · {character || 'selected character'}</h4>
    {#if ladder}
      <p>Preview suggests {ladder.stages.length} stage(s) for <strong>{ladder.character}</strong>:</p>
      <ol>
        {#each ladder.stages as s}<li>{s.kind === 'gather' ? 'Gather' : 'Craft'} <strong>{s.code}</strong> · {s.skill} {s.fromLevel} → {s.targetLevel} · up to {s.maxAttempts} attempts (estimate)</li>{/each}
      </ol>
      {#each ladder.suppliers ?? [] as sup}
        <p>Supplier <strong>{sup.character}</strong> trains, then deposits {sup.quantity} <strong>{sup.itemCode}</strong> · action cap {sup.maxActions} · {sup.reason}</p>
        <ol>{#each sup.stages as s}<li>{s.kind === 'gather' ? 'Gather' : 'Craft'} <strong>{s.code}</strong> · {s.skill} {s.fromLevel} → {s.targetLevel} · up to {s.maxAttempts} attempts (estimate)</li>{/each}</ol>
        <p class="muted">Qualified alternatives: {sup.candidates.map((c) => `${c.character} (${c.trainingLevels} training levels${c.idle ? ', free' : ', has queued work'})`).join(' · ')}</p>
      {/each}
      {#each ladder.notes as note}<p class="muted">{note}</p>{/each}
      {#if !ladder.complete}<p class="bad">This chain does not fit one slice as suggested; approve a partial ladder or adjust it.</p>{/if}
      <button disabled={busy} onclick={useSuggestedLadder}>Use suggested {ladder.suppliers?.length ? 'shared ' : ''}ladder (editable)</button>
    {:else if goalId}
      <p class="muted">No prerequisite training needed for this goal in the current preview.</p>
    {/if}
    {#each stages as s, i}
      <div class="row">
        <strong>{i + 1}.</strong>
        <label>Kind<select bind:value={s.kind}><option value="gather">Gather resource</option><option value="craft">Craft recipe</option></select></label>
        <label>{s.kind === 'gather' ? 'Resource code' : 'Recipe code'}<input bind:value={s.code} /></label>
        <label>Target level<input type="number" min="1" bind:value={s.targetLevel} /></label>
        <label>Attempt cap (1–100)<input type="number" min="1" max="100" bind:value={s.maxAttempts} /></label>
        <button onclick={() => { stages = stages.filter((_, n) => n !== i); acknowledge = false }}>Remove stage</button>
      </div>
    {/each}
    <button disabled={busy || stages.length >= 4} onclick={() => stages = [...stages, { kind: 'craft', code: '', targetLevel: 1, maxAttempts: 25 }]}>Add stage</button>
    <p class="muted">Stages run in order on {character || 'the selected character'} before root training and the achievement action: at most 4 stages (including root training), 3 per skill, each up to 10 levels and only within its recipe/resource XP window. A stage is finished when the official level reaches its target; stages already satisfied are skipped. Each attempt also consumes the overall action budget (stage + training caps: {stageCaps}/{budget}). Exhausting a cap, three attempts without XP, or a changed recipe stops the slice — it never switches recipes or characters on its own.</p>
    <label><input type="checkbox" bind:checked={train} /> Also authorize bounded specialist training to unlock this objective recipe</label>
    {#if train}
      <div class="row">
        <label>Reviewed training recipe code
          <input list="campaign-training-recipes" bind:value={trainingRecipe} placeholder="Recipe from reviewed training proposal" />
          <datalist id="campaign-training-recipes">{#each trainingChoices as r}<option value={r.code}>{r.skill} → {r.targetLevel}</option>{/each}</datalist>
        </label>
        <label>Training craft attempts (1–100)<input type="number" min="1" max="100" bind:value={trainingBudget} /></label>
      </div>
      <p class="muted">One already-unlocked recipe, in the objective's skill, up to ten levels toward its unlock. The equipment crafter role is enforced. Training crafts consume both this cap and the overall action budget. XP/levels are re-read after each action; estimates never authorize extra crafts. Use prerequisite stages above for intermediate, gathering or multi-recipe training.</p>
    {/if}
    <h4>Material helpers and suppliers · crafting objectives only</h4>
    <p class="muted">Up to two helpers, each a different character supplying a different missing input; quotas must match the bounded missing input bill (1–100 units). A supplier may run its own ladder (up to 4 stages, 3 per skill, non-equipment skills only) in parallel with the specialist, then gather or craft the quota and deposit it. The specialist finishes its own stages, then waits for all confirmed deliveries and rechecks actual stock. Choose any qualified character; the slice never reassigns work itself.</p>
    {#each helpers as h, i}
      {@const sup = supplierFor(h.itemCode)}
      <div class="row">
        <label>Helper character<select value={h.character} onchange={(e) => chooseSupplier(i, e.currentTarget.value)}><option value="">Choose helper</option>{#each sup ? sup.candidates.map((c) => c.character) : (preview?.plan?.characters ?? []).map((c) => c.name) as name}<option value={name}>{name}{sup && name === sup.character ? ' (suggested)' : ''}</option>{/each}</select></label>
        <label>Required input code<input bind:value={h.itemCode} placeholder="Missing material code" /></label>
        <label>Delivery quota<input type="number" min="1" max="100" bind:value={h.quantity} /></label>
        <label>Helper action cap<input type="number" min="1" max="200" bind:value={h.maxActions} /></label>
        <button onclick={() => helpers = helpers.filter((_, n) => n !== i)}>Remove helper</button>
      </div>
      {#each h.stages ?? [] as s, j}
        <div class="row">
          <span>{h.character || 'helper'} stage {j + 1}.</span>
          <label>Kind<select bind:value={s.kind}><option value="gather">Gather resource</option><option value="craft">Craft recipe</option></select></label>
          <label>{s.kind === 'gather' ? 'Resource code' : 'Recipe code'}<input bind:value={s.code} /></label>
          <label>Target level<input type="number" min="1" bind:value={s.targetLevel} /></label>
          <label>Attempt cap (1–100)<input type="number" min="1" max="100" bind:value={s.maxAttempts} /></label>
          <button onclick={() => { h.stages = (h.stages ?? []).filter((_, n) => n !== j); acknowledge = false }}>Remove stage</button>
        </div>
      {/each}
      <button disabled={busy || (h.stages ?? []).length >= 4} onclick={() => { h.stages = [...(h.stages ?? []), { kind: 'gather', code: '', targetLevel: 1, maxAttempts: 25 }]; acknowledge = false }}>Add {h.character || 'helper'} stage</button>
    {/each}
    <button disabled={helpers.length >= 2 || busy} onclick={() => helpers = [...helpers, { character: '', itemCode: '', quantity: 1, maxActions: 50, stages: [] }]}>Add explicitly approved helper</button>
    <p class={stageCaps + helperCaps > Number(budget) ? 'bad' : 'muted'}>Shared training caps: {character || 'specialist'} {stageCaps}{#each helpers as h} + {h.character || 'helper'} {(h.stages ?? []).reduce((n, s) => n + Number(s.maxAttempts), 0)}{/each} = {stageCaps + helperCaps} / {budget} slice actions.</p>
    <p class="muted">All helper moves, production and bank transfers consume the same overall action budget, not an additional allowance. Approval stays paused until every task link is saved. Inspect each helper and quota before Resume. Failure stops the slice; no automatic replacement or spending fallback.</p>
    <p class="muted">Refresh and review a preview less than two minutes old before approving. Moves and transfers also consume the action budget. Each craft produces its recipe yield, which may exceed the remaining slice units. Approval expires after six hours. Three consecutive attempts without observable progress stop the slice.</p>
    <label><input type="checkbox" bind:checked={acknowledge} /> I reviewed this goal, specialist, prerequisite stages, training and any helper quotas, and authorize creating these paused, bounded tasks. I understand Resume will perform game actions on every listed character.</label>
    <p><button disabled={busy || !acknowledge || !goalId || !character || (train && !trainingRecipe) || !preview?.config.enabled || preview.stale} onclick={approve}>Approve paused slice</button></p>
    <h4>Finite multi-goal campaign · 2–5 reviewed slices</h4>
    <p class="muted">Use the fields above for each objective, then add it here. One slice per goal; no replacement batches. The scheduler ranks unlocked work and fresh available materials, leaving related manual work alone. Helpers, training, moves and transfers all consume the single campaign cap. Any slice failure stops the whole campaign. No new goals, characters, recipes or spending authority are added.</p>
    <button disabled={busy || slices.length >= 5 || !goalId || !character || (train && !trainingRecipe) || slices.some((s) => s.goalId === goalId)} onclick={addSlice}>Add reviewed selection to campaign</button>
    {#each slices as s, i}
      <article>
        <strong>{s.character} · {choices.find((g) => g.id === s.goalId)?.target ?? s.goalId}</strong>
        <p>{s.progressUnits} progress units · cap {s.maxActions} actions · training {s.trainingRecipeCode ?? 'none'} ({s.maxTrainingCrafts} crafts)</p>
        {#each s.stages ?? [] as st, n}<p>Stage {n + 1}: {st.kind} {st.code} → level {st.targetLevel} · cap {st.maxAttempts}</p>{/each}
        {#each s.helpers ?? [] as h}<p>{h.character}: deliver {h.quantity} {h.itemCode} · cap {h.maxActions}</p>{/each}
        <p class="muted">Reviewed snapshot: {date(s.previewCapturedAtMillis)}. Must still be less than two minutes old at approval; remove and re-add after refreshing.</p>
        <button onclick={() => { slices = slices.filter((_, n) => n !== i); acknowledge = false }}>Remove selection</button>
      </article>
    {/each}
    <label>Whole-campaign action cap (1–1000)<input type="number" min="1" max="1000" bind:value={campaignBudget} /></label>
    <p class="muted">This cap is not replenished between slices and cannot exceed their combined caps. Every slice retains its own stricter cap, fixed target and approved crew. All expire together six hours after approval. Re-check the acknowledgement above after adding selections; it covers every listed slice.</p>
    <button disabled={busy || !acknowledge || slices.length < 2 || !preview?.config.enabled || preview.stale} onclick={approveMulti}>Approve listed campaign, paused</button>
  {/if}
  {#each [...(execution?.campaigns ?? [])].reverse() as campaign (campaign.id)}
    <article>
      <strong>Multi-goal campaign · {campaign.status.toLowerCase()} · {campaign.runIds.length} fixed slices</strong>
      <p>{campaign.message}</p>
      <p class="muted">Shared attempts {campaign.actionAttempts}/{campaign.maxActions} · expires {date(campaign.expiresAtMillis)} · existing-work waits {campaign.waitingChecks}/12. Slice details and exact authority below.</p>
      {#if campaign.status === 'PAUSED' || campaign.status === 'RUNNING'}
        {#if campaign.status === 'PAUSED'}<button disabled={busy} onclick={() => controlMulti(campaign.id, 'resume')}>Resume campaign — real execution</button>
        {:else}<button disabled={busy} onclick={() => controlMulti(campaign.id, 'pause')}>Pause whole campaign</button>{/if}
        <button disabled={busy} onclick={() => controlMulti(campaign.id, 'stop')}>Stop whole campaign</button>
      {/if}
    </article>
  {/each}
  {#each [...(execution?.runs ?? [])].reverse() as run (run.id)}
    <article>
      <strong>{run.character} · {run.objectiveType} {run.target} · {run.status.toLowerCase()}</strong>
      <p>{run.message}</p>
      <p class="muted">Official progress last read: {run.lastProgress ?? run.baselineProgress} → slice target {run.targetProgress}. Attempts {run.actionAttempts}/{run.maxActions} · task {run.taskId ? `#${run.taskId}` : run.campaignId ? 'not started — frozen campaign intent' : 'not linked (stop and reapprove)'} · expires {date(run.expiresAtMillis)}</p>
      <p>Stage: {(run.phase ?? 'SOURCING').toLowerCase()}</p>
      {#if run.stages?.length}
        <ol>
          {#each run.stages as s (s.id)}
            <li><strong>{stageState(run, s)}</strong> · {s.kind} {s.code} · {s.skill} {s.baselineLevel} → {s.targetLevel} · official level {s.lastLevel ?? 'not read'}, XP {s.lastXp ?? 'not read'} · attempts {s.attempts}/{s.maxAttempts}{s.noXpObservations ? ` · ${s.noXpObservations}/3 attempts without XP` : ''}</li>
          {/each}
        </ol>
      {/if}
      {#if run.training}
        <p>Approved training: <strong>{run.training.recipeCode}</strong> · {run.training.skill} {run.training.baselineLevel} → {run.training.targetLevel} · crafts {run.training.craftAttempts}/{run.training.maxCrafts}. Last official level {run.training.lastLevel ?? 'not read'}, XP {run.training.lastXp ?? 'not read'}.</p>
      {/if}
      <p class="muted">Remaining bank-backed material intent: {stock(run.materialCommitments ?? {})}. Remaining leaf shortages: {stock(run.materialShortages ?? {})}. This is a conservative maximum-batch bill, not promised output. Active claims are released on pause/preemption/stop; fresh stock must be re-acquired on resume.</p>
      {#each run.helpers ?? [] as h (h.id)}
        <p><strong>{h.character} → {h.itemCode}</strong> · {h.status.toLowerCase()} · confirmed deposits {h.deliveredUnits}/{h.quantity} · actions {h.actionAttempts}/{h.maxActions} (shared total above) · task {h.taskId ? `#${h.taskId}` : run.campaignId ? 'not started — frozen campaign intent' : 'unlinked — stop and review'}{h.pendingDelivery ? ' · deposit receipt awaiting reconciliation' : ''}</p>
        <p class="muted">Helper material intent: {stock(h.materialCommitments)}. Shortages: {stock(h.materialShortages)}. Existing output in the helper's starting inventory is not donated; only newly produced surplus is delivered.</p>
        {#if h.stages?.length}
          <ol>
            {#each h.stages as s (s.id)}
              {@const first = h.stages.find((x) => x.lastLevel == null || x.lastLevel < x.targetLevel)}
              <li><strong>{s.lastLevel != null && s.lastLevel >= s.targetLevel ? (s.attempts === 0 ? 'skipped — already satisfied' : 'done') : first?.id === s.id ? 'active' : 'waiting'}</strong> · {s.kind} {s.code} · {s.skill} {s.baselineLevel} → {s.targetLevel} · official level {s.lastLevel ?? 'not read'}, XP {s.lastXp ?? 'not read'} · attempts {s.attempts}/{s.maxAttempts}{s.noXpObservations ? ` · ${s.noXpObservations}/3 attempts without XP` : ''}</li>
            {/each}
          </ol>
        {/if}
      {/each}
      {#if !run.campaignId && (run.status === 'PAUSED' || run.status === 'RUNNING')}
        <div class="row">
          {#if run.status === 'PAUSED'}<button disabled={busy} onclick={() => control(run.id, 'resume')}>Resume real execution</button>
          {:else}<button disabled={busy} onclick={() => control(run.id, 'pause')}>Pause campaign</button>{/if}
          <button disabled={busy} onclick={() => control(run.id, 'stop')}>Stop this slice</button>
        </div>
        <p class="muted">Pause takes effect before the next action authorization; an in-flight authorized action may finish. Paused work releases the character to other tasks. Running approvals resume after restart with their remaining durable budget. Stopping never cancels manual tasks.</p>
      {/if}
    </article>
  {/each}
</section>

<style>
  .row { display: flex; flex-wrap: wrap; gap: 12px; margin: 14px 0; align-items: end; }
  .row label { display: flex; flex-direction: column; gap: 5px; }
  select { max-width: 430px; }
  input[type='number'] { width: 100px; }
  article { border-top: 1px solid var(--border); padding: 14px 0; }
</style>

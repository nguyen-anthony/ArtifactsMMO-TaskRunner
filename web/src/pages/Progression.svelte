<script lang="ts">
  import { api } from '../lib/api'
  import { ago } from '../lib/format'
  import ProgressionMaterials from '../components/ProgressionMaterials.svelte'
  import ProgressionSettings from '../components/ProgressionSettings.svelte'
  import PlanReview from '../components/PlanReview.svelte'
  import CampaignStatus from '../components/CampaignStatus.svelte'
  import type { CampaignExecutionState, CampaignStartRequest, ProgressionGoal, ProgressionState } from '../lib/types'

  let progression = $state<ProgressionState | null>(null)
  let execution = $state<CampaignExecutionState | null>(null)
  let roster = $state<string[]>([])
  let showSettings = $state(false)
  let reviewing = $state<ProgressionGoal | null>(null)
  let tray = $state<CampaignStartRequest[]>([])
  let trayBudget = $state(0)
  let trayConfirm = $state(false)
  let open = $state<Record<string, boolean>>({ ready: true, training: true })
  let search = $state('')
  let busy = $state(false)
  let error = $state('')
  const skills = ['combat', 'mining', 'woodcutting', 'fishing', 'alchemy', 'cooking', 'weaponcrafting', 'gearcrafting', 'jewelrycrafting']
  const plan = $derived(progression?.plan)

  type Group = 'ready' | 'training' | 'waiting' | 'unsupported' | 'done'
  const GROUPS: { key: Group; title: string; hint: string }[] = [
    { key: 'ready', title: 'Ready', hint: 'Can run now.' },
    { key: 'training', title: 'Needs training', hint: 'A plan levels the right characters first.' },
    { key: 'waiting', title: 'Waiting or blocked', hint: 'Other tasks, events or missing materials are in the way.' },
    { key: 'unsupported', title: 'Not automatable yet', hint: 'Bosses, raids, tasks, buying and other kinds are not supported yet.' },
    { key: 'done', title: 'Done', hint: '' },
  ]
  const trains = (g: ProgressionGoal) => !!g.ladder && (g.ladder.stages.length > 0 || (g.ladder.suppliers ?? []).some((s) => s.stages.length > 0))
  function group(g: ProgressionGoal): Group {
    if (g.status === 'COMPLETE') return 'done'
    if (!['gathering', 'crafting', 'combat_kill', 'combat_drop'].includes(g.type) || !g.target) return 'unsupported'
    if (g.existingTaskIds.length || g.status === 'WAITING_WORK' || g.status === 'WAITING_EVENT') return 'waiting'
    if (trains(g)) return 'training'
    if (g.status === 'PROPOSED') return 'ready'
    return 'waiting'
  }
  const filtered = $derived((plan?.goals ?? []).filter((g) =>
    `${g.achievementName} ${g.type} ${g.target ?? ''}`.toLowerCase().includes(search.toLowerCase())))
  const grouped = $derived(Object.fromEntries(GROUPS.map(({ key }) => [key, filtered.filter((g) => group(g) === key)])) as Record<Group, ProgressionGoal[]>)
  const busyPlan = $derived(!!execution && (execution.runs.some((r) => r.status === 'RUNNING' || r.status === 'PAUSED') ||
    execution.campaigns.some((c) => c.status === 'RUNNING' || c.status === 'PAUSED')))
  const automation = $derived(!execution ? '' : execution.runs.some((r) => r.status === 'RUNNING') || execution.campaigns.some((c) => c.status === 'RUNNING')
    ? 'Running' : busyPlan ? 'Paused — waiting for you to resume' : 'Idle')
  const trainingSummary = (g: ProgressionGoal) => {
    const lanes = [{ c: g.ladder?.character, s: g.ladder?.stages ?? [] }, ...(g.ladder?.suppliers ?? []).map((s) => ({ c: s.character, s: s.stages }))]
    return lanes.filter((l) => l.s.length).map((l) => {
      const bySkill = new Map<string, number>()
      l.s.forEach((s) => bySkill.set(s.skill, (bySkill.get(s.skill) ?? 0) + s.targetLevel - s.fromLevel))
      return `${l.c} ${[...bySkill].map(([k, n]) => `${k} +${n}`).join(', ')}`
    }).join(' · ')
  }
  const why = (g: ProgressionGoal) => group(g) === 'waiting'
    ? (g.existingTaskIds.length ? `Waiting on task ${g.existingTaskIds.map((id) => `#${id}`).join(', ')}` : g.detail) : g.detail

  async function load() {
    try {
      const [p, e] = await Promise.all([api.progression(), api.campaignExecution()])
      progression = p; execution = e
      if (p.plan) roster = p.plan.characters.map((c) => c.name)
    } catch (e: any) { error = e.message }
  }
  load()
  api.characterProfiles().then((profiles) => { if (!roster.length) roster = profiles.map((p) => p.name) }).catch(() => {})

  async function refresh() {
    busy = true; error = ''
    try {
      progression = await api.refreshProgression()
      if (reviewing) reviewing = progression.plan?.goals.find((g) => g.id === reviewing!.id) ?? null
    } catch (e: any) { error = e.message } finally { busy = false }
  }
  function addToTray(r: CampaignStartRequest) {
    tray = [...tray, r]
    trayBudget = Math.min(1000, tray.reduce((n, s) => n + s.maxActions, 0))
    trayConfirm = false
    reviewing = null
  }
  async function approveTray() {
    busy = true; error = ''
    try {
      execution = await api.approveMultiGoalCampaign({ slices: tray, maxActions: Number(trayBudget), acknowledgeExecution: true })
      tray = []; trayConfirm = false
    } catch (e: any) { error = e.message } finally { busy = false }
  }
  const goalName = (id: string) => plan?.goals.find((g) => g.id === id)?.target ?? id
</script>

<div class="title">
  <h2>Progression</h2>
  <button onclick={() => (showSettings = !showSettings)}>{showSettings ? 'Back to goals' : 'Settings'}</button>
</div>
{#if error}<p class="bad" role="alert">{error}</p>{/if}
{#if progression?.lastError}<p class="bad" role="alert">{progression.lastError}</p>{/if}

{#if !progression}
  <p class="muted">Loading…</p>
{:else if showSettings || !progression.config.enabled}
  {#if !progression.config.enabled && !showSettings}<p>Pick your roles and turn on planning to get started.</p>{/if}
  <ProgressionSettings state={progression} {roster} onSaved={(s) => { progression = s; showSettings = false }} />
{:else}
  <section class="card summary">
    {#if plan}
      <div class="row">
        <strong class="big">Season {plan.seasonNumber} · {plan.points} / {plan.totalPoints} points</strong>
        <span>{plan.completedAchievements} / {plan.totalAchievements} achievements</span>
      </div>
      <p>Automation: <strong>{automation}</strong></p>
      <p class="muted">{grouped.ready.length} ready · {grouped.training.length} need training · {grouped.waiting.length} waiting · {grouped.unsupported.length} not automatable yet
        · data from {ago(plan.computedAtMillis)} <button disabled={busy} onclick={refresh}>Refresh</button></p>
      {#if progression.stale}<p class="bad">This data is out of date. Refresh before planning.</p>{/if}
    {:else}
      <p class="muted">No account data yet. <button disabled={busy} onclick={refresh}>Read my account</button></p>
    {/if}
    {#if execution}<CampaignStatus {execution} onChange={(s) => (execution = s)} />{/if}
  </section>

  {#if reviewing && progression}
    {#key reviewing.id}
    <PlanReview goal={reviewing} preview={progression} inCampaign={tray.some((s) => s.goalId === reviewing?.id)}
      onApproved={(s) => { execution = s; reviewing = null }} onAdd={addToTray} onRefresh={refresh} onClose={() => (reviewing = null)} />
    {/key}
  {/if}

  {#if tray.length}
    <section class="card">
      <h3>Campaign · {tray.length} goal{tray.length === 1 ? '' : 's'}</h3>
      <ul>{#each tray as s, i}<li>{goalName(s.goalId)} by {[s.character, ...(s.helpers ?? []).map((h) => h.character)].join(' + ')} · up to {s.maxActions} actions
        <button onclick={() => { tray = tray.filter((_, n) => n !== i); trayConfirm = false }}>Remove</button></li>{/each}</ul>
      {#if tray.length < 2}<p class="muted">Add at least one more goal to run them as a campaign.</p>
      {:else}
        <label>Total action limit <input type="number" min="1" max="1000" bind:value={trayBudget} /></label>
        <p class="muted">Goals run one at a time, best-prepared first. If one stops, the campaign stops.</p>
        <label><input type="checkbox" bind:checked={trayConfirm} /> Run these {tray.length} plans</label>
        <button disabled={busy || !trayConfirm || busyPlan} onclick={approveTray}>Approve campaign (starts paused)</button>
        {#if busyPlan}<p class="muted">Finish or stop the current plan first.</p>{/if}
      {/if}
    </section>
  {/if}

  {#if plan}
    <section class="card">
      <input type="search" bind:value={search} placeholder="Search goals" />
      {#each GROUPS as { key, title, hint }}
        {#if grouped[key].length}
          <details open={open[key]} ontoggle={(e) => (open[key] = e.currentTarget.open)}>
            <summary><strong>{title}</strong> ({grouped[key].length}) <span class="muted">{hint}</span></summary>
            {#each grouped[key] as g (g.id)}
              <div class="goal">
                <div class="what">
                  <strong>{g.achievementName}</strong>
                  <span class="muted">{g.type} {g.target ?? ''} · {g.progress ?? '?'} / {g.total} · {g.points} pts</span>
                  {#if key === 'training'}<div class="muted">Train: {trainingSummary(g)}</div>
                  {:else if key === 'waiting' || key === 'unsupported'}<div class="muted">{why(g)}</div>{/if}
                  {#if g.materials.length || g.dependencies.length}
                    <details class="more"><summary>Details</summary>
                      {#if g.materials.length}<ProgressionMaterials materials={g.materials} />{/if}
                      <ul>{#each g.dependencies as d}<li>{d.action.replaceAll('_', ' ')} {d.code}{d.quantity != null ? ` × ${d.quantity}` : ''}{d.targetLevel != null ? ` · ${d.skill} ${d.targetLevel}` : ''}</li>{/each}</ul>
                    </details>
                  {/if}
                </div>
                {#if key === 'ready' || key === 'training'}
                  <button onclick={() => (reviewing = g)}>Plan it</button>
                {/if}
              </div>
            {/each}
          </details>
        {/if}
      {/each}
    </section>

    <details class="card">
      <summary><strong>Account snapshot</strong> <span class="muted">levels, queued tasks, events, offerings</span></summary>
      <div class="scroll"><table>
        <thead><tr><th>Character</th>{#each skills as s}<th>{s}</th>{/each}<th>Doing</th></tr></thead>
        <tbody>{#each plan.characters as c}<tr><td>{c.name}</td>{#each skills as s}<td>{c.levels[s] ?? '—'}</td>{/each}<td>{c.currentTaskType ?? 'Idle'}</td></tr>{/each}</tbody>
      </table></div>
      <p>Queued tasks: {plan.existingWork.length ? plan.existingWork.map((t) => `#${t.taskId} ${t.type}${t.character ? ` (${t.character})` : ''}`).join(' · ') : 'none'}</p>
      {#if plan.activeEvents.length}<p>Events: {plan.activeEvents.map((e) => e.name).join(' · ')}</p>{/if}
      {#if plan.offerings.length}<p>Offering candidates: {plan.offerings.map((o) => `${o.character} ${o.category}`).join(' · ')}</p>{/if}
      <p class="muted">Bank {plan.bankUsedSlots}/{plan.bankSlots} slots · {plan.bankGold.toLocaleString()} gold · game {plan.gameVersion}</p>
      {#if plan.warnings.length}<details><summary>Notes</summary><ul>{#each plan.warnings as w}<li>{w}</li>{/each}</ul></details>{/if}
    </details>
  {/if}
{/if}

<style>
  .title { display: flex; justify-content: space-between; align-items: center; }
  .card { margin-bottom: 16px; }
  .row { display: flex; flex-wrap: wrap; gap: 16px; align-items: baseline; }
  .big { font-size: 1.2em; }
  .goal { display: flex; justify-content: space-between; gap: 12px; padding: 8px 0; border-top: 1px solid var(--border); }
  .what { display: flex; flex-direction: column; gap: 2px; }
  .more summary, summary { cursor: pointer; }
  details > summary { padding: 6px 0; }
  .scroll { overflow-x: auto; }
  input[type='search'] { width: 100%; max-width: 360px; margin-bottom: 8px; }
  input[type='number'] { width: 90px; }
</style>

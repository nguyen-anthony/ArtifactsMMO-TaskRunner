<!--
  The task queue under the character cards: "Up next" (unfinished) and "History" tabs, a shared
  character filter, and rows that expand in place to edit priority / stop condition and show history.
  Boss-group slots are shown as one row.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { live } from '../lib/live.svelte'
  import { describeSpec, ago, time } from '../lib/format'
  import { SKILLS, type QueuedTask, type StopCondition, type TaskEvent } from '../lib/types'

  let { filter = $bindable(null), characters = [], now = Date.now() }: {
    filter?: string | null; characters?: string[]; now?: number
  } = $props()

  const LIVE = 'status=pending,claimed,running,suspended'
  let tab = $state<'next' | 'history'>('next')
  let historyLimit = $state(50)
  let tasks = $state<QueuedTask[]>([])
  let error = $state('')

  $effect(() => {
    live.taskTick
    const q = tab === 'next' ? LIVE : `status=completed,failed,cancelled&limit=${historyLimit}`
    api.tasks(q).then((t) => (tasks = t)).catch((e) => (error = e.message))
  })

  /** One row per task, or per group (its slots merged). */
  type Row = { key: string; lead: QueuedTask; members: QueuedTask[] }
  const rows = $derived.by((): Row[] => {
    const groups = new Map<number, QueuedTask[]>()
    const out: Row[] = []
    for (const t of tasks) {
      if (t.groupId == null) { out.push({ key: `t${t.id}`, lead: t, members: [t] }); continue }
      const g = groups.get(t.groupId)
      if (g) g.push(t)
      else { const list = [t]; groups.set(t.groupId, list); out.push({ key: `g${t.groupId}`, lead: t, members: list }) }
    }
    for (const r of out) if (r.members.length > 1) r.lead = r.members.find((m) => m.groupRole === 'initiator') ?? r.members[0]
    const shown = filter ? out.filter((r) => r.members.some((m) => who(m) === filter)) : out
    return tab === 'next'
      ? shown.sort((a, b) => rank(a.lead) - rank(b.lead) || b.lead.priority - a.lead.priority || a.lead.createdAtMillis - b.lead.createdAtMillis)
      : shown.sort((a, b) => b.lead.updatedAtMillis - a.lead.updatedAtMillis)
  })
  const rank = (t: QueuedTask) => (t.status === 'running' || t.status === 'claimed' ? 0 : 1)
  const who = (t: QueuedTask) => t.claimedBy ?? t.assignedCharacter ?? null
  const whoLabel = (r: Row) => r.members.length > 1
    ? `${who(r.lead) ?? 'any'} + ${r.members.length - 1}`
    : who(r.lead) ?? 'anyone'
  const finished = (t: QueuedTask) => ['completed', 'failed', 'cancelled'].includes(t.status)

  // ── Expanded row ──
  let open = $state<string | null>(null)
  let events = $state<TaskEvent[]>([])
  let editPriority = $state(50)
  let stopKind = $state<'none' | 'count' | 'skill_level' | 'until'>('none')
  let stopCount = $state(100)
  let stopSkill = $state('mining')
  let stopLevel = $state(10)
  let stopMinutes = $state(60)
  let saving = $state(false)
  let editMsg = $state('')

  async function toggle(r: Row) {
    if (open === r.key) { open = null; return }
    open = r.key
    editMsg = ''
    const t = r.lead
    editPriority = t.priority
    const s = t.stopCondition
    stopKind = s?.kind ?? 'none'
    if (s?.kind === 'count') stopCount = s.target
    if (s?.kind === 'skill_level') { stopSkill = s.skill; stopLevel = s.level }
    if (s?.kind === 'until') stopMinutes = Math.max(1, Math.round((s.epochMillis - Date.now()) / 60_000))
    events = []
    events = await api.taskEvents(t.id).catch(() => [])
  }

  const PRIMARY: Record<string, keyof NonNullable<QueuedTask['checkpoint']> & string> = {
    gather: 'gathers', event_gather: 'gathers', fight: 'fightsWon', event_fight: 'fightsWon', boss_fight: 'fightsWon',
    craft: 'crafted', task_master: 'tasksCompleted', daily_offering: 'tasksCompleted',
  }
  const UNIT: Record<string, string> = { gathers: 'gathers', fightsWon: 'wins', crafted: 'crafts', tasksCompleted: 'tasks' }
  function progressOf(t: QueuedTask): number | null {
    const key = PRIMARY[t.type]
    const v = key ? (live.workers[who(t) ?? '']?.taskId === t.id ? live.workers[who(t)!]?.progress?.[key as 'gathers'] : t.checkpoint?.[key]) : null
    return typeof v === 'number' ? v : null
  }
  function stopLabel(t: QueuedTask): string {
    const s = t.stopCondition
    if (!s) return 'until cancelled'
    if (s.kind === 'count') {
      const p = progressOf(t)
      const unit = UNIT[PRIMARY[t.type] ?? ''] ?? ''
      return `${p ?? 0} / ${s.target.toLocaleString()} ${unit}`.trim()
    }
    if (s.kind === 'skill_level') return `until ${s.skill} ${s.level}`
    return `until ${time(s.epochMillis)}`
  }

  function newStop(): StopCondition | null {
    switch (stopKind) {
      case 'count': return { kind: 'count', target: Math.floor(stopCount) }
      case 'skill_level': return { kind: 'skill_level', skill: stopSkill, level: Math.floor(stopLevel) }
      case 'until': return { kind: 'until', epochMillis: Date.now() + Math.floor(stopMinutes) * 60_000 }
      default: return null
    }
  }
  const lowersBelowProgress = (t: QueuedTask) => {
    const p = progressOf(t)
    return stopKind === 'count' && p != null && stopCount <= p
  }

  async function save(t: QueuedTask) {
    saving = true; editMsg = ''
    try {
      const stop = newStop()
      await api.editTask(t.id, {
        priority: Math.floor(editPriority),
        ...(stop ? { stopCondition: stop } : t.stopCondition ? { clearStopCondition: true } : {}),
      })
      editMsg = 'Saved.'
      events = await api.taskEvents(t.id).catch(() => events)
    } catch (e: any) { editMsg = e.message } finally { saving = false }
  }
  async function bump(t: QueuedTask, by: number) {
    try { await api.editTask(t.id, { priority: Math.max(0, Math.min(100, t.priority + by)) }) } catch (e: any) { error = e.message }
  }
</script>

<div class="panel queue">
  <div class="head">
    <div class="tabs" role="tablist">
      <button role="tab" aria-selected={tab === 'next'} class:active={tab === 'next'} onclick={() => { tab = 'next'; open = null }}>Up next</button>
      <button role="tab" aria-selected={tab === 'history'} class:active={tab === 'history'} onclick={() => { tab = 'history'; open = null }}>History</button>
    </div>
    <div class="chips">
      <button class:active={filter === null} onclick={() => (filter = null)}>All</button>
      {#each characters as c (c)}<button class:active={filter === c} onclick={() => (filter = filter === c ? null : c)}>{c}</button>{/each}
    </div>
  </div>
  {#if error}<p class="error">{error}</p>{/if}

  <div class="rows">
    {#each rows as r (r.key)}
      {@const t = r.lead}
      <div class="row-item" class:open={open === r.key}>
        <div class="line" role="button" tabindex="0" onclick={() => toggle(r)} onkeydown={(e) => e.key === 'Enter' && toggle(r)}>
          <span class="status {t.status}" title={t.status}></span>
          <span class="what">{describeSpec(t.spec)}{#if t.lastError}<span class="error small"> · {t.lastError}</span>{/if}</span>
          <span class="who">{whoLabel(r)}</span>
          <span class="muted stop">{stopLabel(t)}</span>
          {#if !finished(t)}
            <span class="prio" title="Priority (higher runs first)">
              <button class="tiny" title="Lower priority" onclick={(e) => { e.stopPropagation(); bump(t, -10) }}>↓</button>
              {t.priority}
              <button class="tiny" title="Raise priority" onclick={(e) => { e.stopPropagation(); bump(t, 10) }}>↑</button>
            </span>
          {:else}
            <span class="badge {t.status}">{t.status}</span>
          {/if}
          <span class="muted age">{ago(t.updatedAtMillis, now)}</span>
          {#if !finished(t)}
            <button class="danger small-btn" onclick={(e) => { e.stopPropagation(); api.cancelTask(t.id) }}>Cancel</button>
          {/if}
        </div>

        {#if open === r.key}
          <div class="details">
            {#if r.members.length > 1}
              <div class="muted">Group: {r.members.map((m) => `${who(m) ?? 'any'} (${m.groupRole}, ${m.status})`).join(' · ')}</div>
            {/if}
            {#if !finished(t)}
              <div class="row edit">
                <label>Priority <input type="number" min="0" max="100" bind:value={editPriority} style="width:70px" /></label>
                <label>Stop when
                  <select bind:value={stopKind}>
                    <option value="none">Never (until cancelled)</option>
                    <option value="count">After N {UNIT[PRIMARY[t.type] ?? ''] ?? 'actions'}</option>
                    <option value="skill_level">Skill reaches level</option>
                    <option value="until">After N minutes from now</option>
                  </select>
                </label>
                {#if stopKind === 'count'}<label>N <input type="number" min="1" bind:value={stopCount} style="width:100px" /></label>{/if}
                {#if stopKind === 'skill_level'}
                  <label>Skill <select bind:value={stopSkill}><option>combat</option>{#each SKILLS as s}<option>{s}</option>{/each}</select></label>
                  <label>Level <input type="number" min="1" max="50" bind:value={stopLevel} style="width:70px" /></label>
                {/if}
                {#if stopKind === 'until'}<label>Minutes <input type="number" min="1" bind:value={stopMinutes} style="width:90px" /></label>{/if}
                <button class="primary" disabled={saving} onclick={() => save(t)}>Save</button>
                {#if editMsg}<span class="muted">{editMsg}</span>{/if}
              </div>
              {#if lowersBelowProgress(t)}<div class="warn small">That's at or below current progress ({progressOf(t)}): the task will finish right away.</div>{/if}
              {#if r.members.length > 1}<div class="muted small">Changes apply to the whole group.</div>{/if}
            {/if}
            <div class="history">
              {#each events as ev (ev.id)}
                <div class="log"><span class="muted">{time(ev.createdAtMillis)}</span> {ev.kind} {ev.character ?? ''} {ev.message ?? ''}</div>
              {:else}<div class="muted small">No history yet.</div>{/each}
            </div>
            <details><summary class="muted small">Technical details</summary>
              <pre class="log">{JSON.stringify({ id: t.id, source: t.source, spec: t.spec, stop: t.stopCondition, requirements: t.requirements, checkpoint: t.checkpoint }, null, 2)}</pre>
            </details>
          </div>
        {/if}
      </div>
    {:else}
      <p class="muted">{tab === 'next' ? 'Nothing queued.' : 'No finished tasks.'}</p>
    {/each}
  </div>
  {#if tab === 'history' && tasks.length >= historyLimit}
    <button onclick={() => (historyLimit += 50)}>Load more</button>
  {/if}
</div>

<style>
  .queue { display: flex; flex-direction: column; gap: 8px; }
  .head { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; }
  .tabs { display: flex; gap: 4px; }
  .tabs button { border: none; border-bottom: 2px solid transparent; border-radius: 0; background: none; font-weight: 500; }
  .tabs button.active { border-bottom-color: var(--accent); color: var(--accent); }
  .chips { display: flex; gap: 4px; flex-wrap: wrap; }
  .chips button { border-radius: 14px; padding: 3px 10px; font-size: 13px; }
  .chips button.active { border-color: var(--accent); color: var(--accent); }
  .rows { display: flex; flex-direction: column; }
  .row-item { border-bottom: 1px solid var(--border); }
  .row-item.open { background: rgba(255, 255, 255, .02); }
  .line {
    display: grid; grid-template-columns: 12px minmax(0, 1fr) 110px 150px 90px 70px 70px; gap: 10px;
    align-items: center; padding: 6px 4px; cursor: pointer;
  }
  .line:hover { background: rgba(255, 255, 255, .03); }
  .what { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .status { width: 9px; height: 9px; border-radius: 50%; background: var(--muted); }
  .status.running, .status.claimed { background: var(--ok); }
  .status.suspended { background: var(--warn); }
  .status.failed, .status.cancelled { background: var(--bad); }
  .status.completed { background: var(--accent); }
  .prio { display: flex; align-items: center; gap: 4px; }
  .tiny { padding: 0 5px; font-size: 11px; }
  .small-btn { padding: 2px 8px; font-size: 12px; }
  .details { padding: 4px 4px 12px 26px; display: flex; flex-direction: column; gap: 8px; }
  .edit { align-items: end; }
  .history { max-height: 220px; overflow-y: auto; }
  .small { font-size: 12px; }
  .warn { color: var(--warn); }
  @media (max-width: 900px) {
    .line { grid-template-columns: 12px minmax(0, 1fr) 90px 80px 60px; }
    .stop, .age { display: none; }
  }
</style>

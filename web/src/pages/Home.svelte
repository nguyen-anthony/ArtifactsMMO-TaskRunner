<!--
  Home: one card per character (live status from the SSE stream, likely next work, a ⋯ menu for
  enable / default task / new task), the task queue underneath, and the New task drawer.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { live } from '../lib/live.svelte'
  import { ago, describeSpec } from '../lib/format'
  import CharacterDrawer from '../components/CharacterDrawer.svelte'
  import RateUsage from '../components/RateUsage.svelte'
  import QueuePanel from '../components/QueuePanel.svelte'
  import NewTaskDrawer from '../components/NewTaskDrawer.svelte'
  import type { CharacterDto, CharacterProfile, NextWork } from '../lib/types'

  let { openNew = false }: { openNew?: boolean } = $props()

  let characters = $state<CharacterDto[]>([])
  let error = $state('')
  let message = $state('')

  // Full game state for the stats drawer: all characters in one call on load, then a single
  // character refresh each time its card is opened (keeps API usage low).
  let profiles = $state<Record<string, CharacterProfile>>({})
  let selected = $state<string | null>(null)
  let drawerLoading = $state(false)
  let drawerError = $state('')
  api.characterProfiles()
    .then((ps) => (profiles = Object.fromEntries(ps.map((p) => [p.name, p]))))
    .catch(() => {})

  async function open(name: string) {
    selected = name
    drawerError = ''
    drawerLoading = true
    try { profiles[name] = await api.characterDetails(name) }
    catch (e: any) { drawerError = e.message }
    finally { drawerLoading = false }
  }

  const loadCharacters = () => api.characters().then((cs) => {
    characters = cs
    // Seed statuses for characters the stream hasn't reported yet.
    for (const c of cs) if (c.status && !live.workers[c.name]) live.workers[c.name] = c.status
  }).catch((e) => (error = e.message))
  loadCharacters()

  // Likely next work per character, refreshed whenever the queue changes.
  let next = $state<Record<string, NextWork>>({})
  $effect(() => { live.taskTick; api.characterNext().then((n) => (next = n)).catch(() => {}) })

  // Re-render "x seconds ago" labels every few seconds.
  let now = $state(Date.now())
  $effect(() => {
    const t = setInterval(() => (now = Date.now()), 5000)
    return () => clearInterval(t)
  })

  // ── Queue filter (shared with the cards) and menus ──
  let queueFilter = $state<string | null>(null)
  let menu = $state<string | null>(null)

  // ── New task drawer ──
  // svelte-ignore state_referenced_locally
  let newTask = $state<{ character: string; filler: CharacterDto | null } | null>(openNew ? { character: '', filler: null } : null)
  function closeNewTask() {
    newTask = null
    if (location.hash.startsWith('#/new')) history.replaceState(null, '', '#/home')
    loadCharacters()
  }

  async function setEnabled(c: CharacterDto, enabled: boolean) {
    menu = null
    try { await api.saveSettings(c.name, { ...c.settings, enabled }); await loadCharacters() } catch (e: any) { error = e.message }
  }
  async function clearFiller(c: CharacterDto) {
    menu = null
    if (!confirm(`Clear ${c.name}'s default task?`)) return
    try { await api.saveSettings(c.name, { ...c.settings, filler: null }); await loadCharacters() } catch (e: any) { error = e.message }
  }

  const counters = (p: NonNullable<CharacterDto['status']>['progress']) => [
    ['G', p.gathers, 'gathers'], ['W', p.fightsWon, 'fights won'], ['L', p.fightsLost, 'fights lost'],
    ['C', p.crafted, 'crafted'], ['B', p.bankTrips, 'bank trips'],
  ] as const

  function nextLabel(name: string): string {
    const n = next[name]
    if (!n) return ''
    if (n.disabled) return 'Disabled'
    if (n.task) return describeSpec(n.task.spec)
    if (n.filler) return `Default: ${describeSpec(n.filler)}`
    return '—'
  }
</script>

<svelte:window onclick={() => (menu = null)} />

<div class="top">
  <h2>Home</h2>
  <div class="actions">
    {#if message}<span class="muted">{message}</span>{/if}
    <RateUsage compact />
    <button class="primary" onclick={() => (newTask = { character: '', filler: null })}>+ New task</button>
  </div>
</div>
{#if error}<p class="error">{error}</p>{/if}

<div class="cards">
  {#each characters as c (c.name)}
    {@const s = live.workers[c.name]}
    {@const disabled = !c.settings.enabled}
    <div class="panel card" class:disabled class:filtered={queueFilter === c.name} role="button" tabindex="0" title="Show stats"
         onclick={() => open(c.name)} onkeydown={(e) => e.key === 'Enter' && open(c.name)}>
      <div class="head">
        <button class="name" title="Show {c.name}'s queue" onclick={(e) => { e.stopPropagation(); queueFilter = queueFilter === c.name ? null : c.name }}>{c.name}</button>
        <span class="badge {s?.state}">{s?.state ?? 'unknown'}</span>
        <button class="more" title="Options" onclick={(e) => { e.stopPropagation(); menu = menu === c.name ? null : c.name }}>⋯</button>
        {#if menu === c.name}
          <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
          <div class="menu panel" onclick={(e) => e.stopPropagation()}>
            <button onclick={() => { menu = null; newTask = { character: c.name, filler: null } }}>New task for {c.name}…</button>
            <button onclick={() => { menu = null; newTask = { character: c.name, filler: c } }}>{c.settings.filler ? 'Edit' : 'Set'} default task…</button>
            {#if c.settings.filler}<button onclick={() => clearFiller(c)}>Clear default task</button>{/if}
            {#if s?.taskId}<button class="danger" onclick={() => { menu = null; api.cancelTask(s.taskId!) }}>Cancel current task</button>{/if}
            <button onclick={() => setEnabled(c, disabled)}>{disabled ? 'Enable' : 'Disable'} {c.name}</button>
          </div>
        {/if}
      </div>
      <div class="task">{s?.taskId ? `${s.taskType} #${s.taskId}` : 'No task'}</div>
      {#if live.positions[c.name]}
        {@const p = live.positions[c.name]}
        <a class="where small" href="#/map?focus={c.name}" onclick={(e) => e.stopPropagation()} title="Show on map">
          📍 ({p.x}, {p.y}){p.layer !== 'overworld' ? ` · ${p.layer}` : ''}</a>
      {/if}
      <div class="msg">{s?.message ?? '—'}</div>
      {#if s?.taskId}
        <div class="counters">
          {#each counters(s.progress) as [k, v, label] (k)}<span title="{v} {label}">{k} {v}</span>{/each}
        </div>
      {/if}
      {#if s?.lastError}<div class="error small">{s.lastError}</div>{/if}
      <div class="foot">
        <span class="next muted small" title="Likely next: {nextLabel(c.name)}">Next: {nextLabel(c.name) || '…'}</span>
        <span class="muted small">{s ? ago(s.updatedAtMillis, now) : ''}</span>
      </div>
    </div>
  {/each}
</div>

<QueuePanel bind:filter={queueFilter} characters={characters.map((c) => c.name)} {now} />

{#if selected}
  <CharacterDrawer profile={profiles[selected] ?? null} loading={drawerLoading} error={drawerError}
                   onclose={() => (selected = null)} />
{/if}

{#if newTask}
  <NewTaskDrawer initialCharacter={newTask.character} fillerFor={newTask.filler} onclose={closeNewTask}
    onqueued={(m) => { message = m; if (newTask?.filler) closeNewTask() }} />
{/if}

<style>
  .top { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; position: relative; }
  .top h2 { margin: 0; }
  .actions { display: flex; gap: 12px; align-items: center; }
  .cards { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 10px; margin-bottom: 12px; }
  @media (max-width: 1200px) { .cards { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
  @media (max-width: 700px) { .cards { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
  .card { display: flex; flex-direction: column; gap: 6px; cursor: pointer; min-width: 0; }
  .card:hover { border-color: var(--accent); }
  .card.filtered { border-color: var(--accent); box-shadow: 0 0 0 1px var(--accent); }
  .card.disabled { opacity: .55; }
  .head { display: flex; align-items: center; gap: 6px; position: relative; }
  .name { background: none; border: none; padding: 0; font-weight: 700; font-size: 15px; color: var(--text); }
  .name:hover { color: var(--accent); }
  .head .badge { margin-left: auto; }
  .more { padding: 0 6px; }
  .menu { position: absolute; right: 0; top: calc(100% + 4px); z-index: 6; display: flex; flex-direction: column; gap: 4px; width: 220px; }
  .menu button { text-align: left; }
  .task { font-size: 13px; color: var(--muted); }
  .where { color: var(--muted); text-decoration: none; }
  .where:hover { color: var(--accent); }
  .msg { min-height: 2.6em; font-size: 14px; }
  .counters { display: flex; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--muted); }
  .foot { display: flex; justify-content: space-between; gap: 6px; margin-top: auto; }
  .next { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .small { font-size: 12px; }
</style>

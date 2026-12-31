<!--
  Create a task (solo) or a boss group. Solo tasks go to one character, "any eligible", or one
  assigned copy per character for "Several characters";
  boss groups pick 1-3 members, optionally run the co-op optimizer, then enqueue a group.
  With `fillerFor`, it edits that character's default (filler) task instead of queueing.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { catalog } from '../lib/catalog'
  import SpecEditor from '../components/SpecEditor.svelte'
  import type { ActiveEvent, Catalog, CharacterDto, CoopOptions, CoopResult, StopCondition, TaskSpec } from '../lib/types'
  import { SKILLS } from '../lib/types'

  let { initialCharacter = '', fillerFor = null, mode = $bindable('solo'), onqueued = () => {} }: {
    initialCharacter?: string
    /** Edit this character's default task instead of queueing one. */
    fillerFor?: CharacterDto | null
    mode?: 'solo' | 'boss'
    onqueued?: (message: string) => void
  } = $props()
  let characters = $state<CharacterDto[]>([])
  api.characters().then((c) => (characters = c))

  // ── Solo ──
  // svelte-ignore state_referenced_locally
  let spec = $state<TaskSpec | null>(fillerFor?.settings.filler ?? null)
  // svelte-ignore state_referenced_locally
  let assigned = $state(fillerFor?.name ?? initialCharacter)
  let priority = $state(50)
  let stopKind = $state<'none' | 'count' | 'skill_level' | 'minutes'>('none')
  let stopCount = $state(100)
  let stopSkill = $state<string>('mining')
  let stopLevel = $state(10)
  let stopMinutes = $state(60)
  let message = $state('')
  let error = $state('')

  function stopCondition(): StopCondition | undefined {
    switch (stopKind) {
      case 'count': return { kind: 'count', target: stopCount }
      case 'skill_level': return { kind: 'skill_level', skill: stopSkill, level: stopLevel }
      case 'minutes': return { kind: 'until', epochMillis: Date.now() + stopMinutes * 60_000 }
      default: return undefined
    }
  }

  // Active events: manual event tasks expire with the event so they don't linger while pending.
  let activeEvents = $state<ActiveEvent[]>([])
  const loadEvents = () => api.activeEvents().then((l) => (activeEvents = l)).catch(() => {})
  loadEvents()
  async function eventExpiry(eventCode: string | undefined): Promise<number | undefined> {
    if (!eventCode) return undefined
    await loadEvents()
    const ev = activeEvents.find((e) => e.code === eventCode)
    if (!ev) throw new Error('That event is no longer active')
    return ev.expiresAtMillis
  }

  async function createSolo() {
    if (!spec) return
    error = ''; message = ''
    try {
      const expiresAtMillis = await eventExpiry((spec as any).eventCode)
      if (multi) {
        if (!picked.length) { error = 'Pick at least one character'; return }
        // A precomputed gear plan belongs to one character; let each optimise its own.
        const s = spec.kind === 'fight' ? { ...spec, equip: [], utilities: [], loadoutOptimized: false }
          : spec.kind === 'event_fight' ? { ...spec, equip: [], utilities: [] } : spec
        const ids: number[] = []
        for (const name of picked) {
          const t = await api.createTask({ spec: s, priority, assignedCharacter: name, stopCondition: stopCondition(), expiresAtMillis })
          ids.push(t.id)
        }
        message = `Queued ${ids.length} tasks (${ids.map((id, i) => `#${id} ${picked[i]}`).join(', ')})`
        onqueued(message)
        return
      }
      const t = await api.createTask({ spec, priority, assignedCharacter: assigned || undefined, stopCondition: stopCondition(), expiresAtMillis })
      message = `Queued task #${t.id}`
      onqueued(message)
    } catch (e: any) { error = e.message }
  }

  async function saveFiller() {
    if (!fillerFor || !spec) return
    error = ''
    try {
      await api.saveSettings(fillerFor.name, { ...fillerFor.settings, filler: spec })
      message = `Saved ${fillerFor.name}'s default task`
      onqueued(message)
    } catch (e: any) { error = e.message }
  }

  // ── Several characters: one assigned task each ──
  const MULTI = '*multi'
  const multi = $derived(assigned === MULTI)
  let picked = $state<string[]>([])
  function togglePick(name: string, on: boolean) {
    picked = on ? characters.map((c) => c.name).filter((n) => n === name || picked.includes(n)) : picked.filter((n) => n !== name)
  }
  /** Lowest level/skills across the picked characters, so pickers only offer what all of them can do. */
  const multiWho = $derived.by((): CharacterDto | null => {
    const sel = characters.filter((c) => picked.includes(c.name))
    if (!sel.length || sel.some((c) => c.level == null)) return null
    const skills: Record<string, number> = {}
    for (const c of sel) for (const [k, v] of Object.entries(c.skills ?? {})) skills[k] = Math.min(skills[k] ?? v, v)
    return { ...sel[0], name: '', level: Math.min(...sel.map((c) => c.level ?? 0)), skills, gold: null }
  })

  // ── Boss group ──
  let cat = $state<Catalog | null>(null)
  catalog().then((c) => (cat = c))
  let bossCode = $state('')
  let members = $state<string[]>(['', '', ''])
  // Tank defaults to the initiator (members[0]) and follows it when changed, until the user
  // explicitly picks someone else via the dropdown.
  let tank = $state('')
  let tankTouched = $state(false)
  $effect(() => { if (!tankTouched) tank = members[0] })
  function setTank(name: string) { tank = name; tankTouched = true }

  let coopResult = $state<CoopResult | null>(null)
  let planning = $state(false)
  let deep = $state(false)
  const chosen = $derived(members.filter(Boolean))

  // ── Loadout editor: member -> slot -> item ("" = empty) ──
  const GEAR_SLOTS = ['weapon', 'shield', 'helmet', 'body_armor', 'leg_armor', 'boots', 'amulet', 'ring1', 'ring2',
    'artifact1', 'artifact2', 'artifact3', 'rune']
  const UTILITY_SLOTS = ['utility1', 'utility2']
  let options = $state<CoopOptions>({})
  let edit = $state<Record<string, Record<string, string>>>({})
  let planned = $state<Record<string, Record<string, string>>>({})

  function takeResult(r: CoopResult) {
    coopResult = r
    const next: Record<string, Record<string, string>> = {}
    for (const name of Object.keys(r.plans)) {
      next[name] = {}
      for (const s of GEAR_SLOTS) next[name][s] = r.loadouts?.[name]?.[s] ?? ''
      for (const s of UTILITY_SLOTS) next[name][s] = r.utilityLoadouts?.[name]?.[s] ?? ''
    }
    edit = next
    planned = JSON.parse(JSON.stringify(next))
  }
  const edited = $derived(JSON.stringify(edit) !== JSON.stringify(planned))
  /** Options for a cell, always including the current pick so the select can show it. */
  function cellOptions(name: string, slot: string): string[] {
    const list = options[name]?.[slot] ?? []
    const cur = edit[name]?.[slot]
    return cur && !list.includes(cur) ? [cur, ...list] : list
  }
  const loadOptions = () => api.coopOptions(chosen).then((o) => (options = o)).catch((e) => (error = e.message))

  async function planCoop() {
    planning = true; error = ''; coopResult = null
    try { takeResult(await api.simCoop(chosen, bossCode, tank, deep)); await loadOptions() }
    catch (e: any) { error = e.message } finally { planning = false }
  }

  /** Simulate the edited loadouts (or, with no plan yet, everyone's current gear). */
  async function evaluate(useEdits: boolean) {
    planning = true; error = ''
    try {
      const gear: Record<string, Record<string, string>> = {}
      const utils: Record<string, Record<string, string>> = {}
      if (useEdits) for (const name of chosen) {
        const row = edit[name] ?? {}
        gear[name] = Object.fromEntries(GEAR_SLOTS.map((s) => [s, row[s] ?? '']))
        utils[name] = Object.fromEntries(UTILITY_SLOTS.filter((s) => row[s]).map((s) => [s, row[s]]))
      }
      takeResult(await api.evaluateCoop(chosen, bossCode, tank, gear, utils))
      if (!useEdits) await loadOptions()
    } catch (e: any) { error = e.message } finally { planning = false }
  }

  async function createBoss() {
    error = ''; message = ''
    const monster = cat?.monsters.find((m) => m.code === bossCode)
    try {
      await loadEvents()
      // An event boss fights at the event tile and the group ends with the event.
      const ev = activeEvents.find((e) => e.type === 'monster' && e.contentCode === bossCode)
      await api.createGroup({
        spec: { kind: 'boss_fight', monsterCode: bossCode, monsterName: monster?.name, plans: coopResult?.plans ?? {},
          ...(ev ? { eventCode: ev.code, eventMap: { x: ev.x, y: ev.y, layer: ev.layer } } : {}) },
        // First slot = initiator (calls the fight endpoint with the others as participants).
        slots: chosen.map((c) => ({ assignedCharacter: c })),
        priority, stopCondition: stopCondition(), expiresAtMillis: ev?.expiresAtMillis,
      })
      message = `Queued boss group for ${chosen.join(', ')}`
      onqueued(message)
    } catch (e: any) { error = e.message }
  }
</script>

{#if !fillerFor}
  <div class="tabs" role="tablist">
    <button role="tab" aria-selected={mode === 'solo'} class:active={mode === 'solo'} onclick={() => (mode = 'solo')}>Task</button>
    <button role="tab" aria-selected={mode === 'boss'} class:active={mode === 'boss'} onclick={() => (mode = 'boss')}>Boss group</button>
  </div>
{:else}
  <p class="muted">Runs when {fillerFor.name} has nothing queued.</p>
{/if}

<div class="stack">
  {#if mode === 'solo' || fillerFor}
    {#if !fillerFor}<div class="row">
      <label>Character
        <select bind:value={assigned}>
          <option value="">Any eligible</option>
          {#each characters as c}<option value={c.name}>{c.name}</option>{/each}
          <option value={MULTI}>Several characters…</option>
        </select>
      </label>
      {#if multi}
        {#each characters as c}
          <label><input type="checkbox" checked={picked.includes(c.name)}
            onchange={(e) => togglePick(c.name, e.currentTarget.checked)} /> {c.name}{c.level != null ? ` (${c.level})` : ''}</label>
        {/each}
        <button onclick={() => (picked = characters.map((c) => c.name))}>All</button>
        <button onclick={() => (picked = [])}>None</button>
        <span class="muted">One task per character{picked.length ? ` (${picked.length})` : ''}; fights optimise gear per character.</span>
      {/if}
    </div>{/if}
    <!-- `character`: whose gear "Optimize gear" uses. `who`: that character's levels, used
         to filter the pickers (none selected = "Any eligible" = only unreachable content hidden).
         With several characters, `who` is the weakest of them on every level. -->
    <SpecEditor bind:spec character={multi ? '' : assigned}
      who={multi ? multiWho : characters.find((c) => c.name === assigned) ?? null} />
  {:else}
    <div class="row">
      <label>Boss
        <select bind:value={bossCode}>
          <option value="">— choose —</option>
          {#each cat?.monsters.filter((m) => m.type !== 'normal') ?? [] as m}<option value={m.code}>{m.name} (lv {m.level}){activeEvents.some((e) => e.type === 'monster' && e.contentCode === m.code) ? ' — event active' : ''}</option>{/each}
        </select>
      </label>
      {#each members as _, i}
        <label>{i === 0 ? 'Initiator' : `Participant ${i}`}
          <select bind:value={members[i]}>
            <option value="">—</option>
            {#each characters as c}<option value={c.name} disabled={members.includes(c.name) && members[i] !== c.name}>{c.name}</option>{/each}
          </select>
        </label>
      {/each}
      <label>Tank
        <select value={tank} onchange={(e) => setTank((e.target as HTMLSelectElement).value)}>
          {#each chosen as c}<option value={c}>{c}{c === members[0] ? ' (initiator)' : ''}</option>{/each}
        </select>
      </label>
      <button onclick={planCoop} disabled={!bossCode || !members[0] || planning}>{planning ? 'Planning…' : 'Plan gear (co-op optimizer)'}</button>
      <label title="Simulates ~400 gear changes instead of ~90 (several minutes)"><input type="checkbox" bind:checked={deep} /> Deep search (slower)</label>
      <button onclick={() => evaluate(false)} disabled={!bossCode || !members[0] || planning}
        title="Simulate everyone's current gear, then edit it below">Start from current gear</button>
    </div>
    {#if coopResult}
      <div class:error={!coopResult.winnable} class="coop-summary">
        Tank: <b>{coopResult.tank}</b> — win rate {(coopResult.winRate * 100).toFixed(0)}%
        (gear only: {(coopResult.baselineWinRate * 100).toFixed(0)}%){coopResult.winRate > 0 ? `, avg ${coopResult.avgWinTurns.toFixed(1)} turns` : ''}
        {#if !coopResult.winnable}
          <div class="warn">Not winnable with gear + potions currently owned across these characters (equipped, inventory, and bank).
            You can still queue this group, but expect repeated losses.</div>
        {/if}
      </div>
      {#if Object.keys(edit).length}
        <table class="loadouts">
          <thead><tr><th>Slot</th>{#each Object.keys(edit) as name}<th>{name}{name === coopResult.tank ? ' (tank)' : ''}</th>{/each}</tr></thead>
          <tbody>
            {#each [...GEAR_SLOTS, ...UTILITY_SLOTS] as slot}
              <tr>
                <td>{slot}</td>
                {#each Object.keys(edit) as name}
                  <td class:changed={edit[name][slot] !== planned[name]?.[slot]}>
                    <select bind:value={edit[name][slot]}>
                      <option value="">— (keep equipped)</option>
                      {#each cellOptions(name, slot) as code}<option value={code}>{code}</option>{/each}
                    </select>
                  </td>
                {/each}
              </tr>
            {/each}
          </tbody>
        </table>
        <div class="row">
          <button onclick={() => evaluate(true)} disabled={!edited || planning}>{planning ? 'Simulating…' : 'Re-simulate my changes'}</button>
          {#if edited}
            <button onclick={() => (edit = JSON.parse(JSON.stringify(planned)))}>Undo changes</button>
            <span class="muted">Re-simulate to queue the edited loadouts.</span>
          {/if}
        </div>
      {/if}
      <details><summary>Plan JSON</summary><pre class="log">{JSON.stringify(coopResult.plans, null, 2)}</pre></details>
    {/if}
  {/if}

  {#if !fillerFor}
    <details class="advanced">
      <summary>Advanced: priority {priority}{stopKind === 'none' ? '' : ' · stop condition set'}</summary>
      <div class="row">
        <label>Priority <input type="number" min="0" max="100" bind:value={priority} style="width:80px" /></label>
        <label>Stop when
          <select bind:value={stopKind}>
            <option value="none">Never (until cancelled)</option>
            <option value="count">After N (gathers / wins / crafts)</option>
            <option value="skill_level">Skill reaches level</option>
            <option value="minutes">After N minutes</option>
          </select>
        </label>
        {#if stopKind === 'count'}<label>N <input type="number" bind:value={stopCount} /></label>{/if}
        {#if stopKind === 'skill_level'}
          <label>Skill <select bind:value={stopSkill}><option>combat</option>{#each SKILLS as s}<option>{s}</option>{/each}</select></label>
          <label>Level <input type="number" bind:value={stopLevel} /></label>
        {/if}
        {#if stopKind === 'minutes'}<label>Minutes <input type="number" bind:value={stopMinutes} /></label>{/if}
      </div>
    </details>
  {/if}

  <div class="row footer">
    {#if fillerFor}
      <button class="primary" disabled={!spec} onclick={saveFiller}>Save default task</button>
    {:else if mode === 'solo'}
      <button class="primary" disabled={!spec || (multi && !picked.length)} onclick={createSolo}>
        {multi ? `Queue for ${picked.length} character${picked.length === 1 ? '' : 's'}` : 'Queue task'}</button>
    {:else}
      <button class="primary" disabled={!bossCode || !members[0] || edited} onclick={createBoss}>Queue boss group</button>
    {/if}
    {#if message}<span>{message}</span>{/if}
    {#if error}<span class="error">{error}</span>{/if}
  </div>
</div>

<style>
  .stack { display: flex; flex-direction: column; gap: 16px; }
  .tabs { display: flex; gap: 4px; border-bottom: 1px solid var(--border); margin-bottom: 12px; }
  .tabs button { border: none; border-bottom: 2px solid transparent; border-radius: 0; background: none; }
  .tabs button.active { border-bottom-color: var(--accent); color: var(--accent); }
  .advanced summary { cursor: pointer; color: var(--muted); }
  .advanced .row { margin-top: 8px; }
  .footer { position: sticky; bottom: 0; background: var(--panel); padding: 8px 0; }
  .coop-summary { font-size: 13px; }
  .coop-summary.error { color: #c0392b; }
  .coop-summary .warn { margin-top: 4px; font-weight: 600; }
  .loadouts { border-collapse: collapse; font-size: 13px; }
  .loadouts th, .loadouts td { padding: 2px 8px; text-align: left; }
  .loadouts td.changed select { outline: 2px solid #e67e22; }
</style>

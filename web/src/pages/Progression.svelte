<script lang="ts">
  import { api } from '../lib/api'
  import { ago } from '../lib/format'
  import ProgressionMaterials from '../components/ProgressionMaterials.svelte'
  import CampaignExecution from '../components/CampaignExecution.svelte'
  import type { ProgressionConfig, ProgressionState, ProgressionGoalStatus } from '../lib/types'

  let campaign = $state<ProgressionState | null>(null)
  let config = $state<ProgressionConfig | null>(null)
  let roster = $state<string[]>([])
  let busy = $state(false)
  let error = $state('')
  let message = $state('')
  let search = $state('')
  let statusFilter = $state<ProgressionGoalStatus | ''>('')
  let showCompleted = $state(false)
  const skills = ['combat', 'mining', 'woodcutting', 'fishing', 'alchemy', 'cooking', 'weaponcrafting', 'gearcrafting', 'jewelrycrafting']
  const statuses: ProgressionGoalStatus[] = ['PROPOSED', 'BLOCKED', 'WAITING_WORK', 'WAITING_EVENT', 'NEEDS_REVIEW', 'UNKNOWN', 'COMPLETE']
  const label = (s: string) => s.toLowerCase().replaceAll('_', ' ')
  const plan = $derived(campaign?.plan)
  const goalNames = $derived(Object.fromEntries((plan?.goals ?? []).map((g) => [g.id, `${g.achievementName}: ${g.type} ${g.target ?? 'account'}`])))
  const date = (t: number) => new Date(t).toLocaleString()
  const goals = $derived((plan?.goals ?? []).filter((g) =>
    (showCompleted || g.status !== 'COMPLETE') && (!statusFilter || g.status === statusFilter) &&
    `${g.achievementName} ${g.achievementCode} ${g.type} ${g.target ?? ''} ${g.detail}`.toLowerCase().includes(search.toLowerCase())))

  function apply(next: ProgressionState) {
    campaign = next
    config = { ...next.config, equipmentCrafter: next.config.equipmentCrafter ?? null,
      leadCook: next.config.leadCook ?? null, leadAlchemist: next.config.leadAlchemist ?? null,
      excludedCharacters: [...next.config.excludedCharacters] }
    if (next.plan) roster = next.plan.characters.map((c) => c.name)
  }

  api.progression().then(apply).catch((e) => (error = e.message))
  // One read for the five-character roster; roles can be configured before enabling previews.
  api.characterProfiles().then((profiles) => (roster = profiles.map((p) => p.name))).catch(() => {})

  function exclude(name: string, excluded: boolean) {
    if (!config) return
    config.excludedCharacters = excluded
      ? [...new Set([...config.excludedCharacters, name])]
      : config.excludedCharacters.filter((c) => c !== name)
  }

  async function save() {
    if (!config) return
    busy = true; error = ''; message = ''
    try {
      apply(await api.saveProgression({ ...config, levelSpread: Number(config.levelSpread) }))
      message = 'Policy saved. Preview only—no game work was queued.'
    } catch (e: any) { error = e.message } finally { busy = false }
  }

  async function refresh() {
    busy = true; error = ''; message = ''
    try {
      apply(await api.refreshProgression())
      message = 'Read-only refresh requested. Repeated refreshes within 60 seconds use the existing snapshot.'
    } catch (e: any) { error = e.message } finally { busy = false }
  }
</script>

<h2>Achievement progression</h2>
<p class="muted">Plans from your current account, including mid-season characters. Previews never enqueue work. The separate opt-in execution section requires goal approval and explicit Resume. Other configured automation continues normally.</p>
{#if error}<p class="bad" role="alert">{error}</p>{/if}
{#if message}<p class="muted" role="status">{message}</p>{/if}
{#if campaign?.lastError}<p class="bad" role="alert">{campaign.lastError}</p>{/if}

{#if config}
  <section class="card">
    <h3>Campaign policy</h3>
    <label><input type="checkbox" bind:checked={config.enabled} /> Enable read-only previews</label>
    <div class="row roles">
      <label>Equipment crafter
        <select bind:value={config.equipmentCrafter}>
          <option value={null}>Unassigned</option>
          {#each roster as name}<option value={name}>{name}</option>{/each}
        </select>
      </label>
      <label>Lead cook
        <select bind:value={config.leadCook}>
          <option value={null}>No preference</option>
          {#each roster as name}<option value={name}>{name}</option>{/each}
        </select>
      </label>
      <label>Lead alchemist
        <select bind:value={config.leadAlchemist}>
          <option value={null}>No preference</option>
          {#each roster as name}<option value={name}>{name}</option>{/each}
        </select>
      </label>
      <label>Soft level spread <input type="number" min="0" max="20" bind:value={config.levelSpread} /></label>
    </div>
    <p class="muted">The equipment crafter owns the three equipment professions. Cook/alchemist roles are preferences; qualified helpers remain eligible. The spread is a soft preference, never a level gate.</p>
    <h4>Exclude characters from campaign proposals</h4>
    <div class="row">
      {#each roster as name}
        <label><input type="checkbox" checked={config.excludedCharacters.includes(name)} onchange={(e) => exclude(name, e.currentTarget.checked)} /> {name}</label>
      {/each}
    </div>
    <p class="muted">Exclusions do not disable workers or remove their contribution to lifetime achievements. Unassign a specialist role before excluding its character.</p>
    <div class="row">
      <button disabled={busy} onclick={save}>Save policy</button>
      <button disabled={busy || !campaign?.config.enabled} onclick={refresh}>Refresh current account</button>
    </div>
    <p class="muted">Snapshots are cached for ten minutes; opening this page can refresh an enabled stale preview. At most one preview refresh per minute. Changes to roles use cached data when available. Turning previews off also prevents further campaign execution. Spending is not supported.</p>
  </section>
{/if}

<CampaignExecution preview={campaign} />

{#if campaign?.stale}<p class="bad">The last good snapshot is stale. Its proposals are historical, not current execution instructions.</p>{/if}
{#if plan}
  <section class="card">
    <h3>Season {plan.seasonNumber}: {plan.seasonName}</h3>
    <div class="row stats">
      <strong>{plan.points} / {plan.totalPoints} points</strong>
      <span>{plan.completedAchievements} / {plan.totalAchievements} achievements complete</span>
      <span>Bank: {plan.bankUsedSlots} / {plan.bankSlots} item codes · {plan.bankGold.toLocaleString()} gold</span>
    </div>
    <p class="muted">Game {plan.gameVersion} · captured {ago(plan.computedAtMillis)} · next bank expansion {plan.nextExpansionCost.toLocaleString()} gold (not approved or purchased)</p>
    {#if plan.finished}<p>All achievements in this captured season are complete. No further campaign work is proposed.</p>{/if}
    <details><summary>Safety and scope notes</summary><ul>{#each plan.warnings as warning}<li>{warning}</li>{/each}</ul></details>
  </section>

  <section class="card">
    <h3>Current character capabilities</h3>
    <div class="scroll"><table>
      <thead><tr><th>Character</th>{#each skills as skill}<th>{skill}</th>{/each}<th>Existing work</th></tr></thead>
      <tbody>{#each plan.characters as c}
        <tr><td>{c.name}{!c.enabled ? ' (worker disabled)' : ''}</td>
          {#each skills as skill}<td title={`Current XP: ${c.xp[skill] ?? 'unknown'}`}>{c.levels[skill] ?? '—'}</td>{/each}
          <td>{c.currentTaskType ?? 'Idle'}{c.currentTaskId ? ` #${c.currentTaskId}` : ''}{c.currentTaskPriority != null ? ` · priority ${c.currentTaskPriority}` : ''}</td>
        </tr>
      {/each}</tbody>
    </table></div>
  </section>

  <section class="card">
    <h3>Existing queued work—left unchanged</h3>
    <p class="muted">Pending, running and suspended tasks are related work, not guaranteed future stock or achievement credit. Matching goals wait for this work instead of recommending a duplicate. Future-scheduled work can also cause a wait.</p>
    {#if !plan.queueCoverageComplete}<p class="bad">Queue coverage is incomplete. Unmatched recommendations require review until the queue can be reconciled.</p>{/if}
    {#if plan.existingWork.length}
      <div class="scroll"><table>
        <thead><tr><th>Task</th><th>Owner / state</th><th>Character</th><th>Content</th><th>Timing</th></tr></thead>
        <tbody>{#each plan.existingWork as task (task.taskId)}
          <tr><td>#{task.taskId} · {task.type}{!task.understood ? ' (unreadable spec)' : ''}</td>
            <td>{task.source} · {task.status} · priority {task.priority}</td><td>{task.character ?? 'Unassigned / group'}</td><td>{task.code ?? '—'}</td>
            <td>{task.notBeforeMillis ? `Not before ${date(task.notBeforeMillis)}` : 'Available now'}{task.expiresAtMillis ? ` · expires ${date(task.expiresAtMillis)}` : ''}</td>
          </tr>
        {/each}</tbody>
      </table></div>
    {:else}<p class="muted">No live queue rows captured.</p>{/if}
  </section>

  <section class="card">
    <h3>Daily offering candidates—review only</h3>
    <p class="muted">Accepted brackets are preserved. Otherwise, candidates prefer available inputs and the character's current XP bracket. This is not a proof of route, combat or deadline feasibility. Each candidate's stock is independent—not allocated across characters.</p>
    {#if !plan.offerings.length}<p class="muted">No uncompleted daily categories were captured. Check scope notes for unavailable or stale offering reads.</p>{/if}
    {#each plan.offerings as offering}
      <article class="proposal">
        <strong>{offering.character} · {offering.category} · {offering.accepted ? 'accepted bracket' : 'candidate bracket'}</strong>
        <p>{offering.offeringId} · {label(offering.status)} · expires {date(offering.expiresAtMillis)}</p>
        <p>{offering.detail}</p>
        <p class="muted">Favor: {offering.favorType} {offering.favorCode}{offering.existingTaskIds.length ? ` · existing tasks ${offering.existingTaskIds.map((id) => `#${id}`).join(', ')}` : ''}</p>
        <ProgressionMaterials materials={[offering.material]} />
        {#if offering.goalIds.length}<details><summary>Related achievement objectives</summary><ul>{#each offering.goalIds as id}<li>{goalNames[id] ?? id}</li>{/each}</ul></details>{/if}
      </article>
    {/each}
  </section>

  {#if plan.activeEvents.length}
    <section class="card">
      <h3>Active event windows</h3>
      <ul>{#each plan.activeEvents as event}<li>{event.name} ({event.code}) · {event.contentType} {event.contentCode} · expires {event.expiresAtMillis ? date(event.expiresAtMillis) : 'unknown'}</li>{/each}</ul>
      <p class="muted">These are captured windows, not live countdowns. Existing event/raid settings are not changed.</p>
    </section>
  {/if}

  <section class="card">
    <h3>Proposed next work—not queued</h3>
    <p class="muted">At most one ordinary proposal is assigned to each character in a preview. Additional work remains blocked or for review. Quantities are target/output units, not guaranteed gather or fight counts; prerequisites still need verification.</p>
    {#if plan.recommendations.length === 0}<p class="muted">No work proposed.</p>{/if}
    {#each plan.recommendations as r}
      <article class="proposal">
        <div class="row"><strong>{r.character ?? 'Unassigned / review'}</strong><span class="muted">{label(r.status)} · priority {r.priority}</span></div>
        <p><strong>{label(r.action)}: {r.code}</strong>{r.quantity != null ? ` · target batch ${r.quantity} ${r.quantityTarget ?? 'output units'}` : ''}{r.targetLevel ? ` · toward level ${r.targetLevel}` : ''}</p>
        <p>{r.reason}</p>
        {#if r.blockers.length}<p class="muted">Blockers: {r.blockers.map(label).join(', ')}</p>{/if}
        {#if r.existingTaskIds.length}<p>Waiting on existing tasks: {r.existingTaskIds.map((id) => `#${id}`).join(', ')}</p>{/if}
        {#if r.materials.length}<details><summary>Material bill for this batch</summary><ProgressionMaterials materials={r.materials} /></details>{/if}
        <details><summary>Prerequisites and linked goals ({r.goalIds.length})</summary>
          <ul>{#each r.prerequisites as prerequisite}<li>{prerequisite}</li>{/each}</ul>
          <ul>{#each r.goalIds as id}<li>{goalNames[id] ?? id}</li>{/each}</ul>
        </details>
      </article>
    {/each}
  </section>

  <section class="card">
    <h3>Official achievement objectives</h3>
    <div class="row">
      <label>Search <input type="search" bind:value={search} placeholder="Achievement, item, or blocker" /></label>
      <label>Status <select bind:value={statusFilter}><option value="">All statuses</option>{#each statuses as status}<option value={status}>{label(status)}</option>{/each}</select></label>
      <label><input type="checkbox" bind:checked={showCompleted} /> Show completed objectives</label>
    </div>
    <p class="muted">{goals.length} objectives shown. Lifetime progress is independent of current stock. Missing progress is unknown, not zero.</p>
    <div class="scroll"><table>
      <thead><tr><th>Achievement</th><th>Objective</th><th>Lifetime progress</th><th>Owned now</th><th>Status / next step</th></tr></thead>
      <tbody>{#each goals as g (g.id)}
        <tr><td><strong>{g.achievementName}</strong><br /><span class="muted">{g.achievementCode} · {g.points} points for the whole achievement</span></td>
          <td>{g.type}<br />{g.target ?? 'Account'}</td>
          <td>{g.progress == null ? 'Unknown' : g.progress.toLocaleString()} / {g.total.toLocaleString()}</td>
          <td>{g.target ? g.owned.toLocaleString() : '—'}</td>
          <td><strong>{label(g.status)}</strong><br />{g.detail}
            {#if g.blockers.length}<p class="muted">{g.blockers.map(label).join(', ')}</p>{/if}
            {#if g.existingTaskIds.length}<p>Related tasks: {g.existingTaskIds.map((id) => `#${id}`).join(', ')}</p>{/if}
            {#if g.ladder}
              <details><summary>Prerequisite ladder · {g.ladder.character} · {g.ladder.stages.length} stage(s){g.ladder.complete ? '' : ' · needs more than one slice'}</summary>
                <ol>{#each g.ladder.stages as s}<li>{s.kind === 'gather' ? 'Gather' : 'Craft'} <strong>{s.code}</strong> · {s.skill} {s.fromLevel} → {s.targetLevel} · up to {s.maxAttempts} attempts (estimate)</li>{/each}</ol>
                {#each g.ladder.suppliers ?? [] as sup}
                  <p><strong>{sup.character}</strong> supplies {sup.quantity} {sup.itemCode} · {sup.reason}</p>
                  <ol>{#each sup.stages as s}<li>{s.kind === 'gather' ? 'Gather' : 'Craft'} <strong>{s.code}</strong> · {s.skill} {s.fromLevel} → {s.targetLevel} · up to {s.maxAttempts} attempts (estimate)</li>{/each}</ol>
                  <p class="muted">Qualified: {sup.candidates.map((c) => `${c.character} (${c.trainingLevels} levels${c.idle ? ', free' : ''})`).join(' · ')}</p>
                {/each}
                {#each g.ladder.notes as note}<p class="muted">{note}</p>{/each}
              </details>
            {/if}
            {#if g.materials.length || g.dependencies.length}
              <details><summary>Dependencies and bounded material bill</summary>
                {#if g.materials.length}<p class="muted">Bill recipient: {g.materialCharacter ?? 'no qualified crafter selected'}. Only this character's inventory is included.</p><ProgressionMaterials materials={g.materials} />{/if}
                <ol>{#each g.dependencies as dependency}<li><strong>{label(dependency.action)}: {dependency.code}</strong>{dependency.quantity != null ? ` · ${dependency.quantity} target units` : ''}{dependency.targetLevel != null ? ` · ${dependency.skill ?? 'skill'} level ${dependency.targetLevel}` : ''}<br />{dependency.detail}</li>{/each}</ol>
                <p class="muted">Stable seasonal objective ID: {g.id}. Bills are independent next batches, not the full campaign budget.</p>
              </details>
            {/if}
          </td>
        </tr>
      {/each}</tbody>
    </table></div>
  </section>
{:else if campaign && !campaign.config.enabled}
  <p class="muted">Assign roles and enable previews to read the current account. The planner starts disabled and does not run in the background.</p>
{:else if campaign}
  <p class="muted">No complete snapshot is available yet. Refresh after the engine is available or the refresh interval has elapsed.</p>
{:else}
  <p class="muted">Loading progression policy…</p>
{/if}

<style>
  .card { margin-bottom: 16px; }
  .row { display: flex; flex-wrap: wrap; gap: 16px; align-items: center; }
  .roles { margin: 16px 0; align-items: end; }
  .roles label { display: flex; flex-direction: column; gap: 6px; }
  .roles input { max-width: 90px; }
  .stats { margin-bottom: 10px; }
  .scroll { overflow-x: auto; }
  table { width: 100%; }
  td, th { vertical-align: top; }
  .proposal { padding: 14px 0; border-top: 1px solid var(--border); }
  .proposal p { margin: 8px 0; }
  summary { cursor: pointer; }
</style>

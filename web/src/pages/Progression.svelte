<script lang="ts">
  import { api } from '../lib/api'
  import { ago } from '../lib/format'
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
  const statuses: ProgressionGoalStatus[] = ['PROPOSED', 'BLOCKED', 'WAITING_EVENT', 'NEEDS_REVIEW', 'UNKNOWN', 'COMPLETE']
  const label = (s: string) => s.toLowerCase().replaceAll('_', ' ')
  const plan = $derived(campaign?.plan)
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

<h2>Achievement progression · dry run</h2>
<p class="muted">Plans from your current account, including mid-season characters. This screen never creates tasks, spends currency, claims items, or changes existing worker assignments. Other configured automation continues normally.</p>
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
    <p class="muted">Snapshots are cached for ten minutes; opening this page can refresh an enabled stale preview. At most one upstream refresh per minute. Changes to roles use cached data when available. Spending approval and execution are not available in this milestone.</p>
  </section>
{/if}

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
          {#each skills as skill}<td>{c.levels[skill] ?? '—'}</td>{/each}
          <td>{c.currentTaskType ?? 'Idle'}{c.currentTaskId ? ` #${c.currentTaskId}` : ''}{c.currentTaskPriority != null ? ` · priority ${c.currentTaskPriority}` : ''}</td>
        </tr>
      {/each}</tbody>
    </table></div>
  </section>

  <section class="card">
    <h3>Proposed next work—not queued</h3>
    <p class="muted">At most one ordinary proposal is assigned to each character in a preview. Additional work remains blocked or for review. Quantities are target/output units, not guaranteed gather or fight counts; prerequisites still need verification.</p>
    {#if plan.recommendations.length === 0}<p class="muted">No work proposed.</p>{/if}
    {#each plan.recommendations as r}
      <article class="proposal">
        <div class="row"><strong>{r.character ?? 'Unassigned / review'}</strong><span class="muted">{label(r.status)} · priority {r.priority}</span></div>
        <p><strong>{label(r.action)}: {r.code}</strong>{r.quantity != null ? ` · target batch ${r.quantity} ${r.quantityTarget ?? 'output units'}` : ''}{r.targetLevel ? ` · toward level ${r.targetLevel}` : ''}</p>
        <p>{r.reason}</p>
        <details><summary>Prerequisites and linked goals ({r.goalIds.length})</summary>
          <ul>{#each r.prerequisites as prerequisite}<li>{prerequisite}</li>{/each}</ul>
          <p class="muted">{r.goalIds.join(', ')}</p>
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
          <td><strong>{label(g.status)}</strong><br />{g.detail}</td>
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

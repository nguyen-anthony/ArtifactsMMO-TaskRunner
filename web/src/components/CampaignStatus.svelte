<script lang="ts">
  import { api } from '../lib/api'
  import type { CampaignExecutionState, CampaignRun, CampaignStage } from '../lib/types'
  let { execution, onChange }: { execution: CampaignExecutionState; onChange: (s: CampaignExecutionState) => void } = $props()
  let busy = $state(false)
  let error = $state('')

  const live = (s: string) => s === 'RUNNING' || s === 'PAUSED'
  const campaigns = $derived(execution.campaigns.filter((c) => live(c.status)))
  const runs = $derived(execution.runs.filter((r) => live(r.status)))
  const history = $derived([...execution.runs].filter((r) => !live(r.status)).reverse().slice(0, 10))

  function lane(stages: CampaignStage[] | undefined): string {
    const list = stages ?? []
    const active = list.find((s) => s.lastLevel == null || s.lastLevel < s.targetLevel)
    if (!list.length) return ''
    if (!active) return 'training done'
    return `${active.skill} ${active.lastLevel ?? active.baselineLevel}/${active.targetLevel} on ${active.code} (try ${active.attempts}/${active.maxAttempts})`
  }
  function specialist(run: CampaignRun): string {
    if (run.lastProgress != null && run.lastProgress >= run.targetProgress) return 'done'
    if (run.combat) {
      const c = run.combat
      const gear = c.loadout ? ` · gear ${c.loadout.weapon || 'no weapon'}${c.predictedWinRate != null ? `, ${Math.round(c.predictedWinRate * 100)}% predicted` : ''}` : ''
      const doing = run.phase === 'EQUIPPING' ? 'equipping' : run.phase === 'RESTING' ? 'resting' : `fighting ${c.monster}`
      return `${doing} · ${c.fights} fights${gear}`
    }
    const training = lane(run.stages)
    if (training && training !== 'training done') return training
    if (run.phase === 'WAITING_HELPERS') return 'waiting for deliveries'
    if (run.phase === 'TRAINING' && run.training) return `${run.training.skill} ${run.training.lastLevel ?? run.training.baselineLevel}/${run.training.targetLevel}`
    return run.phase === 'OBJECTIVE' ? `crafting ${run.target}` : 'gathering materials'
  }
  async function act(p: Promise<CampaignExecutionState>) {
    busy = true; error = ''
    try { onChange(await p) } catch (e: any) { error = e.message } finally { busy = false }
  }
</script>

{#if error}<p class="bad" role="alert">{error}</p>{/if}
{#each campaigns as c (c.id)}
  <div class="status">
    <strong>Campaign · {c.runIds.length} goals · {c.status === 'PAUSED' ? 'Paused' : 'Running'}</strong>
    <span class="muted">{c.actionAttempts}/{c.maxActions} actions</span>
    {#if c.status === 'PAUSED'}<button disabled={busy} onclick={() => act(api.controlMultiGoalCampaign(c.id, 'resume'))}>Resume</button>
    {:else}<button disabled={busy} onclick={() => act(api.controlMultiGoalCampaign(c.id, 'pause'))}>Pause</button>{/if}
    <button disabled={busy} onclick={() => act(api.controlMultiGoalCampaign(c.id, 'stop'))}>Stop</button>
  </div>
{/each}
{#each runs as run (run.id)}
  <div class="status">
    <div>
      <strong>{run.target}</strong> · {run.lastProgress ?? run.baselineProgress}/{run.targetProgress}
      <span class="muted">· {run.status === 'PAUSED' ? 'Paused' : 'Running'} · {run.actionAttempts}/{run.maxActions} actions</span>
      <ul class="lanes">
        <li><strong>{run.character}</strong> ▸ {specialist(run)}</li>
        {#each run.helpers ?? [] as h (h.id)}
          {@const training = lane(h.stages)}
          <li><strong>{h.character}</strong> ▸ {h.status === 'DELIVERED' ? `delivered ${h.deliveredUnits} ${h.itemCode} ✓`
            : training && training !== 'training done' ? `${training}, then ${h.quantity} ${h.itemCode}`
            : `making ${h.itemCode} ${h.deliveredUnits}/${h.quantity}`}</li>
        {/each}
      </ul>
    </div>
    {#if !run.campaignId}
      <div>
        {#if run.status === 'PAUSED'}<button disabled={busy} onclick={() => act(api.controlCampaign(run.id, 'resume'))}>Resume</button>
        {:else}<button disabled={busy} onclick={() => act(api.controlCampaign(run.id, 'pause'))}>Pause</button>{/if}
        <button disabled={busy} onclick={() => act(api.controlCampaign(run.id, 'stop'))}>Stop</button>
      </div>
    {/if}
  </div>
{/each}
{#if history.length}
  <details>
    <summary>Recent plans ({history.length})</summary>
    <ul>{#each history as run (run.id)}<li><strong>{run.target}</strong> · {run.status.toLowerCase()} · {run.message}</li>{/each}</ul>
  </details>
{/if}

<style>
  .status { display: flex; justify-content: space-between; gap: 12px; align-items: start; padding: 8px 0; border-top: 1px solid var(--border); }
  .lanes { margin: 6px 0 0; padding-left: 18px; }
  summary { cursor: pointer; }
</style>

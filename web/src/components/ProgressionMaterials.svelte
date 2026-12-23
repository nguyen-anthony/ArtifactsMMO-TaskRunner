<script lang="ts">
  import type { ProgressionMaterial } from '../lib/types'
  let { materials }: { materials: ProgressionMaterial[] } = $props()
  const tasks = (ids: number[]) => ids.map((id) => `#${id}`).join(', ')
</script>

<div class="scroll">
  <table>
    <thead><tr><th>Material</th><th>Required</th><th>Bank usable</th><th>Recipient inventory</th><th>Bank reserved</th><th>Shortage</th><th>Other context—not stock</th></tr></thead>
    <tbody>{#each materials as m}
      <tr>
        <td>{m.code}</td><td>{m.required.toLocaleString()}</td><td>{m.bankAvailable.toLocaleString()}</td>
        <td>{m.inventoryAvailable.toLocaleString()}</td><td>{m.bankReserved.toLocaleString()}</td>
        <td class:bad={m.shortage > 0}>{m.shortage.toLocaleString()}</td>
        <td>
          {#if m.pending > 0}<div>{m.pending.toLocaleString()} pending (unclaimed)</div>{/if}
          {#if m.producingTaskIds.length}<div>Related production: {tasks(m.producingTaskIds)}</div>{/if}
          {#if m.consumingTaskIds.length}<div>May consume: {tasks(m.consumingTaskIds)}</div>{/if}
          {#if !m.pending && !m.producingTaskIds.length && !m.consumingTaskIds.length}—{/if}
        </td>
      </tr>
    {/each}</tbody>
  </table>
</div>

<style>
  .scroll { overflow-x: auto; }
  table { width: 100%; }
  td, th { vertical-align: top; }
</style>

<!--
  Form that builds a TaskSpec. Used by "New task" and as the filler editor on Characters.

  `spec = $bindable()` lets the parent write `<SpecEditor bind:spec={x} />`: edits made here
  flow back into the parent's variable. We rebuild `spec` from the individual fields with an
  $effect, so the parent always holds a valid object for the selected kind.
-->
<script lang="ts">
  import { catalog } from '../lib/catalog'
  import { api } from '../lib/api'
  import { live } from '../lib/live.svelte'
  import { SKILLS, type Catalog, type CharacterDto, type Craftable, type TaskSpec, type EquipPlan, type UtilityPlan, type GearFocus, type NpcItem, type ActiveEvent } from '../lib/types'

  // `who` = the assigned character's levels. When set, pickers only offer what that
  // character can do (unless "Show all" is ticked).
  let { spec = $bindable(), character = '', who = null }: {
    spec: TaskSpec | null; character?: string; who?: CharacterDto | null
  } = $props()

  /** Fights have no hard level gate; allow a little above the character's level. */
  const FIGHT_LEVEL_MARGIN = 5
  let showAll = $state(false)

  const kinds = {
    gather: 'Gather', fight: 'Fight', craft: 'Craft', task_master: 'Task master',
    bank_withdraw: 'Withdraw from bank', inventory_deposit: 'Deposit to bank',
    bank_recycle: 'Recycle from bank', inventory_recycle: 'Recycle from inventory',
    gold_deposit: 'Deposit gold', gold_withdraw: 'Withdraw gold', npc_buy: 'Buy from NPC',
    event_npc: 'Buy from event NPC', event_fight: 'Fight event monster',
  } as const
  type Kind = keyof typeof kinds

  // Start from the incoming spec (e.g. an existing filler) when editing.
  const init = spec as any
  let kind = $state<Kind>((init?.kind in kinds ? init.kind : 'gather') as Kind)
  let resourceCode = $state(init?.resourceCode ?? '')
  let targetItemCode = $state(init?.targetItemCode ?? '')
  let cookBeforeDeposit = $state(init?.cookBeforeDeposit ?? false)
  let gearFocus = $state<GearFocus>(init?.gearFocus ?? 'AUTO')
  let monsterCode = $state(init?.monsterCode ?? '')
  let itemCode = $state(init?.itemCode ?? '')
  let mode = $state<'BANK' | 'RECYCLE'>(init?.mode ?? 'BANK')
  let enhancedRecycle = $state<boolean>(init?.kind === 'craft' ? (init.enhancedRecycle ?? false) : false)
  let quantity = $state<number>(init?.targetQuantity ?? init?.quantity ?? 1)
  /** Gold tasks: 0 = all of it. */
  let goldQuantity = $state<number>(init?.kind?.startsWith('gold_') ? init.quantity : 0)
  let taskType = $state<'items' | 'monsters'>(init?.taskType ?? 'monsters')
  let craftSkill = $state(init?.craftSkill ?? 'weaponcrafting')
  let equip = $state<EquipPlan[]>(init?.equip ?? [])
  let utilities = $state<UtilityPlan[]>(init?.utilities ?? [])
  let cat = $state<Catalog | null>(null)
  // ── Fight drops: per-task keep/discard on top of the account discard list ──
  let dropChoice = $state<Record<string, 'keep' | 'discard'>>(Object.fromEntries([
    ...((init?.keepItems ?? []) as string[]).map((c) => [c, 'keep']),
    ...((init?.discardItems ?? []) as string[]).map((c) => [c, 'discard']),
  ]))
  let accountDiscard = $state<string[]>([])
  let accountDiscardFights = $state(true)
  // ── Buy from NPC ──
  let npcCode = $state<string>(init?.kind === 'npc_buy' || init?.kind === 'event_npc' ? init.npcCode : '')
  let buyRows = $state<{ code: string; quantity: number }[]>(
    init?.kind === 'npc_buy' ? init.items.map((i: any) => ({ ...i }))
      : init?.kind === 'event_npc' && init.buy?.length ? init.buy.map((i: any) => ({ ...i })) : [{ code: '', quantity: 1 }])
  // ── Active events (one-off tasks at an event's tile while it lasts) ──
  let eventCode = $state<string>(init?.eventCode ?? '')
  let activeEvents = $state<ActiveEvent[]>([])
  let eventsError = $state('')
  const isEventKind = $derived(kind === 'event_npc' || kind === 'event_fight')
  const eventType = $derived(kind === 'event_npc' ? 'npc' : 'monster')
  const eventChoices = $derived(activeEvents.filter((e) => e.type === eventType))
  const activeEvent = $derived(eventChoices.find((e) => e.code === eventCode))
  const isBuyKind = $derived(kind === 'npc_buy' || kind === 'event_npc')
  function loadEvents() {
    eventsError = ''
    api.activeEvents().then((l) => (activeEvents = l)).catch((e) => (eventsError = e.message))
  }
  $effect(() => { if (isEventKind) loadEvents() })
  function pickEvent(code: string) {
    eventCode = code
    const ev = activeEvents.find((e) => e.code === code)
    if (kind === 'event_npc') pickNpc(ev?.contentCode ?? '')
    else { monsterCode = ev?.contentCode ?? ''; equip = []; utilities = []; optResult = '' }
  }
  const eventMonster = $derived.by(() => kind === 'event_fight' ? cat?.monsters.find((m) => m.code === activeEvent?.contentCode) : undefined)
  const fightMonster = $derived(kind === 'fight' ? cat?.monsters.find((m) => m.code === monsterCode) : eventMonster)
  const fightDrops = $derived(fightMonster?.drops ?? [])
  const isFightKind = $derived(kind === 'fight' || kind === 'event_fight')
  $effect(() => {
    if (isFightKind) api.discardConfig().then((d) => { accountDiscard = d.items; accountDiscardFights = d.fights }).catch(() => {})
  })
  const accountDiscards = (code: string) => accountDiscardFights && accountDiscard.includes(code)
  const dropFate = (code: string) => dropChoice[code] ?? (accountDiscards(code) ? 'discard' : 'keep')
  function setDropChoice(code: string, v: string) {
    const next = { ...dropChoice }
    if (v === 'keep' || v === 'discard') next[code] = v
    else delete next[code]
    dropChoice = next
  }
  function keepOnly(code: string) {
    dropChoice = Object.fromEntries(fightDrops.map((d) => [d, d === code ? 'keep' : 'discard']))
  }
  /** Overrides for the current monster's drops only (stale choices from another monster are dropped). */
  const dropOverrides = () => {
    const pick = (v: string) => fightDrops.filter((d) => dropChoice[d] === v)
    const discardItems = pick('discard'), keepItems = pick('keep')
    return { ...(discardItems.length ? { discardItems } : {}), ...(keepItems.length ? { keepItems } : {}) }
  }
  const minutesLeft = (e: ActiveEvent) => e.expiresAtMillis ? Math.max(0, Math.round((e.expiresAtMillis - Date.now()) / 60_000)) : null
  let npcStock = $state<NpcItem[]>([])
  let npcError = $state('')
  let bankQty = $state<Record<string, number>>({})
  let bankGold = $state<number | null>(null)

  let catError = $state('')
  catalog().then((c) => (cat = c)).catch((e) => (catError = e.message))

  // Look up names/skills from the catalog so the spec is complete.
  const resource = $derived(cat?.resources.find((r) => r.code === resourceCode))
  const item = $derived(cat?.items.find((i) => i.code === itemCode))

  $effect(() => {
    spec = build()
  })

  // ── Filtering ──
  // `$derived` recomputes whenever `who`, `showAll` or the catalog changes. The currently
  // selected entry is always kept (tagged) so switching character doesn't silently drop it.
  const skillOf = (skill?: string) => (skill ? who?.skills?.[skill] ?? 0 : 0)
  const levelled = $derived(!!who && who.level != null && !showAll)
  function why(level: number, allowed: number, reachable = true): string {
    if (showAll) return ''
    if (!reachable) return ' — unreachable'
    return levelled && level > allowed ? ' — too high' : ''
  }
  function keep<T extends { code: string }>(list: T[], ok: (x: T) => boolean, selected: string): T[] {
    return list.filter((x) => ok(x) || x.code === selected)
  }
  // Skill filter for the resource / craft item pickers ('' = all skills).
  let skillFilter = $state('')
  const bySkill = (skill?: string) => !skillFilter || skill === skillFilter
  const gatherSkills = $derived([...new Set((cat?.resources ?? []).map((r) => r.skill))].sort())
  const craftSkills = $derived([...new Set((cat?.items ?? []).flatMap((i) => (i.craftSkill ? [i.craftSkill] : [])))].sort())
  const skillOptions = $derived(kind === 'gather' ? gatherSkills : kind === 'craft' ? craftSkills : [])
  $effect(() => {
    if (skillFilter && cat && !skillOptions.includes(skillFilter)) skillFilter = ''
  })
  const resources = $derived(keep(cat?.resources ?? [],
    (r) => bySkill(r.skill) && !why(r.level, skillOf(r.skill), r.reachable), resourceCode))
  const monsters = $derived(keep(cat?.monsters ?? [],
    (m) => !why(m.level, (who?.level ?? 0) + FIGHT_LEVEL_MARGIN, m.reachable), monsterCode))
  const craftables = $derived(byRecipeOrder(keep((cat?.items ?? []).filter((i) => i.craftSkill),
    (i) => bySkill(i.craftSkill) && !why(i.level, skillOf(i.craftSkill)), itemCode)))
  // ── Craftable quantities ──
  // Fetched when a craft picker is visible; re-fetched when the character, "Show all" or the
  // bank changes (live.bankTick, ≤1/s from the server; we additionally wait 2 s so bursts of
  // deposits cause one refresh). Selection and typed quantity are left alone on refresh.
  let recipes = $state<Record<string, Craftable>>({})
  let recipeOrder = $state<string[]>([])
  let recipesError = $state('')
  let recipesLoading = $state(false)
  let refreshNonce = $state(0)
  const needsRecipes = $derived(kind === 'craft' || (kind === 'gather' && !!resource))
  let lastFetch = 0
  $effect(() => {
    if (!needsRecipes) return
    live.bankTick; refreshNonce                    // dependencies
    const who = character, all = showAll
    const wait = Math.max(0, 2000 - (Date.now() - lastFetch))
    const t = setTimeout(async () => {
      lastFetch = Date.now(); recipesLoading = true
      try {
        const list = await api.craftable(who, all)
        recipes = Object.fromEntries(list.map((r) => [r.code, r]))
        recipeOrder = list.map((r) => r.code)
        recipesError = ''
      } catch (e: any) { recipesError = e.message } finally { recipesLoading = false }
    }, wait)
    return () => clearTimeout(t)
  })
  const maxOf = (code: string) => recipes[code]?.maxCraftable
  const maxLabel = (code: string) => (maxOf(code) == null ? '' : ` — max ${maxOf(code)}`)
  const selectedRecipe = $derived(recipes[itemCode])
  // Default the quantity to the max the first time a recipe with a known max is picked.
  let defaultedFor = ''
  $effect(() => {
    const r = selectedRecipe
    if (kind === 'craft' && r && defaultedFor !== r.code) {
      defaultedFor = r.code
      if (r.maxCraftable > 0) quantity = r.maxCraftable
    }
  })
  /** Server order (craftable now first, then level desc); unknown codes keep catalog order at the end. */
  function byRecipeOrder<T extends { code: string }>(list: T[]): T[] {
    const idx = new Map(recipeOrder.map((c, i) => [c, i]))
    return [...list].sort((a, b) => (idx.get(a.code) ?? 1e9) - (idx.get(b.code) ?? 1e9))
  }

  const gatherTargets = $derived(keep((cat?.items ?? []).filter((i) => i.craftSkill === resource?.skill || i.craftSkill === 'cooking'),
    (i) => !why(i.level, skillOf(i.craftSkill)), targetItemCode))

  // "Buy from NPC" lists NPCs with a fixed map tile; event merchants use "Buy from event NPC".
  const permanentNpcs = $derived((cat?.npcs ?? []).filter((n) => n.permanent))
  const npc = $derived(permanentNpcs.find((n) => n.code === npcCode))
  const itemName = (code: string) => cat?.items.find((i) => i.code === code)?.name ?? code
  $effect(() => {
    if (!isBuyKind || !npcCode) { npcStock = []; return }
    const code = npcCode
    npcError = ''
    api.npcItems(code)
      .then((list) => { if (code === npcCode) npcStock = list.filter((i) => i.buyPrice != null) })
      .catch((e) => (npcError = e.message))
  })
  $effect(() => {
    if (!isBuyKind) return
    live.bankTick
    api.bank().then((b) => (bankQty = Object.fromEntries(b.map((i) => [i.code, i.quantity])))).catch(() => {})
    api.bankGold().then((g) => (bankGold = g.gold)).catch(() => {})
  })
  function pickNpc(code: string) {
    npcCode = code
    buyRows = [{ code: '', quantity: 1 }]
  }
  /** Affordable count from the bank (+ the assigned character's carried gold). */
  function maxBuy(code: string): number | null {
    const e = npcStock.find((i) => i.code === code)
    if (!e?.buyPrice) return null
    const funds = e.currency === 'gold'
      ? (bankGold == null ? null : bankGold + (who?.gold ?? 0))
      : (bankQty[e.currency] ?? 0)
    return funds == null ? null : Math.floor(funds / e.buyPrice)
  }

  function build(): TaskSpec | null {
    switch (kind) {
      case 'gather':
        if (!resource) return null
        return { kind, skill: resource.skill, resourceCode, resourceName: resource.name,
                 targetItemCode: targetItemCode || undefined, cookBeforeDeposit,
                 ...(gearFocus !== 'AUTO' ? { gearFocus } : {}) }
      case 'fight':
        if (!monsterCode) return null
        return { kind, monsterCode, equip, utilities, loadoutOptimized: equip.length > 0, ...dropOverrides() }
      case 'craft':
        if (!item?.craftSkill) return null
        return { kind, skill: item.craftSkill, itemCode, itemName: item.name, mode, targetQuantity: quantity, ...(mode === 'RECYCLE' && enhancedRecycle ? { enhancedRecycle: true } : {}) }
      case 'task_master':
        return { kind, taskType }
      case 'bank_withdraw':
      case 'inventory_deposit':
        return itemCode ? { kind, itemCode, quantity } : null
      case 'bank_recycle':
      case 'inventory_recycle':
        return itemCode ? { kind, itemCode, quantity, craftSkill: item?.craftSkill ?? craftSkill } : null
      case 'gold_deposit':
      case 'gold_withdraw':
        return { kind, quantity: Math.max(0, Math.floor(Number(goldQuantity) || 0)) }
      case 'npc_buy': {
        const items = buyRows.filter((r) => r.code && Number(r.quantity) > 0)
          .map((r) => ({ code: r.code, quantity: Math.floor(Number(r.quantity)) }))
        return npcCode && items.length ? { kind, npcCode, npcName: npc?.name ?? npcCode, items } : null
      }
      case 'event_npc': {
        const ev = activeEvent
        const buy = buyRows.filter((r) => r.code && Number(r.quantity) > 0)
          .map((r) => ({ code: r.code, quantity: Math.floor(Number(r.quantity)) }))
        return ev && buy.length ? { kind, eventCode: ev.code, npcCode: ev.contentCode, npcName: ev.name,
          map: { x: ev.x, y: ev.y, layer: ev.layer }, sell: [], buy } : null
      }
      case 'event_fight': {
        const ev = activeEvent
        return ev ? { kind, eventCode: ev.code, monsterCode: ev.contentCode, monsterName: eventMonster?.name ?? ev.name,
          map: { x: ev.x, y: ev.y, layer: ev.layer }, equip, utilities, ...dropOverrides() } : null
      }
    }
  }

  // Fight: ask the backend's gear optimizer (fight simulator) for the best loadout.
  let optimizing = $state(false)
  let optResult = $state('')
  async function optimize() {
    optimizing = true; optResult = ''
    try {
      const r = await api.simLoadout(character, monsterCode)
      equip = r.equip; utilities = r.utilities
      optResult = `Win rate ${(r.baselineWinRate * 100).toFixed(0)}% → ${(r.winRate * 100).toFixed(0)}% (${r.equip.length} gear, ${r.utilities.length} utility changes)`
    } catch (e: any) { optResult = e.message } finally { optimizing = false }
  }
</script>

<div class="row">
  <label>Type
    <select bind:value={kind}>
      {#each Object.entries(kinds) as [k, label]}<option value={k}>{label}</option>{/each}
    </select>
  </label>

  {#if catError}<span class="error">Catalog: {catError}</span>{/if}

  {#if kind === 'gather' || kind === 'fight' || kind === 'craft'}
    <label class="check" title="Include content above the character's level or in areas the account can't reach yet">
      <input type="checkbox" bind:checked={showAll} /> Show all
    </label>
  {/if}

  {#if kind === 'gather' || kind === 'craft'}
    <label>Skill
      <select bind:value={skillFilter}>
        <option value="">All skills</option>
        {#each skillOptions as s}<option value={s}>{s}</option>{/each}
      </select>
    </label>
  {/if}

  {#if kind === 'gather'}
    <label>Resource
      <select bind:value={resourceCode}>
        <option value="">— choose —</option>
        {#each resources as r}<option value={r.code}>{r.name} ({r.skill} {r.level}){why(r.level, skillOf(r.skill), r.reachable)}</option>{/each}
      </select>
    </label>
    <label>Craft into (optional)
      <select bind:value={targetItemCode}>
        <option value="">— just bank raw —</option>
        {#each gatherTargets as i}
          <option value={i.code}>{i.name} ({i.craftSkill} {i.level}){maxLabel(i.code)}{why(i.level, skillOf(i.craftSkill))}</option>
        {/each}
      </select>
    </label>
    {#if resource?.skill === 'fishing'}
      <label class="check"><input type="checkbox" bind:checked={cookBeforeDeposit} /> Cook before deposit</label>
    {/if}
    <label title="Which stat the gathering gear favours after speed. Auto: prospecting if the resource can drop an item from the Tool kit page's prospect list (or the character earns no XP there), otherwise wisdom.">Gear focus
      <select bind:value={gearFocus}>
        <option value="AUTO">Auto</option>
        <option value="PROSPECTING">Prospecting (drops)</option>
        <option value="WISDOM">Wisdom (XP)</option>
      </select>
    </label>
  {:else if kind === 'fight'}
    <label>Monster
      <select bind:value={monsterCode}>
        <option value="">— choose —</option>
        {#each monsters as m}<option value={m.code}>{m.name} (lv {m.level}{m.type !== 'normal' ? `, ${m.type}` : ''}){why(m.level, (who?.level ?? 0) + FIGHT_LEVEL_MARGIN, m.reachable)}</option>{/each}
      </select>
    </label>
    <button onclick={optimize} disabled={!character || !monsterCode || optimizing}
            title={character ? '' : 'Assign a character first'}>
      {optimizing ? 'Optimizing…' : 'Optimize gear'}
    </button>
    {#if optResult}<span class="muted">{optResult}</span>{/if}
  {:else if kind === 'craft'}
    <label>Item
      <select bind:value={itemCode}>
        <option value="">— choose —</option>
        {#each craftables as i}
          <option value={i.code} class:dim={maxOf(i.code) === 0}>{i.name} ({i.craftSkill} {i.level}){maxLabel(i.code)}{why(i.level, skillOf(i.craftSkill))}</option>
        {/each}
      </select>
    </label>
    <label>Mode
      <select bind:value={mode}><option value="BANK">Craft &amp; bank</option><option value="RECYCLE">Craft &amp; recycle (XP)</option></select>
    </label>
    {#if mode === 'RECYCLE'}
      <label class="check" title="Enhanced recycling spends the character's gold to recover more materials. Falls back to normal recycling when the character runs out of gold.">
        <input type="checkbox" bind:checked={enhancedRecycle} /> Enhanced recycle (costs gold)
      </label>
    {/if}
    <label title="Number of items to end up with. Recipes that make several items per craft (e.g. 4 cookies) need fewer craft actions.">Quantity (items){selectedRecipe ? ` (max ${selectedRecipe.maxCraftable})` : ''}
      <input type="number" min="1" bind:value={quantity} />
    </label>
    {#if (selectedRecipe?.yield ?? 1) > 1}
      <span class="muted">{selectedRecipe!.yield} per craft → {Math.ceil(quantity / selectedRecipe!.yield!)} craft{Math.ceil(quantity / selectedRecipe!.yield!) === 1 ? '' : 's'}</span>
    {/if}
    <button class="small" onclick={() => refreshNonce++} title="Recount materials" disabled={recipesLoading}>↻</button>
    {#if recipesError}<span class="error">Materials: {recipesError}</span>{/if}
  {:else if kind === 'task_master'}
    <label>Task type
      <select bind:value={taskType}><option value="monsters">Monsters</option><option value="items">Items</option></select>
    </label>
  {:else if kind === 'gold_deposit' || kind === 'gold_withdraw'}
    <label>Gold <input type="number" min="0" bind:value={goldQuantity} /></label>
    <span class="muted">0 = all{kind === 'gold_deposit'
      ? (who?.gold != null ? ` (${who.gold} carried)` : ' the character carries')
      : ' in the bank'}</span>
  {:else if kind === 'npc_buy'}
    <label>NPC
      <select value={npcCode} onchange={(e) => pickNpc((e.target as HTMLSelectElement).value)}>
        <option value="">— choose —</option>
        {#each permanentNpcs as n}<option value={n.code}>{n.name} ({n.type}){n.reachable ? '' : ' — locked'}</option>{/each}
      </select>
    </label>
    {#if npc && !npc.reachable}<span class="warn-inline">Tile not accessible yet (needs an achievement)</span>{/if}
    {#if npcError}<span class="error">NPC items: {npcError}</span>{/if}
  {:else if kind === 'event_npc' || kind === 'event_fight'}
    <label>Active event
      <select value={eventCode} onchange={(e) => pickEvent((e.target as HTMLSelectElement).value)}>
        <option value="">{eventChoices.length ? '— choose —' : `— no active ${eventType} event —`}</option>
        {#each eventChoices as e}<option value={e.code}>{e.name}{minutesLeft(e) != null ? ` (${minutesLeft(e)} min left)` : ''}</option>{/each}
      </select>
    </label>
    <button class="small" onclick={loadEvents} title="Refresh active events">↻</button>
    {#if kind === 'event_fight' && activeEvent}
      <button onclick={optimize} disabled={!character || optimizing}
              title={character ? '' : 'Assign a character first (otherwise it fights in its current gear)'}>
        {optimizing ? 'Optimizing…' : 'Optimize gear'}
      </button>
      {#if optResult}<span class="muted">{optResult}</span>{/if}
      {#if eventMonster?.type === 'boss'}
        <span class="warn-inline">Boss monsters need a party: use the Boss group tab instead.</span>
      {/if}
    {/if}
    {#if eventsError}<span class="error">Events: {eventsError}</span>{/if}
    {#if eventCode && !activeEvent && activeEvents.length}<span class="warn-inline">That event has ended</span>{/if}
    <span class="muted">The task ends when the event does.</span>
  {:else}
    <label>Item
      <select bind:value={itemCode}>
        <option value="">— choose —</option>
        {#each cat?.items ?? [] as i}<option value={i.code}>{i.name}</option>{/each}
      </select>
    </label>
    <label>Quantity <input type="number" min="1" bind:value={quantity} /></label>
    {#if (kind === 'bank_recycle' || kind === 'inventory_recycle') && !item?.craftSkill}
      <label>Workshop <select bind:value={craftSkill}>{#each SKILLS as s}<option>{s}</option>{/each}</select></label>
    {/if}
  {/if}
</div>

{#if isBuyKind && npcCode}
  <div class="small buy-rows">
    {#each buyRows as row, idx}
      {@const entry = npcStock.find((i) => i.code === row.code)}
      {@const max = maxBuy(row.code)}
      <div class="row">
        <label>Item
          <select bind:value={row.code}>
            <option value="">— choose —</option>
            {#each npcStock as s}<option value={s.code}>{itemName(s.code)} — {s.buyPrice} {s.currency}</option>{/each}
          </select>
        </label>
        <label>Quantity <input type="number" min="1" bind:value={row.quantity} /></label>
        {#if entry && max != null}
          <span class="muted" class:missing={row.quantity > max}>
            can afford {max} ({row.quantity * (entry.buyPrice ?? 0)} {entry.currency} needed)
          </span>
          {#if max > 0}<button class="small" onclick={() => (row.quantity = max)}>max</button>{/if}
        {/if}
        <button class="small" onclick={() => (buyRows = buyRows.filter((_, i) => i !== idx))}
                disabled={buyRows.length === 1}>✕</button>
      </div>
    {/each}
    <button class="small" onclick={() => (buyRows = [...buyRows, { code: '', quantity: 1 }])}>+ item</button>
    <span class="muted">Affordability counts the bank{who?.gold != null ? ` + ${character}'s gold` : ''}; purchases are banked.</span>
  </div>
{/if}

{#if kind === 'craft' && selectedRecipe}
  <div class="small ingredients">
    {#if quantity > selectedRecipe.maxCraftable}
      <div class="warn">Only {selectedRecipe.maxCraftable} craftable right now — the task will stop when materials run out.</div>
    {/if}
    {#each selectedRecipe.ingredients as ing}
      <span class:missing={ing.missing > 0}>
        {ing.code} {ing.have}/{ing.perCraft}{ing.missing > 0 ? ` — missing ${ing.missing}` : ''}
      </span>
    {/each}
    {#each selectedRecipe.npcBuy as b}
      <span class="muted">buys {b.quantity}× {b.item} from {b.npc} ({b.priceEach} {b.currency} each)</span>
    {/each}
    <span class="muted">({character ? `${character}'s inventory + bank` : 'bank only'})</span>
  </div>
{/if}

{#if isFightKind && fightDrops.length}
  <div class="small drops" title="Discarded drops are deleted when the inventory fills up instead of being banked. Gear, food, potions and tools are never deleted.">
    <span class="muted">Drops:</span>
    {#each fightDrops as d}
      <span class:dim-drop={dropFate(d) === 'discard'}>
        {itemName(d)}
        <select value={dropChoice[d] ?? ''} onchange={(e) => setDropChoice(d, (e.target as HTMLSelectElement).value)}>
          <option value="">default ({accountDiscards(d) ? 'discard' : 'bank'})</option>
          <option value="keep">keep</option>
          <option value="discard">discard</option>
        </select>
        <button class="link" onclick={() => keepOnly(d)} title="Keep this drop, discard all the others">keep only</button>
      </span>
    {/each}
  </div>
{/if}

{#if (kind === 'fight' || kind === 'event_fight') && (equip.length || utilities.length)}
  <div class="muted small">
    Loadout: {equip.map((e) => `${e.slot}=${e.itemCode}`).join(', ')}
    {utilities.map((u) => u.quantity > 0 ? `${u.slot}=${u.quantity}×${u.itemCode}` : `${u.slot}=unequip ${u.itemCode}`).join(', ')}
    <button onclick={() => { equip = []; utilities = [] }}>clear</button>
  </div>
{/if}

<style>
  .check { flex-direction: row; align-items: center; }
  .small { font-size: 12px; margin-top: 6px; }
  .ingredients { display: flex; flex-wrap: wrap; gap: 4px 14px; }
  .missing { color: #d9822b; }
  .warn { flex-basis: 100%; color: #d9822b; }
  option.dim { color: #888; }
  .buy-rows { display: flex; flex-direction: column; gap: 4px; align-items: flex-start; }
  .warn-inline { color: #d9822b; align-self: center; }
  .drops { display: flex; flex-wrap: wrap; gap: 4px 14px; align-items: center; }
  .dim-drop { text-decoration: line-through; color: #888; }
  .link { background: none; border: none; padding: 0 2px; color: inherit; text-decoration: underline; cursor: pointer; font-size: 11px; }
</style>

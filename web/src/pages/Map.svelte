<!--
  Map: the three layers with live character positions (from API responses the engine already
  makes, pushed over the SSE stream). View-only for now; the tile panel is where future
  actions ("send here", "gather here") would go.
-->
<script lang="ts">
  import { api } from '../lib/api'
  import { live } from '../lib/live.svelte'
  import { prefs, characterColor, textOn, initialsFor } from '../lib/prefs.svelte'
  import { imageUrl } from '../lib/images'
  import { travelOf } from '../lib/travel'
  import MapView from '../components/MapView.svelte'
  import type { CharacterDto, CharacterPosition, MapData, MapLayer, MapTile } from '../lib/types'

  const LAYERS: { id: MapLayer; label: string }[] = [
    { id: 'overworld', label: 'Overworld' }, { id: 'underground', label: 'Underground' }, { id: 'interior', label: 'Interior' },
  ]

  let data = $state<MapData | null>(null)
  let error = $state('')
  let characters = $state<CharacterDto[]>([])
  api.map().then((d) => (data = d)).catch((e) => (error = e.message))
  api.characters().then((c) => (characters = c)).catch(() => {})
  // Seed positions the stream hasn't sent yet (e.g. opened before the first update).
  api.positions().then((ps) => { for (const p of ps) if (!live.positions[p.character]) live.positions[p.character] = p }).catch(() => {})

  const names = $derived(characters.map((c) => c.name))
  const positions = $derived(Object.values(live.positions))
  const layerTiles = $derived(data?.tiles.filter((t) => t.layer === prefs.map.layer) ?? [])
  const layerPositions = $derived(positions.filter((p) => p.layer === prefs.map.layer))
  const countOn = (l: MapLayer) => positions.filter((p) => p.layer === l).length
  const tileAt = (layer: string, x: number, y: number) => data?.tiles.find((t) => t.layer === layer && t.x === x && t.y === y) ?? null

  let view = $state<MapView | null>(null)
  let selected = $state<MapTile | null>(null)
  let focus = $state<{ x: number; y: number; tick: number } | null>(null)
  let followed = $state<string | null>(null)

  function goTo(layer: MapLayer, x: number, y: number, select = false) {
    prefs.map.layer = layer
    focus = { x, y, tick: (focus?.tick ?? 0) + 1 }
    if (select) selected = tileAt(layer, x, y)
  }
  function focusCharacter(name: string) {
    const p = live.positions[name]
    if (p) goTo(p.layer, p.x, p.y, true)
  }
  function toggleFollow(name: string) {
    followed = followed === name ? null : name
    if (followed) focusCharacter(followed)
  }
  // Follow: re-center whenever the followed character's position changes.
  $effect(() => {
    if (!followed) return
    const p = live.positions[followed]
    if (p) { const t = setTimeout(() => goTo(p.layer, p.x, p.y), 0); return () => clearTimeout(t) }
  })

  // #/map?focus=Ront (from the Home cards) focuses that character once positions arrive.
  let pendingFocus = new URLSearchParams(location.hash.split('?')[1] ?? '').get('focus')
  $effect(() => {
    if (pendingFocus && data && live.positions[pendingFocus]) {
      const name = pendingFocus
      pendingFocus = null
      setTimeout(() => focusCharacter(name), 0)
    }
  })

  // ── Search ──
  let query = $state('')
  const results = $derived.by(() => {
    const q = query.trim().toLowerCase().replace(/\s+/g, '_')
    if (q.length < 2 || !data) return []
    return data.tiles.filter((t) => t.access !== 'blocked' &&
      (t.name.toLowerCase().replace(/\s+/g, '_').includes(q) || t.contentCode?.includes(q))).slice(0, 12)
  })

  const here = (t: MapTile) => positions.filter((p) => p.layer === t.layer && p.x === t.x && p.y === t.y)
  const placeName = (p: CharacterPosition) => tileAt(p.layer, p.x, p.y)?.name ?? '?'
  const CONTENT_IMAGE: Record<string, 'monsters' | 'resources' | 'npcs'> = { monster: 'monsters', resource: 'resources', npc: 'npcs' }

  // Sidebar "travelling" labels (1 s ticks only while someone is moving).
  let now = $state(Date.now())
  const anyMoving = $derived(positions.some((p) => p.reason === 'movement' && p.expiresAt && Date.parse(p.expiresAt) > now - 2000))
  $effect(() => {
    if (!anyMoving) return
    const t = setInterval(() => (now = Date.now()), 1000)
    return () => clearInterval(t)
  })

  let settingsOpen = $state(false)
  function resetStyle(name: string) { delete prefs.characterStyles[name]; prefs.characterStyles = { ...prefs.characterStyles } }
  function setStyle(name: string, patch: Partial<{ color: string; initials: string }>) {
    prefs.characterStyles[name] = { ...prefs.characterStyles[name], color: patch.color ?? characterColor(name), ...(patch.initials !== undefined ? { initials: patch.initials } : {}) }
  }
</script>

<div class="page">
  <div class="toolbar">
    <div class="tabs" role="tablist">
      {#each LAYERS as l (l.id)}
        <button role="tab" aria-selected={prefs.map.layer === l.id} class:active={prefs.map.layer === l.id}
                onclick={() => { prefs.map.layer = l.id; selected = null }}>
          {l.label} {#if countOn(l.id)}<span class="count">{countOn(l.id)}</span>{/if}
        </button>
      {/each}
    </div>
    <div class="search">
      <input bind:value={query} placeholder="Find a place (bank, copper, chicken…)" aria-label="Find a place" />
      {#if results.length}
        <div class="results panel">
          {#each results as t (t.id)}
            <button onclick={() => { goTo(t.layer, t.x, t.y, true); query = '' }}>
              {t.name} <span class="muted">{t.contentCode ?? ''} · {t.layer} ({t.x}, {t.y})</span>
            </button>
          {/each}
        </div>
      {/if}
    </div>
    <div class="controls">
      <label class="inline"><input type="checkbox" bind:checked={prefs.map.showContent} /> Content icons</label>
      <button onclick={() => view?.zoomBy(1 / 1.25)} title="Zoom out (−)">−</button>
      <button onclick={() => view?.zoomBy(1.25)} title="Zoom in (+)">+</button>
      <button onclick={() => view?.fit()}>Fit</button>
    </div>
  </div>
  {#if error}<p class="error">{error}</p>{/if}

  <div class="body">
    <div class="map">
      {#if data}
          <MapView bind:this={view} tiles={layerTiles} positions={layerPositions} {names} {selected} {focus}
                   onselect={(t) => (selected = t)} />
      {:else}
        <p class="muted">Loading map…</p>
      {/if}
    </div>

    <aside class="side">
      <section class="panel">
        <h4>Characters</h4>
        {#each characters as c (c.name)}
          {@const p = live.positions[c.name]}
          {@const s = live.workers[c.name]}
          {@const color = characterColor(c.name)}
          {@const trip = p ? travelOf(p, now) : null}
          <div class="char" class:followed={followed === c.name}>
            <button class="who" onclick={() => focusCharacter(c.name)} disabled={!p} title="Show on map">
              <span class="dot" style="background:{color}; color:{textOn(color)}">{initialsFor(c.name, names)}</span>
              <span class="grow">
                <strong>{c.name}</strong> <span class="muted small">{s?.state ?? ''}</span>
                <span class="muted small line">{p ? `${trip ? `→ ${placeName(p)} in ${trip.remaining}s` : placeName(p)} (${p.x}, ${p.y})${p.layer !== 'overworld' ? ` · ${p.layer}` : ''}` : 'Position unknown yet'}</span>
                <span class="small line">{s?.message ?? ''}</span>
              </span>
            </button>
            <button class="follow" class:active={followed === c.name} disabled={!p} onclick={() => toggleFollow(c.name)}
                    title="Keep the map centered on {c.name}">{followed === c.name ? 'Following' : 'Follow'}</button>
          </div>
        {/each}
      </section>

      {#if selected}
        {@const t = selected}
        <section class="panel">
          <div class="tile-head">
            <h4>{t.name}</h4>
            <button class="small-btn" onclick={() => (selected = null)} title="Close">✕</button>
          </div>
          <div class="muted small">({t.x}, {t.y}) · {t.layer}</div>
          {#if t.contentType}
            <div class="content-row">
              {#if t.contentCode && CONTENT_IMAGE[t.contentType]}<img src={imageUrl(CONTENT_IMAGE[t.contentType], t.contentCode)} alt="" width="40" height="40" />{/if}
              <span>{t.contentType.replace('_', ' ')}{t.contentCode ? `: ${t.contentCode}` : ''}</span>
            </div>
          {/if}
          {#if t.access === 'locked'}
            <div class="warn small">Locked{t.missing?.length ? `: needs ${t.missing.join(', ')}` : ''}</div>
          {:else if t.access === 'blocked'}
            <div class="muted small">Not walkable</div>
          {/if}
          {#if t.transition}
            <button class="link" onclick={() => goTo(t.transition!.layer, t.transition!.x, t.transition!.y, true)}>
              Leads to {t.transition.layer} ({t.transition.x}, {t.transition.y}) →</button>
          {/if}
          {#if here(t).length}<div class="small">Here: {here(t).map((p) => p.character).join(', ')}</div>{/if}
          <!-- Future: actions for this tile (send a character here, gather/fight here). -->
        </section>
      {/if}

      <details class="panel" bind:open={settingsOpen}>
        <summary>Map settings</summary>
        <p class="muted small">Marker color and initials per character (saved in this browser).</p>
        {#each characters as c (c.name)}
          <div class="style-row">
            <span class="name">{c.name}</span>
            <input type="color" value={characterColor(c.name)} oninput={(e) => setStyle(c.name, { color: e.currentTarget.value })} aria-label="{c.name} color" />
            <input class="initials" maxlength="3" placeholder={initialsFor(c.name, names)}
                   value={prefs.characterStyles[c.name]?.initials ?? ''} oninput={(e) => setStyle(c.name, { initials: e.currentTarget.value })} aria-label="{c.name} initials" />
            <button class="small-btn" onclick={() => resetStyle(c.name)}>Reset</button>
          </div>
        {/each}
      </details>

      {#if data}
        <p class="muted small">
          Map data from {data.dataDateMillis ? new Date(data.dataDateMillis).toLocaleDateString() : 'unknown date'}.
          Refresh <code>all_maps.json</code> at the start of each season.
        </p>
      {/if}
    </aside>
  </div>
</div>

<style>
  .page { display: flex; flex-direction: column; gap: 10px; height: calc(100vh - 90px); }
  .toolbar { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
  .tabs { display: flex; gap: 4px; }
  .tabs button.active { border-color: var(--accent); color: var(--accent); }
  .count { background: var(--accent); color: #0b1320; border-radius: 8px; padding: 0 6px; font-size: 11px; margin-left: 4px; }
  .search { position: relative; flex: 1; min-width: 220px; }
  .search input { width: 100%; box-sizing: border-box; }
  .results { position: absolute; top: calc(100% + 4px); left: 0; right: 0; z-index: 8; display: flex; flex-direction: column; gap: 2px; max-height: 320px; overflow-y: auto; }
  .results button { text-align: left; border: none; }
  .controls { display: flex; gap: 6px; align-items: center; }
  .inline { flex-direction: row; align-items: center; gap: 4px; }
  .body { flex: 1; display: grid; grid-template-columns: minmax(0, 1fr) 320px; gap: 12px; min-height: 0; }
  @media (max-width: 900px) { .body { grid-template-columns: 1fr; grid-template-rows: 60vh auto; } .page { height: auto; } }
  .map { min-height: 0; }
  .side { display: flex; flex-direction: column; gap: 10px; overflow-y: auto; min-height: 0; }
  h4 { margin: 0 0 6px; }
  .char { display: flex; gap: 6px; align-items: center; padding: 4px 0; border-bottom: 1px solid var(--border); }
  .char.followed { background: rgba(255, 255, 255, .03); }
  .who { flex: 1; display: flex; gap: 8px; align-items: center; text-align: left; border: none; background: none; padding: 2px; min-width: 0; }
  .dot { flex: none; width: 28px; height: 28px; border-radius: 50%; display: flex; align-items: center; justify-content: center;
    font-size: 11px; font-weight: 700; border: 2px solid rgba(255, 255, 255, .85); }
  .grow { display: flex; flex-direction: column; min-width: 0; }
  .line { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .follow { font-size: 12px; padding: 2px 8px; }
  .follow.active { border-color: var(--accent); color: var(--accent); }
  .tile-head { display: flex; justify-content: space-between; align-items: center; }
  .content-row { display: flex; gap: 8px; align-items: center; margin: 6px 0; }
  .content-row img { image-rendering: pixelated; }
  .link { border: none; background: none; color: var(--accent); padding: 0; text-align: left; }
  .style-row { display: grid; grid-template-columns: 1fr 40px 56px auto; gap: 6px; align-items: center; margin: 4px 0; }
  .style-row input[type='color'] { width: 40px; height: 28px; padding: 0; }
  .initials { width: 56px; }
  .small { font-size: 12px; }
  .small-btn { padding: 1px 8px; font-size: 12px; }
  .warn { color: var(--warn); }
  summary { cursor: pointer; }
</style>

<!--
  Pan/zoom map of one layer: tile images, content icons, character markers, and an empty effects
  layer reserved for future animations (moves over the cooldown, gathering, bank, fights).
  Tile hit-testing is computed from the pointer position, so tiles need no event handlers.
-->
<script lang="ts">
  import { untrack } from 'svelte'
  import { imageUrl } from '../lib/images'
  import { travelOf } from '../lib/travel'
  import { prefs, characterColor, textOn, initialsFor } from '../lib/prefs.svelte'
  import type { CharacterPosition, MapTile } from '../lib/types'

  let { tiles, positions, names, selected = null, focus = null, onselect }: {
    tiles: MapTile[]
    positions: CharacterPosition[]
    /** All character names (for unique initials). */
    names: string[]
    selected?: MapTile | null
    /** Center the view here whenever `tick` changes. */
    focus?: { x: number; y: number; tick: number } | null
    onselect: (t: MapTile | null) => void
  } = $props()

  const BASE = 64
  const MIN_ZOOM = 0.25
  const MAX_ZOOM = 3

  const bounds = $derived.by(() => {
    const xs = tiles.map((t) => t.x), ys = tiles.map((t) => t.y)
    return xs.length ? { minX: Math.min(...xs), maxX: Math.max(...xs), minY: Math.min(...ys), maxY: Math.max(...ys) }
      : { minX: 0, maxX: 0, minY: 0, maxY: 0 }
  })
  const byCoord = $derived(new Map(tiles.map((t) => [`${t.x},${t.y}`, t])))
  const s = $derived(BASE * prefs.map.zoom)

  let viewport = $state<HTMLDivElement | null>(null)
  let tx = $state(0)
  let ty = $state(0)
  let placed = false

  const px = (x: number) => (x - bounds.minX) * s
  const py = (y: number) => (y - bounds.minY) * s

  export function fit() {
    if (!viewport || !tiles.length) return
    const w = viewport.clientWidth, h = viewport.clientHeight
    const cols = bounds.maxX - bounds.minX + 1, rows = bounds.maxY - bounds.minY + 1
    prefs.map.zoom = clampZoom(Math.min(w / (cols * BASE), h / (rows * BASE)))
    const size = BASE * prefs.map.zoom
    tx = (w - cols * size) / 2
    ty = (h - rows * size) / 2
  }
  function center(x: number, y: number) {
    if (!viewport) return
    tx = viewport.clientWidth / 2 - (px(x) + s / 2)
    ty = viewport.clientHeight / 2 - (py(y) + s / 2)
  }
  const clampZoom = (z: number) => Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, z))
  export function zoomBy(f: number, cx?: number, cy?: number) {
    if (!viewport) return
    const ox = cx ?? viewport.clientWidth / 2, oy = cy ?? viewport.clientHeight / 2
    const old = prefs.map.zoom, next = clampZoom(old * f)
    tx = ox - (ox - tx) * (next / old)
    ty = oy - (oy - ty) * (next / old)
    prefs.map.zoom = next
  }

  // First layout: fit the layer once the viewport has a size.
  $effect(() => { if (viewport && tiles.length && !placed) { placed = true; untrack(fit) } })
  $effect(() => { const f = focus; if (f) untrack(() => center(f.x, f.y)) })

  // ── Pointer: drag to pan, click to select, hover for a tooltip ──
  let drag: { x: number; y: number; tx: number; ty: number; moved: boolean } | null = null
  let hover = $state<{ tile: MapTile; x: number; y: number } | null>(null)
  function tileAt(e: PointerEvent): MapTile | null {
    const r = viewport!.getBoundingClientRect()
    const x = Math.floor((e.clientX - r.left - tx) / s) + bounds.minX
    const y = Math.floor((e.clientY - r.top - ty) / s) + bounds.minY
    return byCoord.get(`${x},${y}`) ?? null
  }
  function down(e: PointerEvent) {
    if (e.button !== 0) return
    drag = { x: e.clientX, y: e.clientY, tx, ty, moved: false }
    viewport?.setPointerCapture(e.pointerId)
  }
  function move(e: PointerEvent) {
    if (drag) {
      const dx = e.clientX - drag.x, dy = e.clientY - drag.y
      if (Math.abs(dx) + Math.abs(dy) > 4) drag.moved = true
      if (drag.moved) { tx = drag.tx + dx; ty = drag.ty + dy; hover = null; return }
    }
    const t = tileAt(e)
    const r = viewport!.getBoundingClientRect()
    hover = t ? { tile: t, x: e.clientX - r.left, y: e.clientY - r.top } : null
  }
  function up(e: PointerEvent) {
    if (drag && !drag.moved) onselect(tileAt(e))
    drag = null
  }
  function wheel(e: WheelEvent) {
    e.preventDefault()
    const r = viewport!.getBoundingClientRect()
    zoomBy(e.deltaY < 0 ? 1.15 : 1 / 1.15, e.clientX - r.left, e.clientY - r.top)
  }
  function key(e: KeyboardEvent) {
    const step = 80
    if (e.key === '+' || e.key === '=') zoomBy(1.2)
    else if (e.key === '-') zoomBy(1 / 1.2)
    else if (e.key === 'ArrowLeft') tx += step
    else if (e.key === 'ArrowRight') tx -= step
    else if (e.key === 'ArrowUp') ty += step
    else if (e.key === 'ArrowDown') ty -= step
    else return
    e.preventDefault()
  }

  // ── Travel ("flight tracker"): moving characters glide from their last tile over the cooldown ──
  let now = $state(Date.now())
  const mayTravel = $derived(positions.some((p) => p.reason === 'movement' && p.expiresAt && Date.parse(p.expiresAt) > now - 2000))
  $effect(() => {
    if (!mayTravel) return
    const t = setInterval(() => (now = Date.now()), 200)
    return () => clearInterval(t)
  })
  const travelling = $derived(positions.flatMap((p) => { const t = travelOf(p, now); return t ? [{ p, t }] : [] }))
  const moving = $derived(new Set(travelling.map((m) => m.p.character)))
  const centre = (v: number, min: number) => (v - min) * s + s / 2

  // ── Markers: characters grouped per tile ──
  const groups = $derived.by(() => {
    const m = new Map<string, CharacterPosition[]>()
    for (const p of positions) {
      if (moving.has(p.character)) continue
      const k = `${p.x},${p.y}`
      m.set(k, [...(m.get(k) ?? []), p])
    }
    return [...m.values()].map((list) => list.sort((a, b) => a.character.localeCompare(b.character)))
  })

  const CONTENT_IMAGE: Record<string, 'monsters' | 'resources' | 'npcs'> = { monster: 'monsters', resource: 'resources', npc: 'npcs' }
  const CONTENT_BADGE: Record<string, string> = {
    bank: '🏦', workshop: '⚒', grand_exchange: '💱', tasks_master: '📜', raid: '☠',
  }
  const label = (t: MapTile) => t.contentCode ? `${t.name} · ${t.contentType}: ${t.contentCode}` : t.name
</script>

<!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions -->
<div class="viewport" bind:this={viewport} tabindex="0" role="application" aria-label="Map"
     onpointerdown={down} onpointermove={move} onpointerup={up} onpointerleave={() => (hover = null)}
     onwheel={wheel} onkeydown={key}>
  <div class="world" style="transform: translate({tx}px, {ty}px)">
    <div class="tiles">
      {#each tiles as t (t.id)}
        <div class="tile {t.access}" class:selected={selected?.id === t.id}
             style="left:{px(t.x)}px; top:{py(t.y)}px; width:{s}px; height:{s}px">
          <img src={imageUrl('maps', t.skin)} alt="" draggable="false" loading="lazy" />
          {#if prefs.map.showContent && t.contentType && t.contentCode}
            {#if CONTENT_IMAGE[t.contentType]}
              <img class="content" src={imageUrl(CONTENT_IMAGE[t.contentType], t.contentCode)} alt="" draggable="false" loading="lazy" />
            {:else if CONTENT_BADGE[t.contentType]}
              <span class="badge-icon" style="font-size:{Math.max(10, s * 0.32)}px">{CONTENT_BADGE[t.contentType]}</span>
            {/if}
          {/if}
          {#if t.access === 'locked'}<span class="lock" style="font-size:{Math.max(9, s * 0.22)}px">🔒</span>{/if}
        </div>
      {/each}
    </div>

    <div class="markers">
      {#each groups as g (g[0].character)}
        {@const crowded = g.length > 2}
        {@const cols = g.length === 1 ? 1 : 2}
        {@const size = g.length === 1 ? s * 0.62 : crowded ? s * (g.length > 4 ? 0.3 : 0.38) : s * 0.44}
        <div class="group" style="left:{px(g[0].x)}px; top:{py(g[0].y)}px; width:{s}px; height:{s}px;
             grid-template-columns: repeat({cols}, {size}px)">
          {#each g as p (p.character)}
            {@const color = characterColor(p.character)}
            <div class="marker" title={p.character} style="width:{size}px; height:{size}px; background:{color}; color:{textOn(color)};
                 font-size:{Math.max(8, size * 0.42)}px">
              {#if !crowded && p.skin}
                <img src={imageUrl('characters', p.skin)} alt={p.character} draggable="false" />
              {:else}
                {initialsFor(p.character, names)}
              {/if}
            </div>
          {/each}
        </div>
      {/each}
    </div>

    <!-- Action animations. Travel now; gathering, bank and fight effects can join this layer later. -->
    <div class="effects">
      {#if travelling.length}
        {@const w = (bounds.maxX - bounds.minX + 1) * s}
        {@const h = (bounds.maxY - bounds.minY + 1) * s}
        <svg class="paths" width={w} height={h}>
          {#each travelling as { p } (p.character)}
            {@const color = characterColor(p.character)}
            <line x1={centre(p.fromX!, bounds.minX)} y1={centre(p.fromY!, bounds.minY)} x2={centre(p.x, bounds.minX)} y2={centre(p.y, bounds.minY)}
                  stroke={color} stroke-width={Math.max(2, s * 0.05)} stroke-dasharray="{s * 0.15} {s * 0.1}" stroke-linecap="round" opacity=".9" />
            <circle cx={centre(p.x, bounds.minX)} cy={centre(p.y, bounds.minY)} r={s * 0.3} fill="none" stroke={color}
                    stroke-width={Math.max(2, s * 0.04)} opacity=".8" />
          {/each}
        </svg>
        {#each travelling as { p, t } (p.character)}
          {@const color = characterColor(p.character)}
          {@const size = s * 0.5}
          {@const cx = centre(t.fromX + (p.x - t.fromX) * t.progress, bounds.minX)}
          {@const cy = centre(t.fromY + (p.y - t.fromY) * t.progress, bounds.minY)}
          <div class="marker travel" title="{p.character} → ({p.x}, {p.y}), {t.remaining}s"
               style="left:{cx - size / 2}px; top:{cy - size / 2}px; width:{size}px; height:{size}px; background:{color};
                      color:{textOn(color)}; font-size:{Math.max(8, size * 0.42)}px">
            {#if p.skin}<img src={imageUrl('characters', p.skin)} alt={p.character} draggable="false" />{:else}{initialsFor(p.character, names)}{/if}
          </div>
        {/each}
      {/if}
    </div>
  </div>

  {#if hover}
    <div class="tooltip" style="left:{hover.x + 14}px; top:{hover.y + 14}px">
      <strong>{label(hover.tile)}</strong>
      <span class="muted">({hover.tile.x}, {hover.tile.y}){hover.tile.access !== 'open' ? ` · ${hover.tile.access}` : ''}</span>
    </div>
  {/if}
</div>

<style>
  .viewport {
    position: relative; overflow: hidden; width: 100%; height: 100%; background: #0b0e13;
    cursor: grab; touch-action: none; user-select: none; border-radius: 8px; outline: none;
  }
  .viewport:active { cursor: grabbing; }
  .world { position: absolute; left: 0; top: 0; will-change: transform; }
  .tiles, .markers, .effects { position: absolute; left: 0; top: 0; }
  .markers, .effects { pointer-events: none; }
  .tile { position: absolute; }
  .tile > img:first-child { width: 100%; height: 100%; display: block; image-rendering: pixelated; }
  .tile.locked > img:first-child { filter: grayscale(.7) brightness(.55); }
  .tile.selected { outline: 2px solid var(--accent); outline-offset: -2px; z-index: 1; }
  .content { position: absolute; left: 18%; top: 18%; width: 64%; height: 64%; image-rendering: pixelated; pointer-events: none; }
  .badge-icon { position: absolute; left: 50%; top: 50%; transform: translate(-50%, -50%); filter: drop-shadow(0 0 2px #000); }
  .lock { position: absolute; right: 3px; top: 2px; }
  .group {
    position: absolute; display: grid; align-content: center; justify-content: center; gap: 2px;
    transition: left .4s ease, top .4s ease;
  }
  .marker {
    border-radius: 50%; border: 2px solid rgba(255, 255, 255, .9); box-shadow: 0 1px 4px rgba(0, 0, 0, .6);
    display: flex; align-items: center; justify-content: center; font-weight: 700; overflow: hidden; box-sizing: border-box;
  }
  .travel { position: absolute; transition: left .2s linear, top .2s linear; z-index: 2; }
  .paths { position: absolute; left: 0; top: 0; overflow: visible; }
  .marker img { width: 100%; height: 100%; object-fit: cover; object-position: top; image-rendering: pixelated; }
  .tooltip {
    position: absolute; z-index: 3; pointer-events: none; background: var(--panel); border: 1px solid var(--border);
    border-radius: 6px; padding: 4px 8px; font-size: 12px; display: flex; flex-direction: column; white-space: nowrap;
  }
</style>

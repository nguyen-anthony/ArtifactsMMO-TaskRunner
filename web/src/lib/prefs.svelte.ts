/** Small UI preferences kept in this browser (localStorage). */
import type { MapLayer } from './types'

const KEY = 'ui-prefs'

export interface CharacterStyle { color: string; initials?: string }

type Prefs = {
  bankTileSize: 48 | 64
  /** Map marker background color (and optional initials) per character. */
  characterStyles: Record<string, CharacterStyle>
  map: { layer: MapLayer; zoom: number; showContent: boolean }
}

const defaults: Prefs = {
  bankTileSize: 64,
  characterStyles: {
    Ront: { color: '#2f6fdf' },
    Shella: { color: '#8b4fd8' },
    Reila: { color: '#111111' },
    Olivia: { color: '#7a4a24' },
    Shuckle: { color: '#2e9e4f' },
  },
  map: { layer: 'overworld', zoom: 1, showContent: true },
}

function load(): Prefs {
  try {
    const saved = JSON.parse(localStorage.getItem(KEY) ?? '{}')
    return { ...defaults, ...saved, map: { ...defaults.map, ...saved.map },
      characterStyles: { ...defaults.characterStyles, ...saved.characterStyles } }
  } catch { return structuredClone(defaults) }
}

export const prefs = $state<Prefs>(load())

$effect.root(() => {
  $effect(() => { localStorage.setItem(KEY, JSON.stringify(prefs)) })
})

const FALLBACK = ['#c2410c', '#0e7490', '#be185d', '#4d7c0f', '#6d28d9']

/** A character's marker color (configured, else a stable fallback). */
export function characterColor(name: string): string {
  return prefs.characterStyles[name]?.color ?? FALLBACK[[...name].reduce((h, c) => h + c.charCodeAt(0), 0) % FALLBACK.length]
}

/** Black or white text, whichever reads better on [hex]. */
export function textOn(hex: string): string {
  const n = parseInt(hex.replace('#', ''), 16)
  const lum = (0.299 * ((n >> 16) & 255) + 0.587 * ((n >> 8) & 255) + 0.114 * (n & 255)) / 255
  return lum > 0.6 ? '#111' : '#fff'
}

/**
 * Two-letter initials unique across [names]: the first letter plus the first later letter that
 * tells it apart (Shella "Se", Shuckle "Su", Ront "Ro", Reila "Re"). Configured initials win.
 */
export function initialsFor(name: string, names: string[]): string {
  const custom = prefs.characterStyles[name]?.initials?.trim()
  if (custom) return custom.slice(0, 3)
  const others = names.filter((n) => n !== name)
  for (let k = 1; k < name.length; k++) {
    const code = name[0].toUpperCase() + name[k].toLowerCase()
    if (!others.some((o) => o.length > k && o[0].toUpperCase() + o[k].toLowerCase() === code)) return code
  }
  return name.slice(0, 2)
}

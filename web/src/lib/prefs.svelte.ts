/** Small UI preferences kept in this browser (localStorage). */
const KEY = 'ui-prefs'

type Prefs = { bankTileSize: 48 | 64 }
const defaults: Prefs = { bankTileSize: 64 }

function load(): Prefs {
  try { return { ...defaults, ...JSON.parse(localStorage.getItem(KEY) ?? '{}') } } catch { return { ...defaults } }
}

export const prefs = $state<Prefs>(load())

$effect.root(() => {
  $effect(() => { localStorage.setItem(KEY, JSON.stringify(prefs)) })
})

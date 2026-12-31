/** Game images, served and disk-cached by our backend (never fetched from the game by the browser). */
export const imageUrl = (kind: 'items' | 'monsters' | 'resources' | 'npcs' | 'characters' | 'effects' | 'maps', code: string) =>
  `/api/images/${kind}/${code}.png`

export const itemImage = (code: string) => imageUrl('items', code)

/** Bank grid categories, from the catalog item `type`. */
export const ITEM_CATEGORIES = ['Resources', 'Food', 'Potions', 'Gear', 'Other'] as const
export type ItemCategory = (typeof ITEM_CATEGORIES)[number]

const GEAR = new Set(['weapon', 'helmet', 'body_armor', 'leg_armor', 'boots', 'shield', 'ring', 'amulet', 'artifact', 'rune', 'bag'])

export function itemCategory(type: string | undefined): ItemCategory {
  if (type === 'resource') return 'Resources'
  if (type === 'consumable') return 'Food'
  if (type === 'utility') return 'Potions'
  if (type && GEAR.has(type)) return 'Gear'
  return 'Other'
}

/** 1234 -> "1.2k", 1500000 -> "1.5M". */
export function shortQty(n: number): string {
  if (n < 1000) return String(n)
  if (n < 1_000_000) return `${+(n / 1000).toFixed(n < 10_000 ? 1 : 0)}k`
  return `${+(n / 1_000_000).toFixed(1)}M`
}

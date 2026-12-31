/**
 * In-progress moves for the map's "flight tracker": a `movement` action carries where the
 * character came from and its cooldown window, so its marker can glide from A to B over it.
 *
 * Clock skew: the game's timestamps and the browser clock can disagree, so a move's start is
 * placed on the browser clock as "when we received it, minus how far into the cooldown the
 * server already was" (both of those come from server clocks).
 */
import type { CharacterPosition } from './types'

export interface Travel {
  fromX: number
  fromY: number
  /** 0..1 along the path. */
  progress: number
  /** Seconds until arrival. */
  remaining: number
}

export function travelOf(p: CharacterPosition, now: number): Travel | null {
  if (p.reason !== 'movement' || p.fromX == null || p.fromY == null) return null
  if (p.fromLayer && p.fromLayer !== p.layer) return null // transitions/teleports jump
  if (p.fromX === p.x && p.fromY === p.y) return null
  const started = p.startedAt ? Date.parse(p.startedAt) : NaN
  const expires = p.expiresAt ? Date.parse(p.expiresAt) : NaN
  const total = expires - started
  if (!(total > 0)) return null
  const lag = Math.max(0, p.updatedAtMillis - started)
  const start = (p.receivedAtMillis ?? p.updatedAtMillis) - lag
  const progress = (now - start) / total
  if (progress >= 1 || progress < 0) return null
  return { fromX: p.fromX, fromY: p.fromY, progress, remaining: Math.ceil((total - (now - start)) / 1000) }
}

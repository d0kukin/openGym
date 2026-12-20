// Read-only projection. Stable row ids come from watch-sync's existing assignment of sid.
// An index alone can refer to another exercise after a reorder.
import type { Workout, SetRow } from '../types/model.ts'
import { isLiveWorkout } from '../lib/phone-workout.js'
import { isPaused } from '../lib/workout-pause.js'

export type Diary = {
  ready: boolean
  tourSandbox?: boolean
  S: { active?: Workout | null, workouts: { id: string }[] }
}
export type Timer = {
  forIdx?: number
  forSet?: number
  endsAt?: number
  kind?: string
  ready?: boolean
  paused?: boolean
} | null
export type Target = { setId?: string, side?: 'L' | 'R' }
export type Marker = Target & { kind: 'set' | 'undo_set' | 'pause' | 'resume' | 'rest_start' | 'rest_adjust' | 'rest_end' | 'note' }

export function liveWorkout(state: Diary) {
  const a = state.S.active
  return state.ready && a && !a.imported && isLiveWorkout(a, { tourSandbox: !!state.tourSandbox }) ? a : null
}

const sides = ['L', 'R'] as const
const setId = (row?: SetRow) => typeof row?.sid === 'string' && row.sid ? row.sid : undefined
const sideOf = (row?: SetRow): Target['side'] => row?.side === 'L' || row?.side === 'R' ? row.side : undefined

// A timed side has a separate row. A unilateral reps row has two independent ticks and
// a derived done flag. Count the limbs only, so removing it undoes exactly those ticks.
function completed(workout: Workout) {
  const ticks = new Map<string, Target>()
  for (const entry of workout.entries) for (const row of entry?.sets || []) {
    const id = setId(row)
    if (!id) continue
    if (row.sides) {
      for (const side of sides) {
        if (row.sides[side]?.done === true) ticks.set(id + ':' + side, { setId: id, side })
      }
    } else if (row.done === true) {
      const side = sideOf(row)
      ticks.set(id + ':' + (side || ''), { setId: id, side })
    }
  }
  return ticks
}

export function workoutMarkers(before: Workout, after: Workout): Marker[] {
  if (before.id !== after.id) return []
  const markers: Marker[] = []
  if (isPaused(before) !== isPaused(after)) markers.push({ kind: isPaused(after) ? 'pause' : 'resume' })
  if (before.entries === after.entries) return markers
  const old = completed(before), next = completed(after)
  // Deleting a row or an entire exercise removes its ticks too. The diary's Undo restores
  // the same sid, which must then appear as a fresh tick after its undo_set.
  for (const [key, target] of old) if (!next.has(key)) markers.push({ kind: 'undo_set', ...target })
  for (const [key, target] of next) if (!old.has(key)) markers.push({ kind: 'set', ...target })
  return markers
}

// The short switch between sides is not a rest. Freeze the row and last completed side at
// the start, including when a timer outlives its row. A tick or +15s keeps the same rest.
export function restRunning(timer: Timer) {
  return !!timer && timer.kind !== 'switch' && !timer.ready && !timer.paused
}

export function restTarget(active: Workout, timer: Timer, last: Target | null): Target {
  if (timer?.forIdx == null || timer.forSet == null) return {}
  const row = active.entries[timer.forIdx]?.sets?.[timer.forSet]
  const id = setId(row)
  if (!id) return {}
  return { setId: id, side: sideOf(row) ?? (last?.setId === id ? last.side : undefined) }
}

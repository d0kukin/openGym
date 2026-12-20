// The Lab inventory and read-only comparison. These tests never apply patches to the diary.
import { expect, it } from 'vitest'
import { CARDS, directory } from '../lib/integrations.js'
import { hrFromSamples } from '../lib/heart-rate.js'
import { liveHrPatches } from '../lib/phone-workout.js'
import { restAfterSet } from '../lib/supersetFlow.js'

it('exposes only local integrations on Android Lab with all modules enabled', () => {
  const ids = (ctx: object) => directory(ctx).flatMap(group => group.cards.map(card => card.id))
  const phone = { mobile: true, health: { status: 'available' } }
  const android = { ...phone, platform: 'android' }
  expect(ids({ ...android, offline: true })).toEqual(['health-connect', 'files', 'csv'])
  expect(ids({ ...android, offline: true, mod: (id: string) => id !== 'health' })).toEqual(['files', 'csv'])
  const server = { mobile: false, user: {}, admin: true, coach: true, tokens: true, offered: ['strava', 'webhook'] }
  expect(new Set([...ids(android), ...ids({ ...phone, platform: 'ios' }), ...ids(server)]))
    .toEqual(new Set(CARDS.map(card => card.id)))
})

it('runs a rest timer after the first of two sets, but skips it at the end of the workout', () => {
  expect(restAfterSet({ unitDone: false, lastUnit: true })).toBe(true)
  expect(restAfterSet({ unitDone: true, lastUnit: true })).toBe(false)
})

it('keeps the observed rest out of a short second set when using timer boundaries', () => {
  // Both sets are marked as 10 reps. Only 15 seconds elapsed after the timer ended.
  const sets = [30000, 95000].map(at => ({ done: true, at, r: 10 }))
  const workout = { id: 'w', start: 1, end: 96000, entries: [{ id: '3948', sets }] }
  const samples = Array.from({ length: 95 }, (_, i) => [(i + 1) * 1000, i < 30 ? 100 : i < 80 ? 120 : 90])
  const options = { from: workout.start, rests: { '0:0': { from: 30000, to: 80000 } } }
  const copy = structuredClone(workout)
  const measured = liveHrPatches(workout, samples, options)
  expect(measured.map(p => p.fields)).toStrictEqual([
    { hr: { avg: 100, max: 100 }, restHr: { avg: 120, max: 120 } },
    { hr: { avg: 90, max: 90 } },
  ])
  expect(hrFromSamples(workout, samples).sets.get('0:1').hr).toEqual({ avg: 105, max: 120 })
  expect(workout).toStrictEqual(copy)
  expect(liveHrPatches(workout, [], options)).toEqual([])
  // Apply to a throwaway copy only. Existing readings must survive a repeated pass.
  for (const patch of measured) Object.assign(copy.entries[0]!.sets[patch.where.setIdx]!, patch.fields)
  expect(liveHrPatches(copy, samples, options)).toEqual([])
})

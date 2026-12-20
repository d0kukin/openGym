import { afterEach, describe, it, expect, vi } from 'vitest'
import { createRecorder } from './recorder.ts'
import { reading, duration, value } from './display.ts'
import { workoutMarkers } from './workout.ts'

const idle = { selected: true, autoStart: true, state: 'idle', elapsedMs: 0, packets: 0, rrCount: 0 }
const active = { ...idle, mode: 'workout', workoutId: 'A', sessionId: 'log-A', state: 'recording', bpm: 105, ageMs: 100 }
const workout = (id = 'A', set = { sid: 's' }) => ({ id, start: 123, entries: [{ id: 'e', sets: [set] }] })

function store(initial) {
  const listeners = new Set()
  let state = initial
  return {
    getState: () => state,
    subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn) },
    set(next) { const prev = state; state = next; listeners.forEach(fn => fn(next, prev)) },
  }
}

let recorder
afterEach(() => { recorder?.dispose(); vi.useRealTimers() })

function fixture(initial = idle, session = null, timer = null) {
  const diary = store({ ready: true, S: { active: session, workouts: [] } })
  const ui = store({ timer })
  const page = Object.assign(new EventTarget(), { hidden: false })
  let snapshot = initial
  const plugin = {
    snapshot: vi.fn(async () => snapshot),
    start: vi.fn(async args => {
      const sessionId = 'log-' + (args.workoutId || 'test')
      snapshot = { ...idle, ...args, state: 'connecting', sessionId }
      return { sessionId }
    }),
    stop: vi.fn(async ({ sessionId }) => { if (snapshot.sessionId === sessionId) snapshot = idle }),
    mark: vi.fn(async ({ kind }) => {
      if (kind === 'pause' || kind === 'resume') snapshot = { ...snapshot, state: kind === 'pause' ? 'paused' : 'recording' }
    }),
  }
  recorder = createRecorder(plugin, diary, ui, page)
  return {
    plugin, page, diary,
    set: (active, workouts = [], extra = {}) => diary.set({ ready: true, S: { active, workouts }, ...extra }),
    timer: t => ui.set({ timer: t }),
    // Drain the same command queue as the UI. A no-op has no effect on the native journal.
    drain: () => recorder.command('test', async () => {}),
    marks: () => plugin.mark.mock.calls.map(([m]) => m),
  }
}

describe('Lab session boundaries', () => {
  it('does not infer a new workout from boot, a restore, an import, or returning to the foreground', async () => {
    const f = fixture(idle, workout())
    f.set(null)
    f.set(workout('B'))
    f.page.dispatchEvent(new Event('visibilitychange'))
    await f.drain()
    expect(f.plugin.start).not.toHaveBeenCalled()
  })

  it('requires a visible, opted-in, local live start with a selected device', async () => {
    const f = fixture()
    for (const fields of [{ backfill: {} }, { editingWorkoutId: 'B' }, { imported: true }, { pausedAt: 12 }]) {
      f.set({ ...workout(), ...fields })
      await recorder.newWorkout()
    }
    f.set(workout(), [], { tourSandbox: true })
    await recorder.newWorkout()
    f.set(workout(), [], { ready: false })
    await recorder.newWorkout()
    f.set(workout())
    f.page.hidden = true
    await recorder.newWorkout()
    f.page.hidden = false
    expect(f.plugin.start).not.toHaveBeenCalled()
    await recorder.newWorkout()
    await recorder.newWorkout()
    expect(f.plugin.start.mock.calls).toEqual([[{ mode: 'workout', workoutId: 'A', automatic: true }]])
  })

  it.each([{ autoStart: false }, { selected: false }])('honours %j', async patch => {
    const f = fixture({ ...idle, ...patch }, workout())
    await recorder.newWorkout()
    expect(f.plugin.start).not.toHaveBeenCalled()
  })

  it('keeps a standalone check independent from workouts and stops it explicitly', async () => {
    const f = fixture()
    await recorder.start()
    f.set(workout())
    await recorder.newWorkout()
    f.set(null)
    await f.drain()
    expect(f.plugin.start.mock.calls).toEqual([[{ mode: 'test' }]])
    expect(f.plugin.stop).not.toHaveBeenCalled()
    await recorder.stop('log-test')
    expect(f.plugin.stop).toHaveBeenCalledWith({ sessionId: 'log-test', reason: 'manual' })
  })

  it('serializes a cancellation arriving during start, before the next workout', async () => {
    const f = fixture(idle, workout())
    let release
    const original = f.plugin.start.getMockImplementation()
    f.plugin.start.mockImplementationOnce(args => new Promise(resolve => { release = () => resolve(original(args)) }))
    const pending = recorder.newWorkout()
    await vi.waitFor(() => expect(release).toBeTypeOf('function'))
    f.set(null)
    f.set(workout('B'))
    const next = recorder.newWorkout()
    release()
    await Promise.all([pending, next])
    expect(f.plugin.stop.mock.calls).toEqual([[{ sessionId: 'log-A', reason: 'cancel' }]])
    expect(recorder.read().snapshot.sessionId).toBe('log-B')
  })

  it('attaches to a native session, tracks pauses and ends it when the matching workout is saved', async () => {
    const f = fixture(active, workout())
    await f.drain()
    f.set({ ...workout(), pausedAt: 5000 })
    f.set(workout())
    f.set(null, [workout()])
    await f.drain()
    expect(f.plugin.start).not.toHaveBeenCalled()
    expect(f.marks()).toEqual([{ kind: 'pause', sessionId: 'log-A' }, { kind: 'resume', sessionId: 'log-A' }])
    expect(f.plugin.stop.mock.calls).toEqual([[{ sessionId: 'log-A', reason: 'finish' }]])
  })

  it.each([
    ['recording', true, 'pause'], ['paused', false, 'resume'],
    ['recording', false, null], ['paused', true, null],
  ])('reconciles native %s and diary paused=%s on reload without a second start', async (state, paused, kind) => {
    const f = fixture({ ...active, state }, { ...workout(), pausedAt: paused ? 123 : undefined })
    await f.drain()
    f.page.dispatchEvent(new Event('visibilitychange'))
    await f.drain()
    expect(f.plugin.start).not.toHaveBeenCalled()
    expect(f.marks()).toEqual(kind ? [{ sessionId: 'log-A', kind }] : [])
  })

  it('rechecks the native pause on wake without duplicating a diary change still queued', async () => {
    const f = fixture(active, workout())
    await f.drain()
    f.plugin.snapshot.mockResolvedValueOnce({ ...active, state: 'paused' })
    f.page.dispatchEvent(new Event('visibilitychange'))
    await f.drain()
    f.page.dispatchEvent(new Event('visibilitychange'))
    f.set({ ...workout(), pausedAt: 3000 })
    await f.drain()
    expect(f.marks()).toEqual([{ sessionId: 'log-A', kind: 'resume' }, { sessionId: 'log-A', kind: 'pause' }])
  })

  it('does not restart a manually stopped sensor on a later edit or resume', async () => {
    const f = fixture(active, workout())
    await recorder.stop('log-A')
    f.set({ ...workout(), pausedAt: 5000 })
    f.set(workout())
    await f.drain()
    expect(f.marks()).toEqual([])
    expect(f.plugin.start).not.toHaveBeenCalled()
  })

  it('never sends the end of an earlier recording’s rest to a new session of the same workout', async () => {
    const f = fixture({ ...active, sessionId: 'older' }, workout())
    await f.drain()
    f.timer({ forIdx: 0, forSet: 0 })
    await recorder.stop('older')
    await recorder.start('A')
    f.timer({ forIdx: 0, forSet: 0, endsAt: Date.now() + 15000 })
    f.timer(null)
    await f.drain()
    expect(f.marks()).toEqual([{ kind: 'rest_start', sessionId: 'older', setId: 's' }])
  })

  it('clears stale values on a bridge failure, and stops polling in the background', async () => {
    vi.useFakeTimers()
    const f = fixture(active, workout())
    await f.drain()
    expect(reading(recorder.read().snapshot).bpm).toBe(105)
    f.plugin.snapshot.mockRejectedValueOnce(new Error('Нет связи'))
    await vi.advanceTimersByTimeAsync(1000)
    expect(reading(recorder.read().snapshot).bpm).toBeNull()
    expect(recorder.read().readError).toBe('Нет связи')
    f.page.hidden = true
    f.page.dispatchEvent(new Event('visibilitychange'))
    f.plugin.snapshot.mockClear()
    await vi.advanceTimersByTimeAsync(10000)
    expect(f.plugin.snapshot).not.toHaveBeenCalled()
  })
})

describe('Lab rest deadlines', () => {
  it('sends the time left at dispatch, ignores second ticks and keeps the original side when adjusted', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(100000)
    const f = fixture(active, workout('A', { sid: 'first', side: 'L' }))
    await f.drain()
    const timer = { forIdx: 0, forSet: 0, endsAt: 160000 }
    f.timer(timer)
    vi.setSystemTime(102500) // the command has not reached Android yet
    await f.drain()
    f.timer({ ...timer, left: 57 })
    f.set(workout('A', { sid: 'different', side: 'R' }))
    f.timer({ ...timer, endsAt: timer.endsAt + 15000 })
    vi.setSystemTime(103000)
    await f.drain()
    f.timer(timer)
    vi.setSystemTime(161000)
    await f.drain()
    f.timer(null)
    await f.drain()
    const target = { sessionId: 'log-A', setId: 'first', side: 'L' }
    expect(f.marks()).toEqual([
      { kind: 'rest_start', ...target, restMs: 57500 },
      { kind: 'rest_adjust', ...target, restMs: 72000 },
      { kind: 'rest_adjust', ...target, restMs: 0 },
      { kind: 'rest_end', ...target },
    ])
  })

  it('restores a native rest for the running diary timer, with no duplicate start', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(10000)
    const rest = { setId: 'original', side: 'R' }
    const timer = { forIdx: 0, forSet: 0, endsAt: 70000 }
    const f = fixture({ ...active, rest }, workout(), timer)
    await f.drain()
    f.timer({ ...timer, endsAt: timer.endsAt - 15000 })
    f.timer(null)
    await f.drain()
    expect(f.marks()).toEqual([
      { kind: 'rest_adjust', sessionId: 'log-A', ...rest, restMs: 45000 },
      { kind: 'rest_end', sessionId: 'log-A', ...rest },
    ])
  })

  it.each([null, { paused: true }, { ready: true }, { kind: 'switch' }])('leaves the native timeout alone when the diary timer is %j', async timer => {
    const f = fixture({ ...active, rest: { setId: 's' } }, workout(), timer)
    await f.drain()
    f.timer(null)
    f.set(null)
    await f.drain()
    expect(f.marks()).toEqual([])
  })

  it('does not revive a rest already expired on Android', async () => {
    const timer = { forIdx: 0, forSet: 0, endsAt: Date.now() + 20000 }
    const f = fixture(active, workout(), timer)
    await f.drain()
    f.timer({ ...timer, endsAt: timer.endsAt + 15000 })
    f.timer(null)
    await f.drain()
    expect(f.marks()).toEqual([])
  })
})

describe('Lab markers and display', () => {
  it('undoes a deleted tick before Undo restores the same sid, leaving shifted rows alone', () => {
    const keep = { sid: 'keep', done: true }
    const before = { id: 'A', entries: [{ id: 'e', sets: [{ sid: 'gone', done: true }, keep] }] }
    const after = workout('A', keep)
    expect(workoutMarkers(before, after)).toEqual([{ kind: 'undo_set', setId: 'gone' }])
    expect(workoutMarkers(after, before)).toEqual([{ kind: 'set', setId: 'gone' }])
  })

  it('removing an exercise undoes only its completed limbs and timed rows, never the aggregate', () => {
    const before = { id: 'A', entries: [{ id: 'e', sets: [
      { sid: 'both', done: true, sides: { L: { done: true }, R: { done: true } } },
      { sid: 'one', done: false, sides: { L: { done: false }, R: { done: true } } },
      { sid: 'holdL', side: 'L', done: true }, { sid: 'holdR', side: 'R', done: false },
      { sid: 'unticked', done: false },
    ] }] }
    const after = { id: 'A', entries: [] }
    const targets = [['both', 'L'], ['both', 'R'], ['one', 'R'], ['holdL', 'L']]
    expect(workoutMarkers(before, after)).toEqual(targets.map(([setId, side]) => ({ kind: 'undo_set', setId, side })))
    expect(workoutMarkers(after, before)).toEqual(targets.map(([setId, side]) => ({ kind: 'set', setId, side })))
  })

  it.each(['timed', 'reps'])('keeps an interrupted rest on the right sid and side for %s sets', async mode => {
    const shared = mode === 'reps'
    const pair = (L, R) => shared
      ? workout('A', { sid: 'both', done: L && R, sides: { L: { done: L }, R: { done: R } } })
      : { id: 'A', entries: [{ id: 'e', sets: [
        { sid: 'left', side: 'L', done: L }, { sid: 'right', side: 'R', done: R },
      ] }] }
    const f = fixture(active, pair(false, false))
    await f.drain()
    f.set(pair(true, false))
    f.timer({ forIdx: 0, forSet: 0, left: 60 })
    f.set(pair(true, true))
    // startRest calls stopRest first, after the diary has already stored the new tick.
    f.timer(null)
    f.timer({ forIdx: 0, forSet: shared ? 0 : 1, left: 60 })
    f.timer(null)
    await f.drain()
    const left = { sessionId: 'log-A', setId: shared ? 'both' : 'left', side: 'L' }
    const right = { sessionId: 'log-A', setId: shared ? 'both' : 'right', side: 'R' }
    expect(f.marks()).toEqual([
      { kind: 'set', ...left }, { kind: 'rest_start', ...left },
      { kind: 'set', ...right }, { kind: 'rest_end', ...left },
      { kind: 'rest_start', ...right }, { kind: 'rest_end', ...right },
    ])
  })

  it('preserves sid and side, ignores the switch timer, set edits, timer extensions and rerenders', async () => {
    const sides = (L, R) => workout('A', { sid: 's', done: L && R, sides: { L: { done: L }, R: { done: R } } })
    const f = fixture(active, sides(false, false))
    await f.drain()
    f.set(sides(true, false))
    f.timer({ kind: 'switch', forIdx: 0, forSet: 0 })
    f.timer(null)
    f.set(sides(true, true))
    f.set(sides(true, true))
    f.timer({ forIdx: 0, forSet: 0, left: 20 })
    f.timer({ forIdx: 0, forSet: 0, left: 35 })
    f.timer({ forIdx: 0, forSet: 0, ready: true })
    f.timer(null)
    f.set(sides(true, false))
    f.set(sides(true, true))
    await f.drain()
    expect(f.marks()).toEqual(['set', 'set', 'rest_start', 'rest_end', 'undo_set', 'set'].map((kind, i) =>
      ({ sessionId: 'log-A', kind, setId: 's', side: i ? 'R' : 'L' })))
  })

  it('reorders and moves exercises without duplicating ticks, including timed sides', () => {
    const first = { id: 'e', sets: [{ sid: '1', done: true }] }
    const second = { id: 'e', sets: [{ sid: '2', side: 'R' }] }
    const before = { id: 'A', entries: [first, second] }
    const after = { id: 'A', entries: [{ id: 'e', sets: [{ sid: '2', done: true, side: 'R' }] }, first] }
    expect(workoutMarkers(before, after)).toEqual([{ kind: 'set', setId: '2', side: 'R' }])
    expect(workoutMarkers(after, { ...after, entries: [...after.entries].reverse() })).toEqual([])
  })

  it('only presents fresh BPM, even if RR or contact reporting is unavailable', () => {
    expect(reading({ ...active, ageMs: 4000 }).bpm).toBe(105)
    for (const patch of [{ ageMs: 4001 }, { ageMs: undefined }, { contact: false },
      { state: 'paused' }, { state: 'reconnecting' }, { sessionId: undefined }, { bpm: 0 }]) {
      expect(reading({ ...active, ...patch }).bpm).toBeNull()
    }
    expect(duration(3723000)).toBe('1:02:03')
    expect(value(0, ' %')).toBe('0 %')
    expect(value(null)).toBe('–')
    expect(value(-1.5)).toBe('-1,5')
  })
})

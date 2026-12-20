import { isPaused } from '../lib/workout-pause.js'
import { liveWorkout, restRunning, restTarget, workoutMarkers } from './workout.ts'
import type { Diary, Marker, Target, Timer } from './workout.ts'

type Mode = 'test' | 'workout'
type Reason = 'manual' | 'finish' | 'cancel'
export type Snapshot = {
  selected: boolean
  deviceName?: string
  autoStart: boolean
  sessionId?: string
  mode?: Mode
  workoutId?: string
  rest?: Target
  state: 'idle' | 'connecting' | 'subscribing' | 'recording' | 'reconnecting' | 'paused' | 'stopped' | 'error'
  elapsedMs: number
  ageMs?: number
  bpm?: number
  contact?: boolean
  packets: number
  rrCount: number
  battery?: number
  error?: string
}

type RecordingPlugin = {
  snapshot(): Promise<Snapshot>
  start(args: { mode: Mode, workoutId?: string, automatic?: boolean }): Promise<{ sessionId: string }>
  stop(args: { sessionId: string, reason: Reason }): Promise<void>
  mark(args: Marker & { sessionId: string, restMs?: number }): Promise<void>
}
type Store<T> = { getState(): T, subscribe(fn: (current: T, previous: T) => void): () => void }
type Display = { snapshot: Snapshot | null, busy: string, error: string, readError: string }
type Page = Pick<Document, 'hidden' | 'addEventListener' | 'removeEventListener'>

export function message(error: unknown): string {
  if (error && typeof error === 'object' && 'message' in error && typeof error.message === 'string') return error.message
  return 'Пульсометр недоступен. Повторите попытку.'
}

// One owner for Home, the workout header and the sheet. Navigation never controls recording.
// Android owns the log. Only the latest display snapshot lives here, outside the profile.
export function createRecorder(
  plugin: RecordingPlugin, diary: Store<Diary>, ui: Store<{ timer: Timer }>, page: Page = document,
) {
  const listeners = new Set<() => void>()
  let view: Display = { snapshot: null, busy: '', error: '', readError: '' }
  let disposed = false, open = false, queued = 0
  let timer: ReturnType<typeof setTimeout> | undefined
  let chain = Promise.resolve(true)
  const update = (patch: Partial<Display>) => {
    if (disposed) return
    view = { ...view, ...patch }
    listeners.forEach(fn => fn())
  }
  function arm() {
    clearTimeout(timer)
    if (!disposed && !page.hidden && !queued && (open || view.snapshot?.sessionId)) {
      timer = setTimeout(() => enqueue(refresh), 1000)
    }
  }
  // In particular: while a start is resolving we can receive a finish, then another start.
  // Waiting for each native reply preserves the order and keeps a late stop tied to its id.
  function enqueue(action: () => Promise<void>, busy = '') {
    if (disposed || (busy && view.busy)) return Promise.resolve(false)
    if (busy) update({ busy, error: '' })
    queued++
    clearTimeout(timer)
    chain = chain.then(async () => {
      try {
        if (disposed) return false
        await action()
        return true
      } catch (e) {
        update({ error: message(e) })
        return false
      } finally {
        if (busy) update({ busy: '' })
        queued--
        arm()
      }
    })
    return chain
  }

  // Never keep a stale number on screen while the page resumes or the bridge is down.
  function invalidate() {
    const s = view.snapshot
    if (s?.sessionId) update({ snapshot: { ...s, bpm: undefined, contact: undefined, ageMs: undefined } })
  }
  async function refresh() {
    try {
      const snapshot = await plugin.snapshot()
      update({ snapshot, readError: '' })
    } catch (e) {
      invalidate()
      update({ readError: message(e) })
    }
  }
  const current = () => liveWorkout(diary.getState())
  const ended = (id: string) => diary.getState().S.workouts.some(w => w.id === id) ? 'finish' : 'cancel'
  function stop(sessionId: string, reason: Reason) {
    return plugin.stop({ sessionId, reason }).finally(refresh)
  }
  function command(name: string, action: () => Promise<unknown>) {
    return enqueue(async () => { try { await action() } finally { await refresh() } }, name)
  }
  function start(workoutId?: string, automatic = false) {
    if (page.hidden) return Promise.resolve(false)
    return enqueue(async () => {
      const s = view.snapshot
      if (!s?.selected || s.sessionId || view.readError || page.hidden) return
      if (automatic && (!workoutId || !s.autoStart)) return
      if (workoutId && (current()?.id !== workoutId || isPaused(current()))) return
      if (diary.getState().tourSandbox) return
      update({ error: '' })
      try {
        const args = workoutId ? { mode: 'workout' as const, workoutId, automatic } : { mode: 'test' as const }
        const { sessionId } = await plugin.start(args)
        update({ snapshot: { ...s, ...args, sessionId, state: 'connecting', error: undefined } })
      } finally { await refresh() }
    }, automatic ? '' : 'start')
  }

  let active = current()
  let lastTick: Marker | null = null
  let rest: Target | null = null
  let restSession: string | undefined
  function markWorkout(id: string, markers: Marker[], endsAt?: number) {
    if (!markers.length) return
    enqueue(async () => {
      const s = view.snapshot
      if (!s?.sessionId || s.mode !== 'workout' || s.workoutId !== id) return
      try {
        for (const m of markers) {
          // The user can stop and restart the sensor without stopping the workout's timer.
          // A new log cannot change a rest that only the previous log saw begin.
          if ((m.kind === 'rest_end' || m.kind === 'rest_adjust') && restSession !== s.sessionId) continue
          // A blocked WebView or earlier command can eat into the countdown. Pass only
          // what remains at dispatch, never the original duration or the phone's wall clock.
          const remaining = endsAt != null && Number.isFinite(endsAt) ? { restMs: Math.max(0, endsAt - Date.now()) } : {}
          await plugin.mark({ sessionId: s.sessionId, ...m, ...remaining })
          if (m.kind === 'rest_start') restSession = s.sessionId
          if (m.kind === 'rest_end') restSession = undefined
        }
      } finally { await refresh() }
    })
  }
  function closeRest(id: string) {
    if (rest) markWorkout(id, [{ kind: 'rest_end', ...rest }])
    rest = null
  }
  const offDiary = diary.subscribe(() => {
    // Read the latest state even when another subscriber has just assigned row ids.
    const prev = active
    active = current()
    if (prev === active || !prev) return
    if (!active || active.id !== prev.id) {
      closeRest(prev.id)
      lastTick = null
      const reason = ended(prev.id)
      enqueue(async () => {
        const s = view.snapshot
        if (s?.sessionId && s.mode === 'workout' && s.workoutId === prev.id) await stop(s.sessionId, reason)
      })
      return
    }
    const markers = workoutMarkers(prev, active)
    for (const m of markers) if (m.kind === 'set') lastTick = m
    markWorkout(active.id, markers)
  })
  const offUI = ui.subscribe(({ timer }, prev) => {
    if (!active || timer === prev.timer) return
    const wasRunning = restRunning(prev.timer)
    if (!restRunning(timer)) {
      if (wasRunning) closeRest(active.id)
    } else if (!wasRunning) {
      rest = restTarget(active, timer, lastTick)
      markWorkout(active.id, [{ kind: 'rest_start', ...rest }], timer?.endsAt)
    } else if (rest && Number.isFinite(timer?.endsAt) && timer?.endsAt !== prev.timer?.endsAt) {
      markWorkout(active.id, [{ kind: 'rest_adjust', ...rest }], timer?.endsAt)
    }
  })

  // Attach to an already-running native recording after a reload. A restored workout
  // alone is never permission to start recording.
  function reconcile() {
    const paused = isPaused(active)
    enqueue(async () => {
      await refresh()
      const s = view.snapshot
      if (disposed || view.readError || !s?.sessionId || s.mode !== 'workout') return
      if (!active || active.id !== s.workoutId) return stop(s.sessionId, ended(s.workoutId || ''))
      if (!rest && s.rest && restRunning(ui.getState().timer)) {
        rest = s.rest
        restSession = s.sessionId
      }
      // A change since this check was queued already has a marker of its own.
      if (paused === isPaused(active) && paused !== (s.state === 'paused')) {
        await plugin.mark({ sessionId: s.sessionId, kind: paused ? 'pause' : 'resume' })
        await refresh()
      }
    })
  }
  reconcile()
  function visibility() {
    invalidate()
    if (page.hidden) clearTimeout(timer)
    else reconcile()
  }
  page.addEventListener('visibilitychange', visibility)
  return {
    plugin,
    subscribe(fn: () => void) { listeners.add(fn); return () => { listeners.delete(fn) } },
    read: () => view,
    newWorkout() { if (active) return start(active.id, true) },
    start, command,
    stop: (id: string) => enqueue(() => stop(id, 'manual'), 'stop'),
    panel(show: boolean) {
      open = show
      if (show) enqueue(refresh)
      else arm()
    },
    dispose() {
      disposed = true
      clearTimeout(timer)
      page.removeEventListener('visibilitychange', visibility)
      offDiary()
      offUI()
      listeners.clear()
    },
  }
}

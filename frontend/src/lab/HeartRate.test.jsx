// @vitest-environment happy-dom
import { act } from 'react'
import { createRoot } from 'react-dom/client'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { useStore, DEF } from '../store/useStore.js'
import { useUI } from '../store/useUI.js'
import { _resetWatchSync, _setWatchPluginForTest, startWatchSync } from '../lib/watch-sync.ts'
import { HeartRateCard, createRecorder } from './HeartRate.jsx'

let recorder
const roots = []
async function mount(node) {
  const el = document.createElement('div')
  document.body.appendChild(el)
  const root = createRoot(el)
  roots.push(root)
  await act(async () => { root.render(node) })
  return el
}
function topSheet() {
  const sheet = useUI.getState().sheets.at(-1)
  return mount(sheet.render(() => useUI.getState().closeSheet(sheet.id)))
}
async function tap(el, label) {
  const button = [...el.querySelectorAll('button')].find(b => b.textContent.includes(label))
  expect(button, label).toBeTruthy()
  await act(async () => { button.click() })
}
beforeEach(() => {
  globalThis.IS_REACT_ACT_ENVIRONMENT = true
  useUI.setState({ sheets: [], timer: null })
  useStore.setState({ S: structuredClone(DEF), tourSandbox: false, ready: true })
})
afterEach(() => {
  act(() => { roots.splice(0).forEach(root => root.unmount()) })
  recorder?.dispose()
  document.body.innerHTML = ''
})

it('uses explicit actions for scan, recording, sharing, saving and deletion while the diary stays untouched', async () => {
  let snapshot = { selected: false, autoStart: false, state: 'idle' }
  const record = { id: 'log-1', mode: 'test', startedMs: 1000, durationMs: 10000, reason: 'manual' }
  let sessions = []
  const sensor = 'H808S sample'
  const plugin = {
    snapshot: async () => snapshot,
    sessions: async () => ({ sessions }),
    scan: vi.fn(async () => ({ devices: [{ id: 'pick-1', name: sensor, rssi: -53, heartRate: true }] })),
    select: vi.fn(async () => { snapshot = { ...snapshot, selected: true, deviceName: sensor } }),
    start: vi.fn(async () => {
      snapshot = { ...snapshot, mode: 'test', state: 'recording', sessionId: record.id,
        elapsedMs: 8000, ageMs: 200, packets: 8, rrCount: 0, bpm: 91, battery: 0 }
      return { sessionId: record.id }
    }),
    mark: vi.fn(async () => {}),
    stop: vi.fn(async () => {
      snapshot = { selected: true, autoStart: false, deviceName: sensor, state: 'stopped' }
      sessions = [record]
    }),
    summary: vi.fn(async () => ({ packets: 8, rrCount: 0, hrv: { reason: 'no_valid_rr' } })),
    exportSession: vi.fn(async () => {}),
    deleteSession: vi.fn(async () => { sessions = [] }),
  }
  const before = JSON.stringify(useStore.getState().S)
  recorder = createRecorder(plugin, useStore, useUI)
  const home = await mount(<HeartRateCard recorder={recorder} />)
  await tap(home, 'Пульсометр')
  const panel = await topSheet()
  expect(plugin.scan).not.toHaveBeenCalled()
  await tap(panel, 'Найти датчик')
  await tap(panel, sensor)
  expect(plugin.select).toHaveBeenCalledWith({ id: 'pick-1' })
  expect(plugin.start).not.toHaveBeenCalled()
  await tap(panel, 'Проверка датчика')
  expect(home.textContent).toContain('91')
  expect(panel.textContent).toContain('0 %')
  expect(panel.textContent).toContain('ни одного интервала RR')
  await tap(panel, 'Отметить движение')
  expect(plugin.mark).toHaveBeenCalledWith({ sessionId: record.id, kind: 'note' })
  await tap(panel, 'Остановить запись')
  expect(plugin.summary).not.toHaveBeenCalled()
  await tap(panel.querySelector('.lab-hr-history'), 'Проверка датчика')
  const detail = await topSheet()
  expect(plugin.summary).toHaveBeenCalledWith({ sessionId: record.id })
  expect(detail.textContent).toContain('Нет подходящих интервалов RR')
  expect(plugin.exportSession).not.toHaveBeenCalled()
  await tap(detail, 'Поделиться')
  await tap(detail, 'CSV в ZIP')
  await tap(detail, 'Сохранить в файл')
  expect(plugin.exportSession.mock.calls).toEqual([
    [{ sessionId: record.id, format: 'json', action: 'share' }],
    [{ sessionId: record.id, format: 'csv', action: 'save' }],
  ])
  await tap(detail, 'Удалить запись')
  expect(plugin.deleteSession).not.toHaveBeenCalled()
  await tap(detail, 'Удалить навсегда')
  expect(plugin.deleteSession).toHaveBeenCalledWith({ sessionId: record.id })
  expect(panel.textContent).toContain('Завершённых записей пока нет')
  expect(JSON.stringify(useStore.getState().S)).toBe(before)
})

it('keeps Lab markers on the same row when the offline watch bridge has no watch', async () => {
  const sendSnapshot = vi.fn()
  _setWatchPluginForTest({
    status: async () => ({ supported: false, paired: false, installed: false, garmin: false }),
    drain: async () => ({ events: [] }),
    addListener: async () => ({ remove() {} }),
    sendSnapshot,
  })
  const sessionId = 'strap'
  const idle = { selected: true, autoStart: true, state: 'idle' }
  let state = idle
  const plugin = {
    snapshot: async () => state,
    start: vi.fn(async args => {
      state = { ...state, ...args, sessionId, state: 'recording' }
      return { sessionId }
    }),
    mark: vi.fn(async () => {}),
    stop: vi.fn(async () => { state = idle }),
  }
  recorder = createRecorder(plugin, useStore, useUI)
  const stopLink = await startWatchSync({ useStore, useUI })
  const update = fn => useStore.getState().update(fn, false)
  const edit = fields => update(s => Object.assign(s.active.entries[0].sets[0], fields))
  try {
    vi.useFakeTimers({ toFake: ['Date'] })
    // The plan has no sid. The real watch-sync subscriber assigns it even in offlineLab.
    update(s => {
      s.active = { id: 'w', start: Date.now(), entries: [{ id: '3948', sets: [{ done: false, r: 10 }] }] }
    })
    await recorder.newWorkout()
    expect(plugin.start.mock.calls).toEqual([[{ mode: 'workout', workoutId: 'w', automatic: true }]])
    const target = { sessionId, setId: useStore.getState().S.active.entries[0].sets[0].sid }
    expect(target.setId).toEqual(expect.stringMatching(/\S/))
    edit({ done: true, at: Date.now() })
    useUI.getState().startRest(90, 0, { forSet: 0 })
    edit({ r: 9 })
    useUI.getState().addRest(-45)
    useUI.getState().stopRest()
    edit({ done: false })
    edit({ done: true, at: Date.now() })
    update(s => { s.workouts.push(s.active); s.active = null })
    await recorder.command('drain', async () => {})
    expect(plugin.mark.mock.calls.map(([m]) => m)).toEqual([
      { ...target, kind: 'set' },
      { ...target, kind: 'rest_start', restMs: 90000 },
      { ...target, kind: 'rest_adjust', restMs: 45000 },
      { ...target, kind: 'rest_end' },
      { ...target, kind: 'undo_set' },
      { ...target, kind: 'set' },
    ])
    expect(plugin.stop.mock.calls).toEqual([[{ sessionId, reason: 'finish' }]])
    expect(sendSnapshot).not.toHaveBeenCalled()
  } finally {
    useUI.getState().stopRest()
    stopLink()
    _resetWatchSync()
    vi.useRealTimers()
  }
})

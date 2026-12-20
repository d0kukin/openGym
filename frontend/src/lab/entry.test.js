import { afterEach, expect, it, vi } from 'vitest'
import { Capacitor, registerPlugin } from '@capacitor/core'
import { connectLabHeartRate, newLabWorkout } from './entry.jsx'
import { createRecorder } from './HeartRate.jsx'

vi.mock('@capacitor/core', () => ({
  Capacitor: { getPlatform: vi.fn(), isPluginAvailable: vi.fn() },
  registerPlugin: vi.fn(),
}))
vi.mock('./HeartRate.jsx', () => ({ HeartRateCard: () => null, createRecorder: vi.fn() }))

let disconnect
afterEach(() => { disconnect?.(); vi.clearAllMocks() })

it.each(['web', 'ios', 'android'])('leaves %s with no Lab plugin alone', async platform => {
  Capacitor.getPlatform.mockReturnValue(platform)
  Capacitor.isPluginAvailable.mockReturnValue(false)
  disconnect = connectLabHeartRate({}, {})
  await vi.waitFor(() => expect(Capacitor.getPlatform).toHaveBeenCalled())
  if (platform === 'android') expect(Capacitor.isPluginAvailable).toHaveBeenCalledWith('LabHeartRate')
  expect(registerPlugin).not.toHaveBeenCalled()
  expect(createRecorder).not.toHaveBeenCalled()
})

it('only forwards explicit workout starts while the Android recorder is connected', async () => {
  Capacitor.getPlatform.mockReturnValue('android')
  Capacitor.isPluginAvailable.mockReturnValue(true)
  const recorder = { newWorkout: vi.fn(), dispose: vi.fn() }
  createRecorder.mockReturnValue(recorder)
  const plugin = {}
  registerPlugin.mockReturnValue(plugin)
  const store = {}, ui = {}
  disconnect = connectLabHeartRate(store, ui)
  await vi.waitFor(() => expect(createRecorder).toHaveBeenCalledWith(plugin, store, ui))
  expect(registerPlugin).toHaveBeenCalledWith('LabHeartRate')
  expect(recorder.newWorkout).not.toHaveBeenCalled()
  newLabWorkout()
  disconnect()
  disconnect = null
  newLabWorkout()
  expect(recorder.newWorkout).toHaveBeenCalledTimes(1)
  expect(recorder.dispose).toHaveBeenCalledTimes(1)
})

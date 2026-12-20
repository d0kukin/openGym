import { useSyncExternalStore } from 'react'

// Load the bridge, views and CSS only in the Android build that has this native plugin.
const listeners = new Set()
let lab = null
function publish(next) {
  lab = next
  listeners.forEach(fn => fn())
}
const current = () => lab
const subscribe = fn => { listeners.add(fn); return () => listeners.delete(fn) }

export function connectLabHeartRate(useStore, useUI) {
  let gone = false
  async function connect() {
    const { Capacitor, registerPlugin } = await import('@capacitor/core')
    if (gone || Capacitor.getPlatform() !== 'android' || !Capacitor.isPluginAvailable('LabHeartRate')) return
    const { HeartRateCard, createRecorder } = await import('./HeartRate.jsx')
    if (gone) return
    const recorder = createRecorder(registerPlugin('LabHeartRate'), useStore, useUI)
    publish({ HeartRateCard, recorder })
  }
  connect().catch(() => {}) // An unavailable optional module must never block the diary.
  return () => {
    gone = true
    lab?.recorder.dispose()
    publish(null)
  }
}

// Only a start the user actually made here. Restores, imports and edits also populate S.active.
export function newLabWorkout() { lab?.recorder.newWorkout() }

function LabSlot(props) {
  const ready = useSyncExternalStore(subscribe, current, current)
  if (!ready) return null
  const { HeartRateCard, recorder } = ready
  return <HeartRateCard recorder={recorder} {...props} />
}

export const LabHeartRate = import.meta.env.VITE_MOBILE === '1' ? LabSlot : () => null

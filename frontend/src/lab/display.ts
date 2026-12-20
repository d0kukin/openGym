import type { Snapshot } from './recorder.ts'

export function duration(ms: number) {
  const s = Math.floor(Math.max(0, ms || 0) / 1000)
  const pad = (n: number) => String(n).padStart(2, '0')
  return (s >= 3600 ? Math.floor(s / 3600) + ':' : '') + pad(Math.floor(s / 60) % 60) + ':' + pad(s % 60)
}

export function age(ms?: number) {
  if (ms == null || ms < 0) return 'Нет данных'
  if (ms < 1000) return 'Только что'
  return ms < 60000 ? Math.floor(ms / 1000) + ' с назад' : Math.floor(ms / 60000) + ' мин назад'
}

export function value(number: number | null | undefined, unit = '') {
  return number == null || !Number.isFinite(number) ? '–'
    : number.toLocaleString('ru-RU', { maximumFractionDigits: 1 }) + unit
}

// A number is only a current reading when Android still has the stream and a recent packet.
// A sensor with no contact flag may still have a valid reading.
export function reading(s: Snapshot) {
  const status = (label: string, warning = false) => ({ label, warning, bpm: null })
  if (s.state === 'error') return status('Ошибка датчика', true)
  if (!s.sessionId) return status(s.selected ? s.deviceName || 'Датчик выбран' : 'Подключить датчик')
  switch (s.state) {
    case 'connecting': return status('Подключение…')
    case 'subscribing': return status('Настройка датчика…')
    case 'reconnecting': return status('Восстанавливаем связь…', true)
    case 'paused': return status('На паузе')
    case 'recording':
      if (s.contact === false) return status('Проверьте ремень', true)
      if (s.ageMs == null || s.ageMs < 0) return status('Ждём показания…')
      if (s.ageMs > 4000) return status('Данные устарели', true)
      if (!s.bpm || s.bpm < 0) return status('Нет показаний', true)
      return { label: 'Идёт запись', bpm: s.bpm, warning: false }
    default: return status('Запись остановлена')
  }
}

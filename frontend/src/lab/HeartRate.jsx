import { useEffect, useState, useSyncExternalStore } from 'react'
import { useStore } from '../store/useStore.js'
import { useUI } from '../store/useUI.js'
import Icon from '../components/Icon.jsx'
import { Button, Row, Section, Switch } from '../components/ui.jsx'
import { isPaused } from '../lib/workout-pause.js'
import { liveWorkout } from './workout.ts'
import { duration, age, reading } from './display.ts'
import { History, SheetTitle } from './History.jsx'
import './heart-rate.css'

export { createRecorder } from './recorder.ts'

const modeName = s => s.mode === 'workout' ? 'Тренировка' : 'Проверка датчика'
const useRecorder = recorder => useSyncExternalStore(recorder.subscribe, recorder.read, recorder.read)

export function HeartRateCard({ recorder, compact }) {
  const { snapshot: s, error, readError } = useRecorder(recorder)
  const tour = useStore(state => state.tourSandbox)
  if (tour) return null
  const live = !!s?.sessionId
  const { bpm, label, warning } = s ? reading(s) : { label: 'Загрузка…' }
  const problem = readError || error || s?.error
  const caption = problem ? 'Проверьте датчик' : label
  const mode = live && s.mode === 'test' ? 'Проверка' : 'Пульс'
  const title = live && bpm ? mode + ' · ' + duration(s.elapsedMs) : mode
  const open = () => useUI.getState().openSheet(close => <Panel recorder={recorder} close={close} />)
  return <button type="button" lang="ru" dir="ltr" aria-haspopup="dialog" onClick={open}
    className={'lab-hr-link ' + (compact ? 'lab-hr-compact' : 'card tappable')}>
    <span className="lab-hr-icon"><Icon name="heart" /></span>
    <span className="lab-hr-copy">
      <span className="lab-hr-title">{compact ? title : 'Пульсометр'}</span>
      {!compact && <span className={'lab-hr-caption' + (warning || problem ? ' lab-hr-warn' : '')}>
        {live && bpm && !problem ? title : caption}
      </span>}
    </span>
    {bpm ? <span className="lab-hr-rate">{bpm} <span>уд/мин</span></span>
      : compact && <span className={'lab-hr-caption' + (warning || problem ? ' lab-hr-warn' : '')}>
        {live || problem ? caption : s?.selected ? 'Управление' : 'Подключить'}
      </span>}
    <Icon name="chevronRight" className="lab-hr-more" />
  </button>
}

function Panel({ recorder, close }) {
  const { snapshot: s, busy, error, readError } = useRecorder(recorder)
  const workout = useStore(liveWorkout)
  useEffect(() => {
    recorder.panel(true)
    return () => recorder.panel(false)
  }, [recorder])
  const problem = readError || error || s?.error
  return <div className="lab-hr" lang="ru" dir="ltr">
    <SheetTitle close={close}>Пульсометр</SheetTitle>
    {problem && <div className="lab-hr-problem">
      <p role="alert">{problem}</p>
      <Button size="sm" icon="gear" disabled={!!busy} onClick={() => recorder.command('settings', () => recorder.plugin.openSettings())}>Настройки Android</Button>
    </div>}
    {!s && !problem && <p role="status" className="lab-hr-hint">Загрузка…</p>}
    {s && (s.sessionId
      ? <Live key={s.sessionId} recorder={recorder} s={s} busy={busy} />
      : <Device recorder={recorder} s={s} busy={busy} workout={workout} />)}
    <History plugin={recorder.plugin} sessionId={s?.sessionId} />
  </div>
}

function Device({ recorder, s, busy, workout }) {
  const [devices, setDevices] = useState(null)
  const { plugin, command } = recorder
  const scanning = busy === 'scan'
  async function scan() {
    setDevices(null)
    await command('scan', async () => {
      const { devices: found } = await plugin.scan()
      setDevices([...found].sort((a, b) => Number(b.heartRate) - Number(a.heartRate) || b.rssi - a.rssi))
    })
  }
  async function choose(id) {
    if (await command('select', () => plugin.select({ id }))) setDevices(null)
  }
  const available = devices?.filter(d => d.heartRate)
  const others = devices?.filter(d => !d.heartRate)
  const option = d => <button key={d.id} type="button" disabled={!!busy} className="lrow tap" onClick={() => choose(d.id)}>
    <span className="lrow-m">
      <span className="lrow-t"><bdi>{d.name || 'Без имени'}</bdi></span>
      <span className="lrow-s">{d.heartRate ? 'Пульсометр' : 'Тип неизвестен'} · {d.rssi} дБм</span>
    </span>
    <span className="lab-hr-choice">Выбрать</span>
  </button>
  return <>
    {s.selected && !devices && !scanning && <>
      <Section>
        <Row title={<bdi>{s.deviceName || 'Датчик Bluetooth'}</bdi>} subtitle="Сохранён на этом телефоне" icon="heart" iconTint="var(--pink)" />
        <Row title="Автостарт с тренировкой" subtitle="Датчик повторяет старт, паузы и финиш новых тренировок на телефоне.">
          <Switch checked={s.autoStart} disabled={!!busy} onChange={autoStart => command('auto', () => plugin.configure({ autoStart }))} />
        </Row>
      </Section>
      <Button variant="primary" icon="play" disabled={!!busy || isPaused(workout)} onClick={() => recorder.start(workout?.id)}>
        {busy === 'start' ? 'Запускаем…' : workout ? 'Начать запись пульса' : 'Проверка датчика'}
      </Button>
      <p className="lab-hr-hint">{workout ? isPaused(workout) ? 'Сначала возобновите тренировку.' : 'Запись завершится вместе с тренировкой.'
        : 'Пульс и интервалы между ударами (RR) запишутся отдельно от тренировок. Остановите проверку вручную.'}</p>
      <div className="lab-hr-actions">
        <Button size="sm" disabled={!!busy} onClick={scan}>Сменить датчик</Button>
        <Button size="sm" className="lab-hr-forget" disabled={!!busy} onClick={() => command('forget', () => plugin.forget())}>Забыть</Button>
      </div>
    </>}
    {(!s.selected || devices || scanning) && <>
      <p className="lab-hr-guide">Наденьте ремень H808S и увлажните контакты. Включите Bluetooth и отключите датчик от других приложений.</p>
      <Button variant={devices?.length ? 'tinted' : 'primary'} icon="magnifier" disabled={!!busy} onClick={scan}>
        {scanning ? 'Ищем устройства…' : devices ? 'Повторить поиск' : 'Найти датчик'}
      </Button>
      <div role="status" className="lab-hr-hint">
        {scanning ? 'Поиск займёт около 10 секунд.' : devices
          ? (devices.length ? 'Выберите свой датчик, чтобы запомнить его на телефоне.' : 'Устройств рядом не найдено. Поднесите датчик ближе и повторите поиск.')
          : 'Разрешите доступ к устройствам поблизости. Поиск займёт около 10 секунд.'}
      </div>
      {!!available?.length && <Section title="Пульсометры рядом">{available.map(option)}</Section>}
      {!!others?.length && <details className="lab-hr-fold" open={!available.length}>
        <summary>Другие устройства Bluetooth ({others.length})</summary>
        <p className="lab-hr-hint">Некоторые датчики не указывают свой тип. Проверьте название перед выбором.</p>
        <div className="sect-b">{others.map(option)}</div>
      </details>}
      {devices && s.selected && <Button disabled={!!busy} onClick={() => setDevices(null)}>Оставить текущий датчик</Button>}
    </>}
  </>
}

function Live({ recorder, s, busy }) {
  const { bpm, label, warning } = reading(s)
  const note = async () => {
    if (await recorder.command('note', () => recorder.plugin.mark({ sessionId: s.sessionId, kind: 'note' }))) {
      useUI.getState().toast('Метка добавлена')
    }
  }
  const contact = s.contact == null || s.state !== 'recording' || s.ageMs == null || s.ageMs > 4000 ? 'Нет данных' : s.contact ? 'Есть' : 'Нет'
  return <>
    <div className="lab-hr-monitor">
      <div className="lab-hr-line"><span>{modeName(s)}</span><strong>{duration(s.elapsedMs)}</strong></div>
      <div className="lab-hr-pulse"><Icon name="heart" /><strong>{bpm ?? '–'}</strong><span>уд/мин</span></div>
      <p role="status" className={warning ? 'lab-hr-warn' : ''}>{label}</p>
      <div className="lab-hr-caption"><bdi>{s.deviceName || 'Датчик Bluetooth'}</bdi></div>
      <dl className="lab-hr-grid">
        <div><dt>Пакеты</dt><dd>{s.packets}</dd></div>
        <div><dt>Интервалы RR</dt><dd>{s.rrCount}</dd></div>
        <div><dt>Контакт</dt><dd>{contact}</dd></div>
        <div><dt>Батарея</dt><dd>{s.battery == null ? 'Нет данных' : s.battery + ' %'}</dd></div>
      </dl>
      <div className="lab-hr-line"><span>Последний пакет</span><span>{age(s.ageMs)}</span></div>
    </div>
    <Button variant="danger" icon="stop" disabled={!!busy} onClick={() => recorder.stop(s.sessionId)}>
      {busy === 'stop' ? 'Остановка…' : 'Остановить запись'}
    </Button>
    <Button icon="flag" size="sm" className="lab-hr-note" disabled={!!busy || s.state === 'paused'} onClick={note}>Отметить движение</Button>
    <p className="lab-hr-hint">Поставьте метку, если двигались или поправили ремень.</p>
    {!!s.packets && !s.rrCount && <p className="lab-hr-hint">Датчик пока не передал ни одного интервала RR. Пульс можно записывать и без них.</p>}
    <p className="lab-hr-hint">Запись продолжится, если закрыть это окно.{s.mode === 'workout' && ' Кнопка остановит только датчик.'}</p>
  </>
}

import { Fragment, useEffect, useId, useState } from 'react'
import { useUI } from '../store/useUI.js'
import Icon from '../components/Icon.jsx'
import { Button, Row, Section, Segmented } from '../components/ui.jsx'
import { duration, value } from './display.ts'
import { message } from './recorder.ts'

const reason = {
  manual: 'Остановлено вручную', finish: 'Тренировка завершена', cancel: 'Тренировка отменена',
  notification: 'Остановлено из уведомления', error: 'Ошибка записи', interrupted: 'Запись прервалась',
  timeout: 'Время ожидания истекло', disconnected: 'Связь потеряна',
}
const title = record => record.mode === 'workout' ? 'Тренировка' : 'Проверка датчика'
const date = record => new Date(record.startedMs).toLocaleString('ru-RU', { dateStyle: 'medium', timeStyle: 'short' })
const formats = [{ value: 'json', label: 'JSON' }, { value: 'csv', label: 'CSV в ZIP' }]

export function SheetTitle({ close, children }) {
  return <div className="lab-hr-heading">
    <h3>{children}</h3>
    <button type="button" className="iconbtn" aria-label="Закрыть" onClick={close}><Icon name="xmark" /></button>
  </div>
}

export function History({ plugin, sessionId }) {
  const [rows, setRows] = useState([])
  const [error, setError] = useState('')
  const [count, setCount] = useState(3)
  const [retry, setRetry] = useState(0)
  useEffect(() => {
    let gone = false
    setError('')
    plugin.sessions().then(({ sessions }) => { if (!gone) setRows(sessions) })
      .catch(e => { if (!gone) setError(message(e)) })
    return () => { gone = true }
  }, [plugin, sessionId, retry])
  function show(record) {
    useUI.getState().openSheet(close => <Record plugin={plugin} record={record} close={close}
      onDelete={() => setRows(list => list.filter(r => r.id !== record.id))} />)
  }
  return <Section className="lab-hr-history" title="Записи на телефоне" footer="Записи хранятся отдельно от дневника и не синхронизируются.">
    {error ? <Row title={error} subtitle="Повторить" onClick={() => setRetry(n => n + 1)} />
      : !rows.length ? <Row title="Завершённых записей пока нет" />
        : rows.slice(0, count).map(r => <Row key={r.id} title={title(r)} value={duration(r.durationMs)} accessory="chevron"
          subtitle={<>{date(r)}<br />{reason[r.reason] || 'Запись завершена'}</>} onClick={() => show(r)} />)}
    {rows.length > count && <Button onClick={() => setCount(n => n + 10)}>Показать ещё</Button>}
  </Section>
}

function Record({ plugin, record, close, onDelete }) {
  const sessionId = record.id
  const formatLabel = useId()
  const [format, choose] = useState('json')
  const [summary, setSummary] = useState(null)
  const [summaryError, setSummaryError] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [confirm, setConfirm] = useState(false)
  useEffect(() => {
    let gone = false
    plugin.summary({ sessionId }).then(data => { if (!gone) setSummary(data) })
      .catch(e => { if (!gone) setSummaryError(message(e)) })
    return () => { gone = true }
  }, [plugin, sessionId])
  async function act(action) {
    if (busy) return
    setBusy(true)
    setError('')
    try {
      if (action === 'delete') {
        await plugin.deleteSession({ sessionId })
        onDelete()
        close()
      } else {
        await plugin.exportSession({ sessionId, format, action })
        if (action === 'save') useUI.getState().toast('Файл сохранён')
      }
    } catch (e) { setError(message(e)) }
    finally { setBusy(false) }
  }
  return <div className="lab-hr" lang="ru" dir="ltr">
    <SheetTitle close={close}>{title(record)}</SheetTitle>
    <p className="lab-hr-guide">{date(record)} · {duration(record.durationMs)}<br />{reason[record.reason]}</p>
    <section className="lab-hr-export" aria-labelledby={formatLabel}>
      <h4 id={formatLabel}>Формат файла</h4>
      <Segmented options={formats} ariaLabelledby={formatLabel} value={format} onChange={choose} />
      <p className="lab-hr-hint">{format === 'json' ? 'Для диагностики подойдёт JSON.' : 'В архиве будут события и интервалы RR.'} Файл содержит личные данные о пульсе. Делитесь им только с теми, кому доверяете.</p>
      <Button icon="share" variant="primary" disabled={busy} onClick={() => act('share')}>Поделиться</Button>
      <Button icon="download" disabled={busy} onClick={() => act('save')}>Сохранить в файл</Button>
      {!confirm && error && <p role="alert">{error}</p>}
    </section>
    {summary ? <Summary data={summary} /> : <p role="status" className="lab-hr-hint">{summaryError || 'Готовим сводку…'}</p>}
    {confirm ? <div className="lab-hr-confirm">
      <p role="alert">{error || 'Удалить эту запись с телефона? Восстановить её будет нельзя.'}</p>
      <Button variant="danger" disabled={busy} onClick={() => act('delete')}>Удалить навсегда</Button>
      <Button disabled={busy} onClick={() => { setConfirm(false); setError('') }}>Отмена</Button>
    </div> : <Button variant="danger" icon="trash" disabled={busy} onClick={() => { setError(''); setConfirm(true) }}>Удалить запись</Button>}
  </div>
}

const hrvReason = {
  no_valid_rr: 'Нет подходящих интервалов RR.',
  too_short: 'Нужны минимум 60 секунд непрерывной записи и 30 интервалов RR.',
  unstable: 'Интервалы слишком неоднородны для оценки.',
}
function Summary({ data: d }) {
  const h = d.hrv
  return <div className="lab-hr-summary">
    <h4>Сводка записи</h4>
    <dl className="lab-hr-grid">
      <div><dt>Средний пульс</dt><dd>{value(d.averageBpm, ' уд/мин')}</dd></div>
      <div><dt>Максимум</dt><dd>{value(d.maxBpm, ' уд/мин')}</dd></div>
      <div><dt>Пакеты</dt><dd>{value(d.packets)}</dd></div>
      <div><dt>Принято RR</dt><dd>{value(d.rrCount)}</dd></div>
    </dl>
    <details className="lab-hr-fold">
      <summary>Качество записи</summary>
      <dl className="lab-hr-pairs">
        <div><dt>Подходящие RR</dt><dd>{value(d.validRr)}</dd></div>
        <div><dt>Исключено RR</dt><dd>{value(d.excludedPercent, ' %')}</dd></div>
        <div><dt>Соседние пары</dt><dd>{value(d.adjacentPairs)}</dd></div>
        <div><dt>Непрерывные участки</dt><dd>{value(d.segments)}</dd></div>
        <div><dt>Повреждённые пакеты</dt><dd>{value(d.malformed)}</dd></div>
        <div><dt>Пакеты без контакта</dt><dd>{value(d.contactLostPackets)}</dd></div>
      </dl>
    </details>
    {h && <details className="lab-hr-fold">
      <summary>Вариабельность пульса (HRV)</summary>
      <p className="lab-hr-hint">Самый длинный непрерывный участок · {duration(h.durationMs)} · {value(h.intervals)} RR · пар {value(h.pairs)}.</p>
      {h.reason ? <p className="lab-hr-guide">{hrvReason[h.reason] || 'Недостаточно данных для оценки.'}</p>
        : <dl className="lab-hr-pairs">
          <div><dt>RMSSD</dt><dd>{value(h.rmssdMs, ' мс')}</dd></div>
          <div><dt>SDNN</dt><dd>{value(h.sdnnMs, ' мс')}</dd></div>
          <div><dt>pNN50</dt><dd>{value(h.pnn50Percent, ' %')}</dd></div>
        </dl>}
    </details>}
    {!!d.hrr?.length && <Recovery rows={d.hrr} />}
    <p className="lab-hr-hint">Оценки зависят от движения и контакта ремня. Они не предназначены для медицинской диагностики.</p>
  </div>
}

const windows = [30, 60, 120]
const hrrReason = {
  no_baseline: 'нет пульса перед отметкой', rest_too_short: 'короткий отдых', no_coverage: 'нет замера',
  no_contact: 'нет контакта', malformed: 'ошибка пакета', zero_bpm: 'нет пульса', pause: 'пауза',
}
const side = { L: 'Л', R: 'П', left: 'Л', right: 'П' }
function Recovery({ rows }) {
  return <details className="lab-hr-fold">
    <summary>Восстановление после подходов</summary>
    <p className="lab-hr-hint">Снижение пульса после отметки подхода, в ударах в минуту. Минус означает рост пульса. Л и П обозначают стороны.</p>
    <table className="lab-hr-table" aria-label="Изменение пульса за время отдыха">
      <thead><tr><th scope="col">Отметка</th>{windows.map(t => <th key={t} scope="col">{t} с</th>)}</tr></thead>
      <tbody>{rows.map(row => {
        const missing = windows.filter(t => row['hrr' + t] == null)
        return <Fragment key={row.seq}>
          <tr><th scope="row">{duration(row.atMs)} {side[row.side]}</th>
            {windows.map(t => <td key={t}>{value(row['hrr' + t])}</td>)}</tr>
          {!!missing.length && <tr><td colSpan={4}>{missing.map(t =>
            t + ' с · ' + (hrrReason[row['reason' + t]] || 'перерыв в записи')).join(', ')}</td></tr>}
        </Fragment>
      })}</tbody>
    </table>
  </details>
}

import { useEffect, useRef, useState } from 'react'
import { selectDeclarativeModel } from '../api'
import PetriModelViewer from './PetriModelViewer'
import usePetriImage from '../hooks/usePetriImage'

function Question({ rule, wanted, busy, onAnswer, onSkip }) {
  const [low, setLow] = useState(String(wanted?.min ?? rule.min ?? 0))
  const [high, setHigh] = useState(String(wanted?.max ?? rule.max ?? 0))
  const valid = /^\d+$/.test(low) && /^\d+$/.test(high) && Number(low) <= Number(high) && Number(high) <= 100000
  return <div className="declarative-question">
    <h4>{rule.title}</h4>
    <p className="small muted">{rule.help}</p>
    {rule.kind === 'range' ? <form onSubmit={event => { event.preventDefault(); if (valid) onAnswer({ min: Number(low), max: Number(high) }) }}>
      <div className="declarative-actions">
        <label>Mínimo <input aria-label="Mínimo de actividades" type="number" min="0" max="100000" step="1" value={low} onChange={e => setLow(e.target.value)} /></label>
        <label>Máximo <input aria-label="Máximo de actividades" type="number" min="0" max="100000" step="1" value={high} onChange={e => setHigh(e.target.value)} /></label>
        <button type="submit" disabled={busy || !valid}>Aplicar intervalo</button>
      </div>
      <p className="small muted">En el frente hay modelos con {rule.min}–{rule.max} actividades. Para una cantidad exacta, usa el mismo mínimo y máximo.</p>
    </form> : <div className="declarative-actions">
      <button type="button" disabled={busy} onClick={() => onAnswer(true)}>Sí</button>
      <button type="button" className="secondary" disabled={busy} onClick={() => onAnswer(false)}>No</button>
    </div>}
    <button type="button" className="secondary" disabled={busy} onClick={onSkip}>Me da igual / omitir</button>
    {rule.distribution && <p className="small muted">Modelos estructuralmente distintos: {rule.distribution.map(item => `${item.value === true ? 'sí' : item.value === false ? 'no' : item.value}: ${item.models}`).join(' · ')}{rule.unverified_models ? ` · sin comprobar: ${rule.unverified_models}` : ''}</p>}
  </div>
}

function formatPreference(value) {
  if (typeof value === 'boolean') return value ? 'Sí' : 'No'
  if (value && typeof value === 'object') return `${value.min}–${value.max} actividades`
  return value === null ? 'Sin comprobar' : String(value)
}

export default function DeclarativeSelection({ experimentId, solutions }) {
  const [result, setResult] = useState(null)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [history, setHistory] = useState([])
  const [manualRule, setManualRule] = useState('')
  const [previewId, setPreviewId] = useState(null)
  const [chosenId, setChosenId] = useState(null)
  const [viewMode, setViewMode] = useState('interactive')
  const [finalIndex, setFinalIndex] = useState(0)
  const requestVersion = useRef(0)
  useEffect(() => {
    requestVersion.current += 1
    setResult(null); setError(''); setHistory([]); setPending(false); setManualRule(''); setPreviewId(null); setChosenId(null)
    return () => { requestVersion.current += 1 }
  }, [experimentId])
  const ranked = result?.suggestions || []
  const preview = solutions.find(s => String(s.solutionId) === String(previewId ?? result?.selected_solution_id)) || null
  const previewFacts = ranked.find(s => String(s.solution_id) === String(preview?.solutionId))
  const image = usePetriImage(preview, viewMode, finalIndex, 'El modelo no está disponible para visualizar.')
  const rule = result?.rules.find(r => r.id === manualRule) || result?.next_question

  async function evaluate(payload, remember = true) {
    const version = ++requestVersion.current
    setPending(true); setError('')
    try {
      const next = await selectDeclarativeModel(experimentId, payload)
      if (version !== requestVersion.current) return
      if (remember && result) setHistory(old => [...old, { answers: result.answers, skipped: result.skipped, front_version: result.front_version }])
      setResult(next); setManualRule(''); setPreviewId(next.selected_solution_id); setFinalIndex(0); setChosenId(null)
      return true
    } catch (err) { if (version === requestVersion.current) setError(err.message || 'No se ha podido analizar el frente.'); return false }
    finally { if (version === requestVersion.current) setPending(false) }
  }
  function answer(value) {
    evaluate({ answers: { ...result.answers, [rule.id]: value }, skipped: result.skipped, front_version: result.front_version })
  }
  function skip() {
    const answers = { ...result.answers }; delete answers[rule.id]
    evaluate({ answers, skipped: [...result.skipped, rule.id], front_version: result.front_version })
  }
  async function undo() {
    if (!history.length) return
    const previous = history.at(-1)
    // Only discard history once the response succeeds; failed requests retain
    // both the current state and the ability to retry/backtrack.
    if (await evaluate(previous, false)) setHistory(old => old.slice(0, -1))
  }
  function download() {
    const payload = { ...result, chosen_solution_id: chosenId, inspected_solution_id: preview?.solutionId, exported_at: new Date().toISOString() }
    const url = URL.createObjectURL(new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' }))
    const a = document.createElement('a'); a.href = url; a.download = `preferencias-${experimentId}.json`; a.click(); URL.revokeObjectURL(url)
  }
  return <section className="declarative-selection" aria-label="Selección guiada por preferencias">
    <div className="header-row"><div><h3>Encuentra tu modelo · experimental</h3><p>Responde sobre tu proceso. Las preguntas se adaptan a los modelos del Pareto final.</p></div>
      {!result && <button type="button" disabled={pending} onClick={() => evaluate({}, false)}>{pending ? 'Analizando modelos…' : 'Empezar selección guiada'}</button>}
    </div>
    {error && <p className="error" role="alert">{error}</p>}
    {pending && <p className="small" role="status">Comprobando los modelos y preparando las preguntas…</p>}
    {result && <>
      {chosenId !== null && <p role="status"><strong>Modelo elegido: Solution #{chosenId}</strong>. Puedes descargar la decisión con tus preferencias.</p>}
      <p className="small muted">{result.candidate_count} individuos · {result.structure_count} estructuras del Pareto. {result.log_activity_count === null ? 'No hemos podido contar las actividades del log original; el rango mostrado corresponde a los modelos.' : `El log original contiene ${result.log_activity_count} actividades distintas.`}</p>
      <div className="declarative-actions">
        <button type="button" className="secondary" disabled={pending || !history.length} onClick={undo}>Atrás</button>
        <button type="button" className="secondary" disabled={pending} onClick={async () => { if (await evaluate({}, false)) setHistory([]) }}>Reiniciar preferencias</button>
        <button type="button" className="secondary" disabled={pending} onClick={download}>Descargar decisión</button>
      </div>
      <div className="declarative-grid">
        <div>
          {rule ? <Question key={`${rule.id}:${JSON.stringify(result.answers[rule.id] ?? null)}`} rule={rule} wanted={result.answers[rule.id]} busy={pending} onAnswer={answer} onSkip={skip} /> : <div className="status-box"><strong>No quedan preguntas que distingan los candidatos actuales.</strong><p>Puedes inspeccionarlos o añadir otra preferencia.</p></div>}
          <label className="declarative-manual">Añadir o cambiar una preferencia
            <select aria-label="Elegir otra preferencia" value={manualRule} disabled={pending} onChange={e => setManualRule(e.target.value)}>
              <option value="">Pregunta sugerida</option>
              {result.rules.map(r => <option key={r.id} value={r.id}>{r.title}</option>)}
            </select>
          </label>
          {Object.keys(result.answers).length > 0 && <div><h4>Tus preferencias</h4><ul className="declarative-preferences">
            {Object.entries(result.answers).map(([id,value]) => <li key={id}><span>{result.answer_labels[id]} <strong>{formatPreference(value)}</strong></span>
              <button type="button" className="secondary" disabled={pending} onClick={() => { const next = { ...result.answers }; delete next[id]; evaluate({ answers: next, skipped: result.skipped, front_version: result.front_version }) }}>Quitar</button></li>)}
          </ul></div>}
        </div>
        <div className="declarative-candidates" aria-live="polite">
          <h4>{result.exact_count ? `${result.exact_count} ${result.exact_count === 1 ? 'modelo cumple' : 'modelos cumplen'} lo pedido` : 'No hay coincidencia completa'}</h4>
          {!result.exact_count && <p>Mostramos los más cercanos y qué preferencias no cumplen o no se han podido comprobar. No se genera una red nueva.</p>}
          {result.nearest_count > 1 && <p className="small muted">{result.nearest_count} candidatos empatan según tus respuestas; el orden no representa una superioridad entre ellos.</p>}
          <p className="small muted">Cada preferencia pesa lo mismo. Para la cantidad de actividades se usa la distancia al intervalo pedido.</p>
          <div className="declarative-model-list">{ranked.map(c => <button type="button" key={c.solution_id} className={String(preview?.solutionId) === String(c.solution_id) ? 'solution-item active' : 'solution-item'} onClick={() => { setPreviewId(c.solution_id); setFinalIndex(0) }}>
            <strong>Solution #{c.solution_id} <code>{c.digest.slice(0, 10)}</code></strong>
            <span className="small">{c.facts.activity_count} {c.facts.activity_count === 1 ? 'actividad' : 'actividades'} · {c.exact ? 'Cumple' : `${c.checks.filter(x => x.status === 'conflict').length} preferencias no cumplidas · ${c.unverified} sin comprobar`}</span>
          </button>)}</div>
        </div>
      </div>
      {preview && previewFacts && <div className="declarative-preview"><h4>Inspeccionar {preview.label}</h4>
        <button type="button" disabled={pending || chosenId === preview.solutionId} onClick={() => setChosenId(preview.solutionId)}>{chosenId === preview.solutionId ? 'Modelo elegido' : 'Elegir este modelo'}</button>
        {previewFacts.facts.behavior_note && <p className="small muted">{previewFacts.facts.behavior_note}</p>}
        {previewFacts.checks.length > 0 && <ul className="declarative-checks">{previewFacts.checks.map(check => <li key={check.rule_id}>
          <strong>{check.status === 'satisfied' ? '✓ Cumple' : check.status === 'conflict' ? '✕ No cumple' : '? Sin comprobar'}</strong> · {check.title} Pedido: {formatPreference(check.wanted)}; modelo: {formatPreference(check.actual)}.
        </li>)}</ul>}
        <details><summary>Métricas del modelo</summary><ul className="metric-list">{Object.entries(preview.metrics || {}).map(([key,value]) => <li key={key}>{key}: {String(value)}</li>)}</ul></details>
        <PetriModelViewer petri={preview.petri} viewMode={viewMode} onViewModeChange={setViewMode} selectedFinalIndex={finalIndex} onSelectFinal={setFinalIndex} image={image} modeLabel="Visualización del modelo recomendado" imageAlt="Modelo recomendado renderizado por PM4Py" />
      </div>}
    </>}
  </section>
}

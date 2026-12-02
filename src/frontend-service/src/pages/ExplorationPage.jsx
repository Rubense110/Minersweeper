import { useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate, useParams } from 'react-router-dom'
import {
  cancelExploration,
  createExploration,
  downloadExperimentData,
  explorationPnmlUrl,
  getExploration,
  getExplorationModel,
  getExplorationView,
  importExploration,
  listExperiments,
} from '../api'
import ExplorationGraph from '../components/ExplorationGraph'
import PnmlViewer from '../components/PnmlViewer'
import PetriMarkings from '../components/PetriMarkings'
import VariationExplorer from '../components/VariationExplorer'
import BpmnViewer from '../components/BpmnViewer'
import { originalIdsForBpmn } from '../explorationGraphData'

const METHODS = [
  ['merging', 'Overlay', 'Aligned elements and connections; support counts individuals, not traces.'],
  ['variation', 'Variation Points', 'Regions with verified interfaces. Expand the hierarchy and inspect their alternatives.'],
  ['template', 'Common / Variable Template', 'Core shared across all individuals and blocks of variable structure.'],
]
const metric = (value) => (typeof value === 'number' && Number.isFinite(value) ? value.toFixed(4) : '—')

function saveDownload({ blob, filename }) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export default function ExplorationPage() {
  const { explorationId, experimentId } = useParams()
  const navigate = useNavigate()
  const [experiments, setExperiments] = useState([])
  const [experiment, setExperiment] = useState('')
  const [archive, setArchive] = useState(null)
  const [originals, setOriginals] = useState([])
  const [analysis, setAnalysis] = useState(null)
  const [views, setViews] = useState({})
  const [method, setMethod] = useState('merging')
  const [representation, setRepresentation] = useState('petri')
  const [selected, setSelected] = useState(null)
  const [combination, setCombination] = useState({})
  const [regionId, setRegionId] = useState('')
  const [modelId, setModelId] = useState('')
  const [source, setSource] = useState(null)
  const [finalIndex, setFinalIndex] = useState(0)
  const [sourceLoading, setSourceLoading] = useState(false)
  const [minSupport, setMinSupport] = useState(40)
  const [overlayDetail, setOverlayDetail] = useState(false)
  const [allConnections, setAllConnections] = useState(false)
  const [focusId, setFocusId] = useState('')
  const [connectionSupport, setConnectionSupport] = useState(40)
  const [onlyModel, setOnlyModel] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [modelFilter, setModelFilter] = useState('')
  const requestSequence = useRef(0)

  useEffect(() => {
    let active = true
    listExperiments()
      .then((r) => {
        if (active) setExperiments(r.experiments || [])
      })
      .catch((e) => {
        if (active) setError(e.message)
      })
    return () => {
      active = false
    }
  }, [explorationId])

  useEffect(() => {
    if (!experimentId) return undefined
    let active = true
    setBusy(true)
    setError('')
    createExploration(experimentId)
      .then((r) => {
        if (active) navigate(`/exploration/${r.exploration_id}`, { replace: true })
      })
      .catch((e) => {
        if (active) setError(e.message)
      })
      .finally(() => {
        if (active) setBusy(false)
      })
    return () => {
      active = false
    }
  }, [experimentId, navigate])

  useEffect(() => {
    let active = true
    let timer
    setAnalysis(null)
    setViews({})
    setSelected(null)
    setCombination({})
    setSource(null)
    setModelId('')
    setMinSupport(40)
    setOnlyModel(false)
    setRegionId('')
    setModelFilter('')
    setOverlayDetail(false)
    setAllConnections(false)
    setFocusId('')
    if (!explorationId) return undefined

    async function poll() {
      try {
        const result = await getExploration(explorationId)
        if (!active) return
        // Older cached analyses remain available, but the new display projection
        // needs a versioned analysis of the same originals (no mining/replay).
        if (
          result.status === 'completed' &&
          ['structural-exploration-v1', 'structural-exploration-v1.1', 'structural-exploration-v1.2', 'structural-exploration-v1.3'].includes(
            result.version
          )
        ) {
          const refreshed = await createExploration(result.experiment_id, result.representation || 'petri')
          if (active) navigate(`/exploration/${refreshed.exploration_id}`, { replace: true })
          return
        }
        setAnalysis(result)
        setRepresentation(result.representation || 'petri')
        if (result.status === 'running') {
          timer = setTimeout(poll, 700)
        } else if (result.status === 'completed') {
          const entries = await Promise.all(METHODS.map(async ([kind]) => [kind, await getExplorationView(explorationId, kind)]))
          if (active) {
            const data = Object.fromEntries(entries)
            setViews(data)
            setOverlayDetail(result.representation === 'bpmn')
            setOnlyModel(result.representation === 'bpmn')
            if (result.representation === 'bpmn') setModelId(result.models[0]?.model_id || '')
            setMinSupport(Math.max(1, Math.ceil(result.population_size / 2)))
            setConnectionSupport(Math.max(1, Math.ceil(result.population_size / 2)))
            setRegionId(
              [...data.variation.regions]
                .filter((r) => r.is_variation_point)
                .sort((a, b) => a.depth - b.depth || b.support - a.support)[0]?.id ||
                data.variation.regions[0]?.id ||
                ''
            )
          }
        }
      } catch (e) {
        if (active) setError(e.message)
      }
    }
    poll()
    return () => {
      active = false
      clearTimeout(timer)
    }
  }, [explorationId, navigate])

  useEffect(() => {
    const sequence = ++requestSequence.current
    setSource(null)
    setFinalIndex(0)
    if (!modelId || !explorationId || analysis?.exploration_id !== explorationId || analysis?.status !== 'completed') {
      setSourceLoading(false)
      return
    }
    setSourceLoading(true)
    getExplorationModel(explorationId, modelId)
      .then((r) => {
        if (requestSequence.current === sequence) setSource(r)
      })
      .catch((e) => {
        if (requestSequence.current === sequence) setError(e.message)
      })
      .finally(() => {
        if (requestSequence.current === sequence) setSourceLoading(false)
      })
  }, [modelId, explorationId, analysis?.exploration_id, analysis?.status])

  async function start(id, notation = representation) {
    setBusy(true)
    setError('')
    try {
      const result = await createExploration(id, notation)
      navigate(`/exploration/${result.exploration_id}`)
    } catch (e) {
      setError(e.message)
    } finally {
      setBusy(false)
    }
  }

  async function upload() {
    setBusy(true)
    setError('')
    try {
      const result = await importExploration(archive, originals)
      await start(result.experiment_id)
    } catch (e) {
      setError(e.message)
    } finally {
      setBusy(false)
    }
  }

  function choose(item, originalId) {
    setSelected(item)
    if (originalId) setModelId(originalId)
    else if (item.model_ids?.length && !item.model_ids.includes(modelId)) setModelId(item.model_ids[0])
    if (originalId) {
      requestAnimationFrame(() =>
        document.getElementById('exploration-original')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
      )
    }
  }

  const models = analysis?.models || []
  const total = analysis?.population_size || 0
  const currentRegion = views.variation?.regions.find((r) => r.id === regionId)
  const blocks = method === 'template' ? views.template?.blocks || [] : currentRegion?.alternatives || []
  const graph = method === 'merging' && !overlayDetail ? views.merging?.activities : views[method]
  const combinationModels = models.filter((m) =>
    Object.values(combination).every((alt) => alt.model_ids.includes(m.model_id))
  )
  const associated = new Set(
    (method === 'template' ? combinationModels : models)
      .filter((m) => !selected || selected.model_ids.includes(m.model_id))
      .map((m) => m.model_id)
  )
  const shownModels = models.filter(
    (m) =>
      associated.has(m.model_id) &&
      `${m.display_name} ${m.solution_id} ${m.evaluation_id} ${m.pipeline?.miner?.variant}`
        .toLowerCase()
        .includes(modelFilter.toLowerCase())
  )

  const highlights = useMemo(() => {
    if (!modelId) return []
    return [selected, ...Object.values(combination)].filter(Boolean).flatMap((item) => {
      if (Array.isArray(item.sources)) {
        return item.sources
          .filter((f) => f.model_id === modelId)
          .flatMap((f) => [...f.node_ids, ...f.arc_ids, ...(f.entry_ids || []), ...(f.exit_ids || [])])
      }
      if (item.alternatives) {
        return item.alternatives.flatMap((a) =>
          a.sources
            .filter((f) => f.model_id === modelId)
            .flatMap((f) => [...f.node_ids, ...f.arc_ids, ...f.entry_ids, ...f.exit_ids])
        )
      }
      return item.sources?.[modelId] || []
    })
  }, [selected, combination, modelId])

  const originalHighlights = useMemo(
    () => (representation === 'bpmn' ? originalIdsForBpmn(source?.bpmn, highlights) : highlights),
    [representation, source, highlights]
  )

  function changeMethod(kind) {
    setMethod(kind)
    setSelected(null)
    setCombination({})
    setOnlyModel(false)
  }

  function chooseTemplateAlternative(block, alt) {
    setCombination((previous) => {
      const next = { ...previous }
      if (next[block.id]?.id === alt.id) delete next[block.id]
      else next[block.id] = alt
      return next
    })
    setSelected(null)
  }

  return (
    <main className="page exploration-page">
      <div className="page-header">
        <div>
          <p className="eyebrow">Experimental · full final population</p>
          <h2>Model Exploration</h2>
          <p className="page-subtitle">
            Compare model structures and inspect their source models. All individuals are preserved, even when they share an artifact.
          </p>
        </div>
        <button className="btn-secondary" type="button" onClick={() => navigate('/exploration')}>
          New Exploration
        </button>
      </div>

      <section className="card exploration-heading">
        <div className="exploration-rep-bar">
          <label>
            Analysis representation
            <select
              aria-label="Analysis representation"
              value={representation}
              disabled={busy || analysis?.status === 'running'}
              onChange={(e) => {
                const value = e.target.value
                if (analysis?.status === 'completed') start(analysis.experiment_id, value)
                else setRepresentation(value)
              }}
            >
              <option value="petri">Petri nets</option>
              <option value="bpmn">BPMN (experimental)</option>
            </select>
          </label>
        </div>

        <details open={!explorationId && !experimentId} className="exploration-import-panel">
          <summary>Choose experiment or import population</summary>
          <div className="exploration-import-grid">
            <div>
              <h3 className="form-section-title">From saved experiments</h3>
              <label htmlFor="exploration-experiment">
                Saved experiment
                <select
                  id="exploration-experiment"
                  value={experiment}
                  onChange={(e) => setExperiment(e.target.value)}
                >
                  <option value="">Choose an experiment</option>
                  {experiments.map((e) => (
                    <option key={e.experiment_id} value={e.experiment_id}>
                      {e.experiment_name} · {e.counts?.all_solutions} individuals
                    </option>
                  ))}
                </select>
              </label>
              <div>
                <button
                  className="btn-primary"
                  type="button"
                  disabled={!experiment || busy}
                  onClick={() => start(experiment)}
                >
                  Explore final population
                </button>
              </div>
            </div>

            <div>
              <h3 className="form-section-title">Import exported archive</h3>
              <label htmlFor="exploration-archive">
                Import ZIP exported by the app
                <input
                  id="exploration-archive"
                  type="file"
                  accept=".zip"
                  onChange={(e) => setArchive(e.target.files[0])}
                />
              </label>
              <label htmlFor="exploration-originals">
                Complementary historical originals (PNML + JSON, or ZIP)
                <input
                  id="exploration-originals"
                  type="file"
                  multiple
                  accept=".pnml,.json,.zip"
                  onChange={(e) => setOriginals(Array.from(e.target.files))}
                />
              </label>
              <label className="small">
                Or choose originals folder
                <input
                  type="file"
                  multiple
                  webkitdirectory=""
                  onChange={(e) =>
                    setOriginals(Array.from(e.target.files).filter((f) => /\.(pnml|json)$/i.test(f.name)))
                  }
                />
              </label>
              <p className="small muted" style={{ margin: 0 }}>
                {originals.length} complementary file{originals.length === 1 ? '' : 's'}. Newer ZIP exports already include originals.
              </p>
              <div>
                <button className="btn-primary" type="button" disabled={!archive || busy} onClick={upload}>
                  {busy ? 'Preparing…' : 'Import & Explore'}
                </button>
              </div>
            </div>
          </div>
        </details>

        {error && (
          <p role="alert" className="error" style={{ marginTop: 14 }}>
            {error}
          </p>
        )}

        {analysis && analysis.status !== 'completed' && (
          <div className="live-banner" role="status" style={{ marginTop: 14, justifyContent: 'space-between' }}>
            <div className="inline-actions">
              {analysis.status === 'running' && <span className="spinner" aria-hidden="true" />}
              <span>
                {analysis.phase} · {analysis.status}
                {analysis.error ? `: ${analysis.error}` : ''}
              </span>
            </div>
            {analysis.status === 'running' && (
              <button
                className="btn-ghost-danger btn-sm"
                type="button"
                onClick={() => cancelExploration(explorationId).catch((e) => setError(e.message))}
              >
                Cancel analysis
              </button>
            )}
          </div>
        )}
      </section>

      {analysis?.status === 'completed' && analysis.exploration_id === explorationId && (
        <>
          <section className="card">
            <div className="header-row">
              <div>
                <h3 style={{ margin: 0 }}>
                  {analysis.experiment_name} · {total} individuals
                </h3>
              </div>
              <button
                className="btn-secondary btn-sm"
                type="button"
                onClick={() => downloadExperimentData(analysis.experiment_id).then(saveDownload).catch((e) => setError(e.message))}
              >
                Export data &amp; original PNMLs
              </button>
            </div>

            <div className="exploration-stats">
              <span>{analysis.statistics.common_nodes} common nodes</span>
              <span>{analysis.statistics.common_arcs} common arcs</span>
              <span>{analysis.statistics.ambiguous_original_nodes} ambiguous nodes</span>
              <span>
                {analysis.statistics.variation_regions} regions · depth {analysis.statistics.variation_depth}
              </span>
              <span>{analysis.statistics.analysis_seconds.toFixed(2)} s analysis</span>
            </div>

            <nav className="exploration-tabs" aria-label="Representations">
              {METHODS.map(([kind, title]) => (
                <button
                  type="button"
                  key={kind}
                  aria-pressed={method === kind}
                  className={method === kind ? 'active' : ''}
                  onClick={() => changeMethod(kind)}
                >
                  {title}
                </button>
              ))}
            </nav>

            <p style={{ margin: '6px 0' }}>
              {METHODS.find(([kind]) => kind === method)[2]}{' '}
              <a href={analysis.references[method].url} target="_blank" rel="noreferrer">
                Based on {analysis.references[method].title}
              </a>
              .
            </p>
            <p className="small muted" style={{ margin: '4px 0' }}>
              Structural adaptation to{' '}
              {representation === 'bpmn' ? 'BPMN derived from the original Petri nets' : 'Petri nets'}. Consolidated views are not executable nets and do not prove behavioral equivalence. A shared activity may occur in a different context.
            </p>
            {representation === 'bpmn' && (
              <p className="small muted" style={{ margin: '4px 0' }}>
                Rectangles: activities · ×: choice · +: parallelism · circles: start/end. Metrics belong to the original Petri net.
              </p>
            )}

            <div className="exploration-legend">
              <span className="legend-item">
                <span className="swatch-box swatch-universal" aria-hidden="true" />
                Dark blue: {total}/{total}
              </span>
              <span className="legend-item">
                <span className="swatch-box swatch-variable" aria-hidden="true" />
                Light blue: variable
              </span>
              <span className="legend-item">
                <span className="swatch-box swatch-ambiguous" aria-hidden="true" />
                Dashed border: ambiguous match
              </span>
              {representation === 'petri' && <span className="legend-item">τ: invisible transition</span>}
              <span className="legend-item">Dashed links on blocks: abstract interfaces</span>
            </div>

            {method === 'merging' && (
              <div className="overlay-controls">
                <div className="inline-actions">
                  <button
                    type="button"
                    aria-pressed={!overlayDetail}
                    className={`pill-toggle-btn${!overlayDetail ? ' active' : ''}`}
                    onClick={() => {
                      setOverlayDetail(false)
                      setOnlyModel(false)
                    }}
                  >
                    Activity summary
                  </button>
                  <button
                    type="button"
                    aria-pressed={overlayDetail}
                    className={`pill-toggle-btn${overlayDetail ? ' active' : ''}`}
                    onClick={() => {
                      setOverlayDetail(true)
                      setModelId(modelId || models[0]?.model_id)
                      setOnlyModel(true)
                    }}
                  >
                    {representation === 'bpmn' ? 'BPMN detail with gateways' : 'Places & τ detail'}
                  </button>
                </div>

                {!overlayDetail ? (
                  <>
                    <div className="overlay-filter-row">
                      <label>
                        Activity support: {minSupport}/{total} ({Math.round((100 * minSupport) / total)}%)
                        <input
                          aria-label="Activity support"
                          type="range"
                          min="1"
                          max={total}
                          value={minSupport}
                          onChange={(e) => {
                            setMinSupport(Number(e.target.value))
                            setFocusId('')
                          }}
                        />
                      </label>
                      <label>
                        Connection support: {connectionSupport}/{total}
                        <input
                          aria-label="Connection support"
                          type="range"
                          min="1"
                          max={total}
                          value={connectionSupport}
                          disabled={allConnections}
                          onChange={(e) => setConnectionSupport(Number(e.target.value))}
                        />
                      </label>
                      <label>
                        Focus on activity
                        <select aria-label="Focus on activity" value={focusId} onChange={(e) => setFocusId(e.target.value)}>
                          <option value="">All visible activities</option>
                          {(graph?.nodes || [])
                            .filter((n) => n.support >= minSupport)
                            .map((n) => (
                              <option key={n.id} value={n.id}>
                                {n.label} · {n.support}/{total}
                              </option>
                            ))}
                        </select>
                      </label>
                    </div>

                    <div className="inline-actions">
                      {[1, Math.ceil(total / 2), total].map((n) => (
                        <button
                          className="btn-secondary btn-sm"
                          type="button"
                          key={n}
                          onClick={() => {
                            setMinSupport(n)
                            setFocusId('')
                          }}
                        >
                          {n === 1 ? 'All' : n === total ? 'Universal' : 'At least 50%'}
                        </button>
                      ))}
                      <label className="checkbox-inline">
                        <input
                          type="checkbox"
                          checked={allConnections}
                          onChange={(e) => setAllConnections(e.target.checked)}
                        />
                        Show all connections between visible activities
                      </label>
                    </div>
                    <p className="small muted" style={{ margin: 0 }}>
                      Each arrow summarizes a directed path through{' '}
                      {representation === 'bpmn' ? 'derived BPMN gateways' : 'places and τ'}, without intermediate activities. Counts represent models, not traces. Weak links needed for context remain dashed. Click an arrow to inspect a witness path.
                    </p>
                  </>
                ) : (
                  <p className="small muted" style={{ margin: 0 }}>
                    Aligned detailed view of{' '}
                    {representation === 'bpmn' ? 'the derived BPMN' : 'the original Petri structure'}. Starts with a single individual; uncheck the filter to overlay all models. Connections are not pruned by support.
                  </p>
                )}

                <div className="inline-actions">
                  <label className="checkbox-inline">
                    <input
                      type="checkbox"
                      checked={onlyModel}
                      disabled={!modelId}
                      onChange={(e) => setOnlyModel(e.target.checked)}
                    />
                    Show only the inspected individual
                  </label>
                  {onlyModel && (
                    <label style={{ maxWidth: 320 }}>
                      Individual
                      <select value={modelId} onChange={(e) => setModelId(e.target.value)}>
                        {models.map((m) => (
                          <option key={m.model_id} value={m.model_id}>
                            {m.display_name}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}
                </div>

                {overlayDetail && !onlyModel && (
                  <p className="exploration-notice" style={{ margin: 0 }}>
                    Full overlay: {views.merging?.nodes.length} nodes and {views.merging?.edges.length} arcs. To inspect dense areas, filter to one individual or return to the summary.
                  </p>
                )}
              </div>
            )}

            {method === 'template' && views.template?.common_core_empty && (
              <p className="exploration-notice">
                No universal common core exists. Blocks preserve all alternatives and their provenance.
              </p>
            )}

            {method === 'variation' ? (
              <VariationExplorer
                key={representation}
                representation={representation}
                variation={views.variation}
                overlay={views.merging}
                regionId={regionId}
                onRegion={(id) => {
                  setRegionId(id)
                  setSelected(null)
                }}
                explorationId={explorationId}
                models={models}
                total={total}
                onSelect={choose}
              />
            ) : (
              <ExplorationGraph
                representation={representation}
                graph={graph}
                populationSize={total}
                modelId={modelId}
                minSupport={method === 'merging' && !overlayDetail ? minSupport : 1}
                onlyModel={onlyModel}
                contextConnections={method === 'merging' && !overlayDetail}
                connectionSupport={connectionSupport}
                allConnections={allConnections}
                focusId={method === 'merging' && !overlayDetail ? focusId : ''}
                onSelect={choose}
              />
            )}

            {selected && (
              <div className="selection-summary">
                <strong>
                  {selected.label || 'Selected alternative'} · {selected.support}/{total} individuals
                </strong>
                <div className="inline-actions">
                  <button
                    className="btn-primary btn-sm"
                    type="button"
                    onClick={() =>
                      document.getElementById('exploration-original')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
                    }
                  >
                    View highlighted original &amp; metrics
                  </button>
                  <button
                    className="btn-secondary btn-sm"
                    type="button"
                    onClick={() => {
                      setSelected(null)
                      setModelId('')
                      setOnlyModel(false)
                    }}
                  >
                    Clear selection
                  </button>
                </div>
              </div>
            )}

            {method === 'template' && (
              <div className="alternative-grid">
                {blocks.map((block) => (
                  <button
                    type="button"
                    key={block.id}
                    className={selected?.id === block.id ? 'alternative-card active' : 'alternative-card'}
                    onClick={() => choose(block)}
                  >
                    <strong>{block.label}</strong>
                    <span>
                      {block.support}/{total} individuals · {block.alternatives.length} structures
                    </span>
                    {block.multiple_occurrences && <span>Multiple simultaneous fragments possible</span>}
                  </button>
                ))}
              </div>
            )}

            {method === 'template' && (
              <details className="template-combination">
                <summary>Query which structures from different blocks co-occur</summary>
                <p className="small muted">
                  These filters query existing individuals. You can select one structure per block.
                </p>
                {blocks.map((block) => (
                  <div key={block.id}>
                    <strong>{block.label}</strong>
                    <div className="alternative-grid">
                      {block.alternatives.map((alt, i) => (
                        <button
                          type="button"
                          key={alt.id}
                          aria-pressed={combination[block.id]?.id === alt.id}
                          className={combination[block.id]?.id === alt.id ? 'active' : ''}
                          onClick={() => chooseTemplateAlternative(block, alt)}
                        >
                          Structure {i + 1} · {alt.support}/{total} · {alt.visible_activities?.join(', ') || 'Routing'} ·{' '}
                          {alt.node_count} nodes
                        </button>
                      ))}
                    </div>
                  </div>
                ))}
                <p role="status" className="small">
                  {combinationModels.length}/{total} individuals contain the selected structures.
                  {combinationModels.length === 0 ? ' This combination does not appear in the population.' : ''}
                </p>
                <button className="btn-secondary btn-sm" type="button" onClick={() => setCombination({})}>
                  Clear combination
                </button>
              </details>
            )}
          </section>

          <div className="exploration-detail-grid">
            <section className="card">
              <h3>Provenance &amp; Metrics</h3>
              {selected ? (
                <>
                  <p>
                    <strong>{selected.label || selected.kind || 'Alternative'}</strong> · {selected.support}/{total}{' '}
                    individuals
                  </p>
                  {selected.context_varies && (
                    <p className="exploration-notice">
                      The activity matches, but its connections/context vary across models.
                    </p>
                  )}
                  {selected.matching === 'ambiguous' && (
                    <p className="exploration-notice">Ambiguous correspondence. This element is kept separate.</p>
                  )}
                  {selected.alternatives && (
                    <div className="alternative-grid">
                      {selected.alternatives.map((alt, i) => (
                        <button
                          className="btn-secondary btn-sm"
                          type="button"
                          key={alt.id}
                          onClick={() => choose(alt)}
                        >
                          Structure {i + 1} · {alt.support}/{total}
                        </button>
                      ))}
                    </div>
                  )}
                  <button
                    className="btn-secondary btn-sm"
                    style={{ marginBottom: 12 }}
                    type="button"
                    onClick={() => setSelected(null)}
                  >
                    Clear provenance filter
                  </button>
                </>
              ) : (
                <p className="small muted">
                  Click an element, region, or alternative to inspect its individuals. Currently showing{' '}
                  {shownModels.length} of {total}.
                </p>
              )}

              <label>
                Search individual
                <input
                  value={modelFilter}
                  onChange={(e) => setModelFilter(e.target.value)}
                  placeholder="ID or miner"
                />
              </label>

              <div className="exploration-table-wrap">
                <table className="exploration-table">
                  <thead>
                    <tr>
                      <th>Model</th>
                      <th>Fitness</th>
                      <th>Precision</th>
                      <th>Generalization</th>
                      <th>Simplicity</th>
                    </tr>
                  </thead>
                  <tbody>
                    {shownModels.map((m) => (
                      <tr key={m.model_id} className={modelId === m.model_id ? 'active' : ''}>
                        <td>
                          <button type="button" onClick={() => setModelId(m.model_id)}>
                            {m.display_name}
                          </button>
                          <small>
                            Solution {m.import_provenance?.solution_id ?? m.solution_id} ·{' '}
                            {m.pipeline?.miner?.variant || m.pipeline?.miner?.key || '—'}
                          </small>
                        </td>
                        <td>{metric(m.metrics?.fitness)}</td>
                        <td>{metric(m.metrics?.precision)}</td>
                        <td>{metric(m.metrics?.generalisation ?? m.metrics?.generalization)}</td>
                        <td>{metric(m.metrics?.simplicity)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <p className="small muted" style={{ margin: 0 }}>
                {shownModels.length} individuals shown. Support is always calculated over all {total} originals.
              </p>
            </section>

            <section className="card" id="exploration-original">
              <h3>{representation === 'bpmn' ? 'Derived BPMN & Original Petri Net' : 'Original Petri Net'}</h3>
              {sourceLoading && (
                <div className="live-banner">
                  <span className="spinner" aria-hidden="true" />
                  <span>Loading original…</span>
                </div>
              )}
              {!source && !sourceLoading && (
                <div className="empty-state">
                  <p style={{ margin: 0 }}>Select an individual from the table.</p>
                </div>
              )}
              {source && (
                <>
                  <div className="header-row" style={{ marginBottom: 8 }}>
                    <strong>
                      {source.display_name} · Solution {source.import_provenance?.solution_id ?? source.solution_id}
                    </strong>
                    <a className="link-button btn-sm" href={explorationPnmlUrl(explorationId, modelId)}>
                      Download original PNML
                    </a>
                  </div>
                  <p className="small muted" style={{ marginTop: 0 }}>
                    {source.places.length} places · {source.transitions.length} transitions · metrics:{' '}
                    {source.metrics_status}
                    {source.is_feasible === false ? ' · infeasible' : ''}
                  </p>
                  {source.bpmn && (
                    <>
                      <BpmnViewer graph={source.bpmn} modelId={modelId} highlightedIds={highlights} />
                      <p className="small muted">
                        Derived BPMN for structural exploration. Selected elements are also highlighted in the original Petri net.
                      </p>
                    </>
                  )}
                  <PnmlViewer
                    petri={source}
                    selectedFinalIndex={finalIndex}
                    highlightedIds={originalHighlights}
                    controls
                    compactPlaces
                  />
                  <div style={{ marginTop: 10 }}>
                    <PetriMarkings petri={source} selectedFinalIndex={finalIndex} onSelectFinal={setFinalIndex} />
                  </div>
                  <details className="technical-details">
                    <summary>Original configuration &amp; provenance</summary>
                    <pre className="json-box">
                      {JSON.stringify(
                        {
                          evaluation_id: source.evaluation_id,
                          import_provenance: source.import_provenance,
                          pipeline: source.pipeline_full || source.pipeline,
                          pnml_sha256: source.pnml_sha256,
                          constraint_violations: source.constraint_violations,
                        },
                        null,
                        2
                      )}
                    </pre>
                  </details>
                </>
              )}
            </section>
          </div>
        </>
      )}
    </main>
  )
}

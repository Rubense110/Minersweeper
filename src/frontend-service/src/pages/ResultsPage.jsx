import { formatConstraint } from '../optimizationConstraints'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useParams } from 'react-router-dom'
import { isCancelableStatus, toLocalDate } from '../experimentPresentation'
import { selectExperimentModel } from '../api'
import ParetoFrontScatter from '../components/ParetoFrontScatter'
import PetriModelViewer from '../components/PetriModelViewer'
import usePetriImage from '../hooks/usePetriImage'
import useResultsData from '../hooks/useResultsData'

function hasAnyMetric(solution) {
  return solution && solution.metrics && Object.keys(solution.metrics).length > 0
}

function formatMetricValue(value) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return Number(value.toFixed(6)).toString()
  }
  return String(value)
}

function orderedMetricEntries(metrics, preferredOrder) {
  const entries = Object.entries(metrics || {})
  if (entries.length === 0) return []

  const rank = new Map((preferredOrder || []).map((metric, index) => [metric, index]))
  return entries.sort(([a], [b]) => {
    const rankA = rank.has(a) ? rank.get(a) : Number.MAX_SAFE_INTEGER
    const rankB = rank.has(b) ? rank.get(b) : Number.MAX_SAFE_INTEGER
    if (rankA !== rankB) return rankA - rankB
    return a.localeCompare(b)
  })
}

function formatPipelineParamValue(value) {
  if (value === null || value === undefined) return '-'
  if (typeof value === 'boolean') return value ? 'true' : 'false'
  if (typeof value === 'number' && Number.isFinite(value)) return Number(value.toFixed(6)).toString()
  if (typeof value === 'string') return value
  return JSON.stringify(value)
}

function PipelineSection({ title, node }) {
  const variant = node?.variant || node?.key || node?.family || '-'
  const params =
    node && typeof node.parameters === 'object' && !Array.isArray(node.parameters)
      ? Object.entries(node.parameters)
      : []

  return (
    <article className="pipeline-card">
      <p className="pipeline-card-title">{title}</p>
      <p>
        <strong>Variant:</strong> <code>{variant}</code>
      </p>
      {params.length > 0 ? (
        <ul className="pipeline-param-list">
          {params.map(([key, value]) => (
            <li key={key}>
              <span className="muted">{key}</span>
              <code>{formatPipelineParamValue(value)}</code>
            </li>
          ))}
        </ul>
      ) : (
        <p className="small muted" style={{ marginTop: 6 }}>No parameters</p>
      )}
    </article>
  )
}

function objectiveGroupingKey(objectives, precision = 8) {
  if (!Array.isArray(objectives)) return '[]'
  return objectives
    .map((value) => {
      if (typeof value === 'number' && Number.isFinite(value)) {
        return value.toFixed(precision)
      }
      return String(value)
    })
    .join('|')
}

function runtimeSortValue(value) {
  if (typeof value === 'number' && Number.isFinite(value) && value >= 0) {
    return value
  }
  return Number.MAX_SAFE_INTEGER
}

function sortSolutionsByRuntime(items) {
  return [...items].sort((a, b) => {
    const delta = runtimeSortValue(a.runtimeMs) - runtimeSortValue(b.runtimeMs)
    if (delta !== 0) return delta
    return String(a.id).localeCompare(String(b.id))
  })
}

function buildSolutionGroups(items) {
  const groupsByObjectives = new Map()

  for (const solution of items) {
    const objectivesKey = objectiveGroupingKey(solution.objectives)
    const existing = groupsByObjectives.get(objectivesKey)
    if (existing) {
      existing.solutions.push(solution)
      continue
    }
    groupsByObjectives.set(objectivesKey, {
      id: objectivesKey,
      objectives: Array.isArray(solution.objectives) ? [...solution.objectives] : [],
      solutions: [solution],
    })
  }

  const groups = [...groupsByObjectives.values()].map((group) => {
    const sortedSolutions = sortSolutionsByRuntime(group.solutions)
    const best = sortedSolutions[0] || null
    const paretoCount = sortedSolutions.filter((solution) => solution.isPareto).length
    const uniquePipelines = new Set(sortedSolutions.map((solution) => JSON.stringify(solution.pipeline || {}))).size

    return {
      id: group.id,
      objectives: group.objectives,
      solutions: sortedSolutions,
      best,
      size: sortedSolutions.length,
      paretoCount,
      uniquePipelines,
      bestRuntimeMs: best ? runtimeSortValue(best.runtimeMs) : Number.MAX_SAFE_INTEGER,
    }
  })

  groups.sort((a, b) => {
    const runtimeDelta = a.bestRuntimeMs - b.bestRuntimeMs
    if (runtimeDelta !== 0) return runtimeDelta
    const sizeDelta = b.size - a.size
    if (sizeDelta !== 0) return sizeDelta
    return a.id.localeCompare(b.id)
  })

  return groups
}

function formatRuntime(value) {
  if (typeof value === 'number' && Number.isFinite(value) && value >= 0) {
    return `${value} ms`
  }
  return '-'
}

function formatObjectiveValue(value) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return Number(value.toFixed(8)).toString()
  }
  return String(value)
}

function clampSliderValue(value) {
  const parsed = Number(value)
  if (!Number.isFinite(parsed)) return 50
  return Math.min(100, Math.max(0, Math.round(parsed)))
}

const NO_SOLUTIONS = []

function useSelection(items, fallbackToFirst = false) {
  const [selectedId, select] = useState('')
  useEffect(() => {
    select((previous) => (items.some((item) => previous && item.id === previous) ? previous : items[0]?.id || ''))
  }, [items])
  const selected = useMemo(
    () => items.find((item) => item.id === selectedId) || (fallbackToFirst ? items[0] : null) || null,
    [items, selectedId, fallbackToFirst]
  )
  return [selectedId, select, selected]
}

export default function ResultsPage() {
  const { jobId } = useParams()
  const { job, solutions, progress, error, cancelPending, downloadPending, handleCancel, handleDownloadData } = useResultsData(jobId)
  const [solutionsListMaxHeight, setSolutionsListMaxHeight] = useState(null)
  const [petriViewMode, setPetriViewMode] = useState('interactive')
  const [finalSelection, setFinalSelection] = useState({ solutionId: '', index: 0 })
  const [modelWeights, setModelWeights] = useState({})
  const [modelSelectionPending, setModelSelectionPending] = useState(false)
  const [modelSelectionError, setModelSelectionError] = useState('')
  const [modelSelectionResult, setModelSelectionResult] = useState(null)
  const [modelPetriViewMode, setModelPetriViewMode] = useState('interactive')
  const [modelFinalSelection, setModelFinalSelection] = useState({ solutionId: '', index: 0 })
  const [copiedDigest, setCopiedDigest] = useState(false)
  const solutionDetailRef = useRef(null)

  const solutionGroups = useMemo(() => buildSolutionGroups(solutions), [solutions])

  const [selectedGroupId, setSelectedGroupId, selectedGroup] = useSelection(solutionGroups)
  const [selectedSolutionId, setSelectedSolutionId, selectedSolution] = useSelection(selectedGroup?.solutions || NO_SOLUTIONS, true)

  const preferredMetricOrder = useMemo(() => {
    if (!Array.isArray(job?.request?.metrics)) return []
    return job.request.metrics
  }, [job])

  const weightedSelectedSolution = useMemo(() => {
    if (!modelSelectionResult?.selected_solution_id) return null
    return solutions.find((solution) => solution.solutionId === modelSelectionResult.selected_solution_id) || null
  }, [modelSelectionResult, solutions])

  const selectedFinalIndex = finalSelection.solutionId === selectedSolution?.id ? finalSelection.index : 0
  const modelSelectedFinalIndex =
    modelFinalSelection.solutionId === weightedSelectedSolution?.id ? modelFinalSelection.index : 0

  useEffect(() => {
    setCopiedDigest(false)
  }, [selectedSolution?.id])

  useEffect(() => {
    setModelWeights((previous) => {
      const next = {}
      preferredMetricOrder.forEach((metric) => {
        next[metric] = clampSliderValue(previous[metric])
      })
      return next
    })
  }, [preferredMetricOrder])

  function handleWeightChange(metric, value) {
    setModelSelectionError('')
    setModelSelectionResult(null)
    modelPetriImage.clear()
    setModelWeights((previous) => ({
      ...previous,
      [metric]: clampSliderValue(value),
    }))
  }

  function handleResetWeights() {
    setModelSelectionError('')
    setModelSelectionResult(null)
    modelPetriImage.clear()
    setModelWeights(
      preferredMetricOrder.reduce((acc, metric) => {
        acc[metric] = 50
        return acc
      }, {})
    )
  }

  async function handleCopyDigest(digest) {
    if (!digest || !navigator.clipboard) return
    try {
      await navigator.clipboard.writeText(digest)
      setCopiedDigest(true)
      setTimeout(() => setCopiedDigest(false), 1800)
    } catch (_error) {
      // Clipboard may be unavailable in restricted contexts.
    }
  }

  async function handleSelectModel() {
    if (!jobId || preferredMetricOrder.length === 0 || modelSelectionPending) return

    setModelSelectionError('')
    setModelSelectionPending(true)
    try {
      const payload = await selectExperimentModel(jobId, {
        scope: 'pareto',
        weights: modelWeights,
      })
      setModelSelectionResult(payload)

      const selected = solutions.find((solution) => solution.solutionId === payload.selected_solution_id)
      if (selected) {
        setSelectedGroupId(objectiveGroupingKey(selected.objectives))
        setSelectedSolutionId(selected.id)
      }
    } catch (selectionError) {
      setModelSelectionError(selectionError.message || 'Could not select model')
    } finally {
      setModelSelectionPending(false)
    }
  }

  const petriImage = usePetriImage(
    selectedSolution,
    petriViewMode,
    selectedFinalIndex,
    'No renderable Petri model for this solution.'
  )
  const modelPetriImage = usePetriImage(
    weightedSelectedSolution,
    modelPetriViewMode,
    modelSelectedFinalIndex,
    'No renderable Petri model for the selected model.'
  )

  useEffect(() => {
    if (!solutionDetailRef.current) return undefined

    let frameId = 0
    const detailElement = solutionDetailRef.current

    function syncListHeight() {
      cancelAnimationFrame(frameId)
      frameId = requestAnimationFrame(() => {
        if (typeof window !== 'undefined' && window.matchMedia('(max-width: 980px)').matches) {
          setSolutionsListMaxHeight((previous) => (previous === null ? previous : null))
          return
        }
        const nextHeight = Math.max(0, Math.round(detailElement.getBoundingClientRect().height))
        const normalized = nextHeight > 0 ? nextHeight : null
        setSolutionsListMaxHeight((previous) => (previous === normalized ? previous : normalized))
      })
    }

    syncListHeight()

    let observer = null
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => {
        syncListHeight()
      })
      observer.observe(detailElement)
    }

    window.addEventListener('resize', syncListHeight)

    return () => {
      cancelAnimationFrame(frameId)
      window.removeEventListener('resize', syncListHeight)
      if (observer) observer.disconnect()
    }
  }, [selectedGroupId, selectedSolutionId, solutionGroups.length, job?.status])

  return (
    <main className="page">
      <div className="page-header">
        <div>
          <p className="eyebrow">Optimization Report</p>
          <h2>Results Breakdown</h2>
          <p className="small muted" style={{ margin: '4px 0 0' }}>
            ID: <code>{jobId}</code>
          </p>
        </div>
        <div className="inline-actions">
          <Link className="link-button" to="/run">
            New Experiment
          </Link>
          <Link className="link-button secondary" to="/history">
            History
          </Link>
          {job?.status === 'completed' ? (
            <>
              <Link className="link-button secondary" to={`/experiments/${jobId}/exploration`}>
                Explore Population
              </Link>
              <button
                className="link-button secondary"
                disabled={downloadPending}
                onClick={handleDownloadData}
                type="button"
              >
                {downloadPending ? 'Preparing...' : 'Download Data'}
              </button>
            </>
          ) : null}
          {isCancelableStatus(job?.status) ? (
            <button
              className="link-button danger"
              disabled={cancelPending}
              onClick={handleCancel}
              type="button"
            >
              {cancelPending ? 'Cancelling...' : 'Cancel'}
            </button>
          ) : null}
        </div>
      </div>

      <section className="card">
        {job ? (
          <div className="status-box">
            <div className="status-meta-grid">
              <div className="status-meta-item">
                <span className="status-meta-label">Status</span>
                <div>
                  <span className={`status-pill status-${job.status || 'unknown'}`}>{job.status}</span>
                </div>
              </div>
              <div className="status-meta-item">
                <span className="status-meta-label">Experiment</span>
                <span className="status-meta-value">{job.request?.execution_name || '-'}</span>
              </div>
              <div className="status-meta-item">
                <span className="status-meta-label">Log</span>
                <span className="status-meta-value">{job.request?.log_path || '-'}</span>
              </div>
              <div className="status-meta-item">
                <span className="status-meta-label">Seed</span>
                <span className="status-meta-value tabular-nums">{job.request?.discover?.seed ?? '-'}</span>
              </div>
              <div className="status-meta-item">
                <span className="status-meta-label">Timeline</span>
                <span className="small muted">
                  Start: {toLocalDate(job.started_at || job.created_at)}
                  <br />
                  End: {toLocalDate(job.finished_at)}
                </span>
              </div>
              <div className="status-meta-item">
                <span className="status-meta-label">Metrics</span>
                <div className="metric-chip-row">
                  {Array.isArray(job.request?.metrics) && job.request.metrics.length ? (
                    job.request.metrics.map((metric) => (
                      <span className="chip chip-accent" key={metric}>
                        {metric}
                      </span>
                    ))
                  ) : (
                    <span className="chip">default</span>
                  )}
                </div>
              </div>
              {job.worker_resources && (
                <div className="status-meta-item">
                  <span className="status-meta-label">Automatic workers</span>
                  <span className="status-meta-value tabular-nums">
                    {job.worker_resources.workers}
                    {' · '}
                    {job.worker_resources.worker_heap_mib != null
                      ? `${job.worker_resources.worker_heap_mib} MiB`
                      : job.worker_resources.pool_heap}{' '}
                    per JVM
                  </span>
                </div>
              )}
            </div>

            <div>
              <div className="progress-header">
                <strong>Progress</strong>
                <span className="small muted tabular-nums">
                  {progress ? `${progress.evaluations_done}/${progress.max_evaluations} (${progress.percentage}%)` : '-'}
                </span>
              </div>
              {progress ? (
                <div className="progress-bar" aria-label="Optimization progress" style={{ marginTop: 6 }}>
                  <span style={{ width: `${Math.max(0, Math.min(100, progress.percentage || 0))}%` }} />
                </div>
              ) : null}
            </div>
          </div>
        ) : (
          <div className="live-banner">
            <span className="spinner" aria-hidden="true" />
            <span>Loading experiment details...</span>
          </div>
        )}

        {error ? <p className="error" role="alert">{error}</p> : null}

        {job?.status === 'running' || job?.status === 'queued' ? (
          <div className="live-banner" role="status">
            <span className="spinner" aria-hidden="true" />
            <span>Waiting for SSE updates...</span>
          </div>
        ) : null}
        {job?.status === 'cancelling' ? (
          <div className="live-banner" role="status">
            <span className="spinner" aria-hidden="true" />
            <span>Cancelling experiment...</span>
          </div>
        ) : null}
        {job?.status === 'cancelled' ? (
          <div className="live-banner is-cancelled" role="status">
            <span>Experiment cancelled. No results were kept.</span>
          </div>
        ) : null}

        {job?.status === 'completed' ? (
          <>
            <details className="weighted-selection-card weighted-selection-panel">
              <summary className="weighted-selection-summary">
                <div>
                  <h3>Weighted Model Selection</h3>
                  <p className="small muted" style={{ marginTop: 2 }}>
                    Adjust objective weights to rank and pick a single candidate from the Pareto front.
                  </p>
                </div>
                <div className="weighted-selection-summary-meta">
                  {modelSelectionResult?.selected_solution_id ? (
                    <span className="status-pill status-completed">
                      Selected: Solution #{modelSelectionResult.selected_solution_id}
                    </span>
                  ) : null}
                  <span className="weighted-selection-chevron" aria-hidden="true">
                    ▾
                  </span>
                </div>
              </summary>

              <div className="weighted-selection-content">
                {preferredMetricOrder.length > 0 ? (
                  <>
                    <div className="weight-slider-grid">
                      {preferredMetricOrder.map((metric) => (
                        <label className="weight-slider-card" key={metric}>
                          <div className="weight-slider-header">
                            <span>{metric}</span>
                            <span className="weight-slider-value">{modelWeights[metric] ?? 50}</span>
                          </div>
                          <input
                            max="100"
                            min="0"
                            onChange={(event) => handleWeightChange(metric, event.target.value)}
                            step="1"
                            type="range"
                            value={modelWeights[metric] ?? 50}
                          />
                        </label>
                      ))}
                    </div>

                    <div className="inline-actions">
                      <button
                        className="btn-primary"
                        disabled={modelSelectionPending}
                        onClick={handleSelectModel}
                        type="button"
                      >
                        {modelSelectionPending ? 'Submitting...' : 'Submit'}
                      </button>
                      <button className="link-button secondary" onClick={handleResetWeights} type="button">
                        Reset Weights
                      </button>
                    </div>

                    {modelSelectionError ? <p className="error" style={{ marginTop: 12 }}>{modelSelectionError}</p> : null}
                    {modelSelectionResult ? (
                      <div className="status-box small muted" style={{ marginTop: 14 }}>
                        <p>
                          <strong>Scope:</strong> Pareto front · <strong>Candidates considered:</strong>{' '}
                          {modelSelectionResult.candidate_count ?? 0} · <strong>Scalarized objective:</strong>{' '}
                          <code>{formatObjectiveValue(modelSelectionResult.scalarized_objective)}</code>
                        </p>
                        <p>
                          <strong>Normalized weights:</strong>{' '}
                          {preferredMetricOrder
                            .map((metric) => {
                              const value = modelSelectionResult.normalized_weights?.[metric]
                              return `${metric}: ${formatMetricValue(value ?? 0)}`
                            })
                            .join(' | ')}
                        </p>
                      </div>
                    ) : null}

                    {weightedSelectedSolution ? (
                      <div className="weighted-selection-preview">
                        <div className="header-row">
                          <div>
                            <h4>Selected Model Preview</h4>
                            <p className="small muted mono" title={weightedSelectedSolution.modelDigest || undefined}>
                              {weightedSelectedSolution.label}
                            </p>
                          </div>
                        </div>

                        <PetriModelViewer
                          petri={weightedSelectedSolution.petri}
                          viewMode={modelPetriViewMode}
                          onViewModeChange={setModelPetriViewMode}
                          selectedFinalIndex={modelSelectedFinalIndex}
                          onSelectFinal={(index) =>
                            setModelFinalSelection({ solutionId: weightedSelectedSolution.id, index })
                          }
                          image={modelPetriImage}
                          modeLabel="Selected model visualization mode"
                          imageAlt={
                            modelPetriViewMode === 'bpmn'
                              ? 'Selected model as BPMN rendered with PM4Py'
                              : 'Selected Petri model rendered with PM4Py'
                          }
                        />
                      </div>
                    ) : null}
                  </>
                ) : (
                  <p className="small muted">No metrics were recorded for this experiment, so weighting is unavailable.</p>
                )}
              </div>
            </details>

            <div className="results-section-header">
              <h3>Groups by objectives ({solutionGroups.length})</h3>
              <p className="small muted tabular-nums" style={{ margin: 0 }}>
                Total recorded solutions: {solutions.length} | Showing: {solutions.length}
              </p>
            </div>

            {solutions.length === 0 ? (
              <div className="empty-state">
                <p>No solutions recorded for this experiment.</p>
              </div>
            ) : null}

            {(job?.request?.constraints || []).length > 0 && (
              <div className="status-box">
                <p>
                  <strong>User constraints:</strong>{' '}
                  {job.request.constraints.map((c) => formatConstraint(c)).join(' · ')}
                </p>
                <p className="small muted">
                  A model must pass semantic feasibility and every top-level condition to enter Pareto or final selection. Within OR groups any branch may satisfy the condition.
                </p>
              </div>
            )}

            <div className="solutions-grid">
              <aside
                className="solutions-list"
                style={solutionsListMaxHeight ? { maxHeight: `${solutionsListMaxHeight}px` } : undefined}
              >
                {solutionGroups.map((group, index) => {
                  const metricEntries = orderedMetricEntries(group.best?.metrics || {}, preferredMetricOrder)
                  return (
                    <button
                      className={group.id === selectedGroupId ? 'solution-item active group-item' : 'solution-item group-item'}
                      key={group.id}
                      onClick={() => setSelectedGroupId(group.id)}
                      type="button"
                    >
                      <div className="header-row">
                        <strong>Group #{index + 1}</strong>
                        {group.paretoCount > 0 ? (
                          <span className="pareto-tag">Pareto: {group.paretoCount}</span>
                        ) : null}
                      </div>
                      <div className="small muted tabular-nums">
                        {group.size} solution{group.size === 1 ? '' : 's'} · {group.uniquePipelines} pipeline
                        {group.uniquePipelines === 1 ? '' : 's'} · best runtime: {formatRuntime(group.best?.runtimeMs)}
                      </div>
                      <div className="small muted mono">
                        [{group.objectives.map((value) => formatObjectiveValue(value)).join(', ')}]
                      </div>
                      {metricEntries.length > 0 ? (
                        <div className="solution-metric-lines">
                          {metricEntries.map(([key, value]) => (
                            <span className="solution-metric-chip" key={key}>
                              {key}: {formatMetricValue(value)}
                            </span>
                          ))}
                        </div>
                      ) : null}
                    </button>
                  )
                })}
              </aside>

              <section className="solution-detail" ref={solutionDetailRef}>
                {selectedGroup && selectedSolution ? (
                  <>
                    <div className="header-row" style={{ marginBottom: 10 }}>
                      <h3 style={{ margin: 0 }}>Group details</h3>
                      <span className="small muted tabular-nums">
                        {selectedGroup.size} solution{selectedGroup.size === 1 ? '' : 's'} ·{' '}
                        {selectedGroup.uniquePipelines} distinct pipeline{selectedGroup.uniquePipelines === 1 ? '' : 's'} ·
                        Best runtime: <strong>{formatRuntime(selectedGroup.best?.runtimeMs)}</strong>
                      </span>
                    </div>

                    <p className="small muted" style={{ marginTop: 0 }}>
                      <strong>Group objectives:</strong>{' '}
                      <code>[{selectedGroup.objectives.map((value) => formatObjectiveValue(value)).join(', ')}]</code>
                    </p>

                    <ParetoFrontScatter
                      metricOrder={preferredMetricOrder}
                      selectedSolutionIds={selectedGroup.solutions.map((solution) => solution.id)}
                      solutions={solutions}
                    />

                    <h4>Group solutions (sorted by runtime)</h4>
                    <div className="group-member-list">
                      {selectedGroup.solutions.map((solution) => (
                        <button
                          className={solution.id === selectedSolutionId ? 'group-member-item active' : 'group-member-item'}
                          key={solution.id}
                          onClick={() => setSelectedSolutionId(solution.id)}
                          type="button"
                        >
                          <span className="mono" title={solution.modelDigest || 'No stored model digest.'}>
                            {solution.label}
                          </span>
                          <span className="small muted tabular-nums">{formatRuntime(solution.runtimeMs)}</span>
                        </button>
                      ))}
                    </div>

                    <div className="header-row" style={{ marginTop: 18 }}>
                      <h3 style={{ margin: 0 }}>Solution details</h3>
                      <span className="chip chip-accent mono">{selectedSolution.label}</span>
                    </div>

                    <div className="solution-meta-cards">
                      <div className="solution-meta-card">
                        <span className="status-meta-label">Optimization eligibility</span>
                        <span className="status-meta-value">
                          {selectedSolution.optimizationFeasible
                            ? 'Eligible'
                            : 'Excluded by model validity, evaluation error or user constraints'}
                        </span>
                      </div>
                      <div className="solution-meta-card">
                        <span className="status-meta-label">Model quality</span>
                        <span className="status-meta-value">
                          {selectedSolution.modelSchemaVersion === 3
                            ? selectedSolution.isFeasible === true
                              ? 'Feasible'
                              : 'Excluded'
                            : 'Unavailable (no model)'}
                          {selectedSolution.modelSchemaVersion ? ` (schema v${selectedSolution.modelSchemaVersion})` : ''}
                        </span>
                      </div>
                      <div className="solution-meta-card">
                        <span className="status-meta-label">Runtime</span>
                        <span className="status-meta-value tabular-nums">
                          {selectedSolution.runtimeMs === null ? '-' : `${selectedSolution.runtimeMs} ms`}
                        </span>
                      </div>
                    </div>

                    <div className="digest-row">
                      <p className="model-digest">
                        <strong>Model digest (SHA-256):</strong>{' '}
                        <code>{selectedSolution.modelDigest || 'Not available for this model.'}</code>
                      </p>
                      {selectedSolution.modelDigest ? (
                        <button
                          className="btn-secondary btn-sm"
                          onClick={() => handleCopyDigest(selectedSolution.modelDigest)}
                          type="button"
                        >
                          {copiedDigest ? 'Copied' : 'Copy SHA-256'}
                        </button>
                      ) : null}
                    </div>

                    {(job?.request?.constraints || []).length > 0 && (
                      <ul className="constraint-eval-list">
                        {job.request.constraints.map((constraint, index) => {
                          const passed = selectedSolution.constraintValues[index + 1] >= 0
                          return (
                            <li className={`constraint-eval-item ${passed ? 'is-pass' : 'is-fail'}`} key={index}>
                              <strong>
                                {formatConstraint(constraint, selectedSolution.metrics, selectedSolution.familiarity)}
                              </strong>
                              <span className={`status-pill ${passed ? 'status-completed' : 'status-failed'}`}>
                                {passed ? 'satisfied' : 'not satisfied'}
                              </span>
                            </li>
                          )
                        })}
                      </ul>
                    )}

                    {selectedSolution.constraintViolations.length > 0 ? (
                      <p className="quality-violations">
                        <strong>Reasons:</strong> {selectedSolution.constraintViolations.join(', ')}
                      </p>
                    ) : null}

                    <h4>Metrics</h4>
                    {hasAnyMetric(selectedSolution) ? (
                      <ul className="metric-cards-grid">
                        {orderedMetricEntries(selectedSolution.metrics, preferredMetricOrder).map(([key, value]) => (
                          <li key={key}>
                            <span className="metric-card-key">{key}</span>
                            <span className="metric-card-val">{formatMetricValue(value)}</span>
                          </li>
                        ))}
                      </ul>
                    ) : (
                      <p className="small muted">No metrics associated.</p>
                    )}

                    <h4>Pipeline</h4>
                    <div className="pipeline-summary">
                      <PipelineSection node={selectedSolution.pipeline?.preprocessing} title="Preprocessing" />
                      <PipelineSection node={selectedSolution.pipeline?.miner} title="Miner" />
                    </div>

                    <h4>Petri model</h4>
                    <PetriModelViewer
                      petri={selectedSolution.petri}
                      viewMode={petriViewMode}
                      onViewModeChange={setPetriViewMode}
                      selectedFinalIndex={selectedFinalIndex}
                      onSelectFinal={(index) => setFinalSelection({ solutionId: selectedSolution.id, index })}
                      image={petriImage}
                      modeLabel="Petri model visualization mode"
                      imageAlt={
                        petriViewMode === 'bpmn'
                          ? 'BPMN model rendered with PM4Py'
                          : 'Petri model rendered with PM4Py'
                      }
                    />

                    <details className="technical-details">
                      <summary>View technical data</summary>

                      <h4>Pipeline (raw)</h4>
                      <pre className="json-box">{JSON.stringify(selectedSolution.pipeline || {}, null, 2)}</pre>

                      <h4>Objectives</h4>
                      <pre className="json-box">{JSON.stringify(selectedSolution.objectives || [], null, 2)}</pre>

                      <h4>Variables</h4>
                      <pre className="json-box">{JSON.stringify(selectedSolution.variables || [], null, 2)}</pre>

                      <h4>Petri model (raw)</h4>
                      <pre className="json-box">{JSON.stringify(selectedSolution.petri || {}, null, 2)}</pre>
                    </details>
                  </>
                ) : (
                  <div className="empty-state">
                    <p>Select a group to view details.</p>
                  </div>
                )}
              </section>
            </div>
          </>
        ) : null}
      </section>
    </main>
  )
}

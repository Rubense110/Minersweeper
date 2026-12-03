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
      <p className="small muted">{title}</p>
      <p>
        <strong>Variant:</strong> {variant}
      </p>
      {params.length > 0 ? (
        <ul className="pipeline-param-list">
          {params.map(([key, value]) => (
            <li key={key}>
              <span>{key}</span>
              <code>{formatPipelineParamValue(value)}</code>
            </li>
          ))}
        </ul>
      ) : (
        <p className="small muted">No parameters</p>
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
    select(previous => items.some(item => previous && item.id === previous) ? previous : items[0]?.id || '')
  }, [items])
  const selected = useMemo(
    () => items.find(item => item.id === selectedId) || (fallbackToFirst ? items[0] : null) || null,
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
  const modelSelectedFinalIndex = modelFinalSelection.solutionId === weightedSelectedSolution?.id
    ? modelFinalSelection.index : 0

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
    selectedSolution, petriViewMode, selectedFinalIndex,
    'No renderable Petri model for this solution.'
  )
  const modelPetriImage = usePetriImage(
    weightedSelectedSolution, modelPetriViewMode, modelSelectedFinalIndex,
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
      <section className="card">
        <div className="header-row">
          <h2>Results Breakdown</h2>
          <div className="inline-actions">
            <Link className="link-button" to="/run">
              New Experiment
            </Link>
            <Link className="link-button secondary" to="/history">
              History
            </Link>
            {job?.status === 'completed' ? (
              <button className="link-button secondary" disabled={downloadPending} onClick={handleDownloadData} type="button">
                {downloadPending ? 'Preparing...' : 'Download Data'}
              </button>
            ) : null}
            {isCancelableStatus(job?.status) ? (
              <button className="link-button danger" disabled={cancelPending} onClick={handleCancel} type="button">
                {cancelPending ? 'Cancelling...' : 'Cancel'}
              </button>
            ) : null}
          </div>
        </div>

        <p className="small muted">
          ID: <code>{jobId}</code>
        </p>

        {job ? (
          <div className="status-box">
            <p>
              <strong>Status:</strong> {job.status}
            </p>
            <p>
              <strong>Experiment:</strong> {job.request?.execution_name || '-'}
            </p>
            <p>
              <strong>Log:</strong> {job.request?.log_path || '-'}
            </p>
            <p>
              <strong>Start:</strong> {toLocalDate(job.started_at || job.created_at)} | <strong>End:</strong>{' '}
              {toLocalDate(job.finished_at)}
            </p>
            <p>
              <strong>Metrics:</strong>{' '}
              {Array.isArray(job.request?.metrics) && job.request.metrics.length
                ? job.request.metrics.join(', ')
                : 'default'}
            </p>
            {job.worker_resources && <p>
              <strong>Automatic workers:</strong> {job.worker_resources.workers}
              {' · '}{job.worker_resources.worker_heap_mib != null
                ? `${job.worker_resources.worker_heap_mib} MiB`
                : job.worker_resources.pool_heap} per JVM
            </p>}
            <p>
              <strong>Seed:</strong> {job.request?.discover?.seed ?? '-'}
            </p>

            <p>
              <strong>Progress:</strong>{' '}
              {progress ? `${progress.evaluations_done}/${progress.max_evaluations} (${progress.percentage}%)` : '-'}
            </p>
            {progress ? (
              <div className="progress-bar" aria-label="Optimization progress">
                <span style={{ width: `${Math.max(0, Math.min(100, progress.percentage || 0))}%` }} />
              </div>
            ) : null}
          </div>
        ) : (
          <p>Loading experiment details...</p>
        )}

        {error ? <p className="error">{error}</p> : null}

        {job?.status === 'running' || job?.status === 'queued' ? <p>Waiting for SSE updates...</p> : null}
        {job?.status === 'cancelling' ? <p>Cancelling experiment...</p> : null}
        {job?.status === 'cancelled' ? <p>Experiment cancelled. No results were kept.</p> : null}

        {job?.status === 'completed' ? (
          <>
            <details className="weighted-selection-card weighted-selection-panel">
              <summary className="weighted-selection-summary">
                <div>
                  <h3>Weighted Model Selection</h3>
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
                      <button disabled={modelSelectionPending} onClick={handleSelectModel} type="button">
                        {modelSelectionPending ? 'Submitting...' : 'Submit'}
                      </button>
                      <button className="link-button secondary" onClick={handleResetWeights} type="button">
                        Reset Weights
                      </button>
                    </div>

                    {modelSelectionError ? <p className="error">{modelSelectionError}</p> : null}
                    {modelSelectionResult ? (
                      <div className="selection-summary small muted">
                        <p>
                          <strong>Scope:</strong> Pareto front | <strong>Candidates considered:</strong>{' '}
                          {modelSelectionResult.candidate_count ?? 0} | <strong>Scalarized objective:</strong>{' '}
                          {formatObjectiveValue(modelSelectionResult.scalarized_objective)}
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
                            <p className="small muted" title={weightedSelectedSolution.modelDigest || undefined}>{weightedSelectedSolution.label}</p>
                          </div>
                        </div>

                        <PetriModelViewer
                          petri={weightedSelectedSolution.petri}
                          viewMode={modelPetriViewMode}
                          onViewModeChange={setModelPetriViewMode}
                          selectedFinalIndex={modelSelectedFinalIndex}
                          onSelectFinal={(index) => setModelFinalSelection({ solutionId: weightedSelectedSolution.id, index })}
                          image={modelPetriImage}
                          modeLabel="Selected model visualization mode"
                          imageAlt={modelPetriViewMode === 'bpmn' ? 'Selected model as BPMN rendered with PM4Py' : 'Selected Petri model rendered with PM4Py'}
                        />
                      </div>
                    ) : null}
                  </>
                ) : (
                  <p className="small muted">No metrics were recorded for this experiment, so weighting is unavailable.</p>
                )}
              </div>
            </details>

            <h3>Groups by objectives ({solutionGroups.length})</h3>
            <div className="header-row">
              <p className="small muted">
                Total recorded solutions: {solutions.length} | Showing: {solutions.length}
              </p>
            </div>
            {solutions.length === 0 ? <p>No solutions recorded for this experiment.</p> : null}

            {(job?.request?.constraints || []).length > 0 && <div className="status-box"><strong>User constraints:</strong> {job.request.constraints.map(c => formatConstraint(c)).join(' · ')}<p className="small muted">A model must pass semantic feasibility and every top-level condition to enter Pareto or final selection. Within OR groups any branch may satisfy the condition.</p></div>}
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
                        {group.paretoCount > 0 ? <span className="pareto-tag">pareto: {group.paretoCount}</span> : null}
                      </div>
                      <div className="small muted">
                        {group.size} solutions | {group.uniquePipelines} pipelines | best runtime:{' '}
                        {formatRuntime(group.best?.runtimeMs)}
                      </div>
                      <div className="small muted">
                        Objectives: [{group.objectives.map((value) => formatObjectiveValue(value)).join(', ')}]
                      </div>
                      {metricEntries.length > 0 ? (
                        <div className="solution-metric-lines small">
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
                    <h3>Group details</h3>
                    <p>
                      <strong>Solutions in group:</strong> {selectedGroup.size} | <strong>Distinct pipelines:</strong>{' '}
                      {selectedGroup.uniquePipelines} | <strong>Best runtime:</strong> {formatRuntime(selectedGroup.best?.runtimeMs)}
                    </p>
                    <p>
                      <strong>Group objectives:</strong>{' '}
                      [{selectedGroup.objectives.map((value) => formatObjectiveValue(value)).join(', ')}]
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
                          <span title={solution.modelDigest || 'No hay un digest del modelo almacenado.'}>{solution.label}</span>
                          <span className="small muted">{formatRuntime(solution.runtimeMs)}</span>
                        </button>
                      ))}
                    </div>

                    <h3>Solution details</h3>
                    <p><strong>Optimization eligibility:</strong> {selectedSolution.optimizationFeasible ? 'Eligible' : 'Excluded by model validity, evaluation error or user constraints'}</p>
                    {(job?.request?.constraints || []).length > 0 && <ul className="metric-list">{job.request.constraints.map((constraint, index) => <li key={index}><strong>{formatConstraint(constraint, selectedSolution.metrics, selectedSolution.familiarity)}</strong> · {selectedSolution.constraintValues[index + 1] >= 0 ? 'satisfied' : 'not satisfied'}</li>)}</ul>}
                    <p><strong>{selectedSolution.label}</strong></p>
                    <p className="model-digest"><strong>Model digest (SHA-256):</strong>{' '}<code>{selectedSolution.modelDigest || 'No disponible para este modelo.'}</code></p>
                    <p>
                      <strong>Model quality:</strong>{' '}
                      {selectedSolution.modelSchemaVersion === 3
                        ? (selectedSolution.isFeasible === true ? 'Feasible' : 'Excluded')
                        : 'Unavailable (no model)'}
                      {selectedSolution.modelSchemaVersion ? ` (schema v${selectedSolution.modelSchemaVersion})` : ''}
                    </p>
                    {selectedSolution.constraintViolations.length > 0 ? (
                      <p className="quality-violations">
                        <strong>Reasons:</strong> {selectedSolution.constraintViolations.join(', ')}
                      </p>
                    ) : null}
                    <p>
                      <strong>Runtime (ms):</strong> {selectedSolution.runtimeMs === null ? '-' : selectedSolution.runtimeMs}
                    </p>
                    <h4>Metrics</h4>
                    {hasAnyMetric(selectedSolution) ? (
                      <ul className="metric-list">
                        {orderedMetricEntries(selectedSolution.metrics, preferredMetricOrder).map(([key, value]) => (
                          <li key={key}>
                            <strong>{key}:</strong> {formatMetricValue(value)}
                          </li>
                        ))}
                      </ul>
                    ) : (
                      <p>No metrics associated.</p>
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
                      imageAlt={petriViewMode === 'bpmn' ? 'BPMN model rendered with PM4Py' : 'Petri model rendered with PM4Py'}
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
                  <p>Select a group to view details.</p>
                )}
              </section>
            </div>
          </>
        ) : null}
      </section>
    </main>
  )
}

import { useEffect, useReducer } from 'react'
import { cancelOptimization, downloadExperimentData, getExperiment, getExperimentSolutions, getEventsUrl, getOptimization } from '../api'
import { isCancelableStatus } from '../experimentPresentation'
import { modelIdentity } from '../modelIdentity'

const TERMINAL_LOAD_ERRORS = new Map([
  ['completed', 'Could not load final results'],
  ['failed', 'Optimization failed'],
  ['cancelled', 'Optimization cancelled'],
])

function toJsonSafe(raw) {
  try {
    return JSON.parse(raw)
  } catch (_error) {
    return null
  }
}

function metricPairsFromObjectives(objectives, metricsOrder) {
  if (!Array.isArray(objectives) || objectives.length === 0) return {}
  const pairs = {}
  objectives.forEach((objective, index) => {
    const key = metricsOrder[index] || `objective_${index + 1}`
    if (typeof objective === 'number' && Number.isFinite(objective)) {
      pairs[key] = Number((-objective).toFixed(6))
    } else {
      pairs[key] = objective
    }
  })
  return pairs
}

function mapDbSolution(item, index, metricsOrder, population = []) {
  const solutionId = item.solution_id || index + 1
  const storedMetrics = item.metrics && typeof item.metrics === 'object' && !Array.isArray(item.metrics) ? item.metrics : null
  return {
    id: `db-${solutionId}`,
    solutionId,
    ...modelIdentity(item, solutionId, population),
    pipeline: item.pipeline || {},
    runtimeMs: item.runtime_ms ?? null,
    metrics: storedMetrics || metricPairsFromObjectives(item.objectives, metricsOrder),
    objectives: Array.isArray(item.objectives) ? item.objectives : [],
    variables: Array.isArray(item.variables) ? item.variables : [],
    isPareto: Boolean(item.is_pareto),
    isFeasible: typeof item.is_feasible === 'boolean' ? item.is_feasible : null,
    optimizationFeasible: item.optimization_feasible ?? (item.is_feasible !== false && !(item.constraints || []).some(value => value < 0)),
    constraintValues: item.constraints || [],
    constraintViolations: Array.isArray(item.constraint_violations) ? item.constraint_violations : [],
    modelSchemaVersion: item.model_schema_version ?? null,
    petri: {
      places: Array.isArray(item.places) ? item.places : [],
      transitions: Array.isArray(item.transitions) ? item.transitions : [],
      arcs: Array.isArray(item.arcs) ? item.arcs : [],
      initial_marking: Array.isArray(item.initial_marking) ? item.initial_marking : [],
      final_marking: Array.isArray(item.final_marking) ? item.final_marking : null,
      final_markings: Array.isArray(item.final_markings) ? item.final_markings : [],
    },
  }
}

// A patch updates the data published by one asynchronous transition together.
function updateState(previous, patch) {
  return { ...previous, ...(typeof patch === 'function' ? patch(previous) : patch) }
}

export default function useResultsData(jobId) {
  const [state, update] = useReducer(updateState, {
    job: null, solutions: [], progress: null, error: '', cancelPending: false, downloadPending: false,
  })

  useEffect(() => {
    if (!jobId) return undefined
    let active = true
    let stream = null
    const autoRefreshKey = `results:auto-refresh:${jobId}`

    function wasAutoRefreshed() {
      try { return window.sessionStorage.getItem(autoRefreshKey) === '1' }
      catch (_error) { return false }
    }
    function setAutoRefreshMark(marked) {
      try {
        if (marked) window.sessionStorage.setItem(autoRefreshKey, '1')
        else window.sessionStorage.removeItem(autoRefreshKey)
      } catch (_error) {
        // Storage failures must not prevent loading results.
      }
    }

    async function loadDbData(experimentId, { allowEmpty = true } = {}) {
      const [experiment, payload] = await Promise.all([
        getExperiment(experimentId), getExperimentSolutions(experimentId, 'all'),
      ])
      if (!active) return 0
      const solutions = (payload.solutions || []).map((item, index) =>
        mapDbSolution(item, index, experiment.metrics || [], payload.solutions || [])
      )
      if (!allowEmpty && solutions.length === 0) return 0
      update({
        job: {
          job_id: experiment.experiment_id, status: 'completed',
          created_at: experiment.start_at, started_at: experiment.start_at, finished_at: experiment.end_at,
          request: {
            execution_name: experiment.experiment_name, log_path: experiment.log_path,
            metrics: experiment.metrics || [], constraints: experiment.constraints || [],
            discover: {
              max_evaluations: experiment.max_evals, population_size: experiment.pop_size,
              n_workers: experiment.workers, seed: experiment.seed,
            },
          },
        },
        progress: {
          job_id: experiment.experiment_id, status: 'completed',
          evaluations_done: experiment.max_evals || 0, max_evaluations: experiment.max_evals || 0, percentage: 100,
        },
        solutions,
      })
      return solutions.length
    }

    async function loadDbDataWithRetry(experimentId, attempts = 8, delayMs = 1200) {
      let lastError = null
      for (let attempt = 0; attempt < attempts; attempt += 1) {
        if (!active) return
        try {
          const isLast = attempt === attempts - 1
          const count = await loadDbData(experimentId, { allowEmpty: isLast })
          if (count > 0 || isLast) return
        } catch (error) { lastError = error }
        if (attempt < attempts - 1) await new Promise(resolve => setTimeout(resolve, delayMs))
      }
      if (lastError) throw lastError
    }

    function publishJob(current) {
      update({ job: current })
      update({ progress: current.progress || null })
    }

    function loadTerminalResults(current, status) {
      setAutoRefreshMark(false)
      if (status === 'completed') return loadDbDataWithRetry(jobId)
      else if (status === 'failed') update({ error: current?.error?.message || 'Optimization failed' })
    }

    async function bootstrap() {
      try {
        update({ error: '' })
        const current = await getOptimization(jobId)
        if (!active) return
        publishJob(current)
        if (TERMINAL_LOAD_ERRORS.has(current.status)) {
          update({ cancelPending: false })
          const loading = loadTerminalResults(current, current.status)
          if (current.status === 'completed') await loading
          return
        }
        stream = new EventSource(getEventsUrl(jobId))
        stream.addEventListener('status_changed', async event => {
          if (!active) return
          const payload = toJsonSafe(event.data)
          if (!payload) return
          const status = payload.status
          update(previous => ({ job: { ...(previous.job || {}), status } }))
          if (!TERMINAL_LOAD_ERRORS.has(status)) return
          if (status !== 'cancelled') update({ cancelPending: false })
          if (status === 'completed' && !wasAutoRefreshed()) {
            setAutoRefreshMark(true)
            window.location.reload()
            return
          }
          stream?.close()
          try {
            const latest = await getOptimization(jobId)
            if (!active) return
            publishJob(latest)
            const loading = loadTerminalResults(latest, status)
            if (status === 'completed') await loading
          } catch (loadError) {
            if (active) update({ error: loadError.message || TERMINAL_LOAD_ERRORS.get(status) })
          } finally {
            if (status === 'cancelled' && active) update({ cancelPending: false })
          }
        })
        stream.addEventListener('progress', event => {
          if (!active) return
          const payload = toJsonSafe(event.data)
          if (payload) update({ progress: payload })
        })
        stream.addEventListener('error', () => {
          if (!active) return
        })
      } catch (loadError) {
        if (!active) return
        if (loadError?.status === 404) {
          try { await loadDbData(jobId, { allowEmpty: true }) }
          catch (error) { if (active) update({ error: error.message || 'Could not load historical experiment' }) }
        } else update({ error: loadError.message || 'Could not load experiment' })
      }
    }
    bootstrap()
    return () => { active = false; stream?.close() }
  }, [jobId])

  async function handleCancel() {
    if (!jobId || !isCancelableStatus(state.job?.status) || state.cancelPending) return
    update({ error: '', cancelPending: true })
    try {
      const payload = await cancelOptimization(jobId)
      const status = payload.status || 'cancelling'
      update(previous => ({
        job: { ...(previous.job || {}), status },
        progress: previous.progress ? { ...previous.progress, status } : previous.progress,
      }))
    } catch (error) { update({ error: error.message || 'Could not cancel experiment', cancelPending: false }) }
  }

  async function handleDownloadData() {
    if (!jobId || state.job?.status !== 'completed' || state.downloadPending) return
    update({ error: '', downloadPending: true })
    try {
      const { blob, filename } = await downloadExperimentData(jobId)
      const url = URL.createObjectURL(blob)
      const anchor = document.createElement('a')
      anchor.href = url
      anchor.download = filename
      document.body.appendChild(anchor)
      anchor.click()
      anchor.remove()
      URL.revokeObjectURL(url)
    } catch (error) { update({ error: error.message || 'Could not download experiment data' }) }
    finally { update({ downloadPending: false }) }
  }
  return { ...state, handleCancel, handleDownloadData }
}

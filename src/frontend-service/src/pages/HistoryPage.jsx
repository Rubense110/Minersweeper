import { useEffect, useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import { isCancelableStatus, toLocalDate } from '../experimentPresentation'
import { cancelOptimization, deleteExperiment, listExperiments, listOptimizations } from '../api'

function normalizeDbExperiment(item) {
  return {
    id: item.experiment_id,
    name: item.experiment_name || item.experiment_id,
    status: 'completed',
    logPath: item.log_path || '-',
    metrics: Array.isArray(item.metrics) ? item.metrics : [],
    maxEvaluations: item.max_evals ?? '-',
    populationSize: item.pop_size ?? '-',
    workers: item.workers ?? '-',
    seed: item.seed ?? '-',
    createdAt: item.start_at,
    finishedAt: item.end_at,
    counts: item.counts || { all_solutions: 0, pareto_solutions: 0 },
  }
}

function normalizeLiveJob(item) {
  const discover = item.request?.discover || {}
  const counts = item.result_summary?.counts || { all_solutions: 0, pareto_solutions: 0 }
  return {
    id: item.job_id,
    name: item.request?.execution_name || item.job_id,
    status: item.status || 'unknown',
    logPath: item.request?.log_path || '-',
    metrics: Array.isArray(item.request?.metrics) ? item.request.metrics : [],
    maxEvaluations: discover.max_evaluations ?? '-',
    populationSize: discover.population_size ?? '-',
    workers: discover.n_workers ?? '-',
    seed: discover.seed ?? '-',
    createdAt: item.created_at,
    finishedAt: item.finished_at,
    counts,
  }
}

export default function HistoryPage() {
  const [items, setItems] = useState([])
  const [loading, setLoading] = useState(true)
  const [source, setSource] = useState('db')
  const [error, setError] = useState('')
  const [cancellingId, setCancellingId] = useState('')
  const [deletingId, setDeletingId] = useState('')
  const [query, setQuery] = useState('')

  useEffect(() => {
    let active = true

    async function load() {
      setLoading(true)
      setError('')
      try {
        const fromDb = await listExperiments()
        if (!active) return
        setSource('db')
        setItems((fromDb.experiments || []).map(normalizeDbExperiment))
      } catch (_dbError) {
        try {
          const fromLive = await listOptimizations()
          if (!active) return
          setSource('jobs')
          setItems((fromLive.jobs || []).map(normalizeLiveJob))
        } catch (loadError) {
          if (!active) return
          setError(loadError.message || 'Could not load history')
        }
      } finally {
        if (active) setLoading(false)
      }
    }

    load()
    return () => {
      active = false
    }
  }, [])

  const filteredItems = useMemo(() => {
    const term = query.trim().toLowerCase()
    if (!term) return items
    return items.filter((item) =>
      `${item.name} ${item.id} ${item.logPath} ${item.metrics.join(' ')} ${item.status}`.toLowerCase().includes(term)
    )
  }, [items, query])

  async function handleCancel(jobId) {
    setError('')
    setCancellingId(jobId)
    try {
      const payload = await cancelOptimization(jobId)
      setItems((previous) =>
        previous.map((item) =>
          item.id === jobId
            ? {
                ...item,
                status: payload.status || 'cancelling',
              }
            : item
        )
      )
    } catch (cancelError) {
      setError(cancelError.message || 'Could not cancel experiment')
    } finally {
      setCancellingId('')
    }
  }

  async function handleDelete(item) {
    const confirmed = window.confirm(`Delete experiment "${item.name}" and all its stored solutions?`)
    if (!confirmed) return

    setError('')
    setDeletingId(item.id)
    try {
      await deleteExperiment(item.id)
      setItems((previous) => previous.filter((entry) => entry.id !== item.id))
    } catch (deleteError) {
      setError(deleteError.message || 'Could not delete experiment')
    } finally {
      setDeletingId('')
    }
  }

  return (
    <main className="page">
      <div className="page-header">
        <div>
          <p className="eyebrow">Archive &amp; Active Jobs</p>
          <h2>Experiment History</h2>
          <p className="page-subtitle">
            Inspect completed optimizations, monitor active runs, or open a population for structural exploration.
          </p>
        </div>
        <div className="inline-actions">
          <span className="meta-pill">Source: {source === 'db' ? 'database' : 'in-memory jobs'}</span>
          <Link className="link-button" to="/run">
            New Experiment
          </Link>
        </div>
      </div>

      <section className="card">
        {items.length > 0 ? (
          <div className="history-toolbar">
            <input
              aria-label="Filter experiments"
              className="history-search"
              onChange={(event) => setQuery(event.target.value)}
              placeholder="Filter by name, log, ID, or metric..."
              type="search"
              value={query}
            />
            <span className="small muted tabular-nums">
              Showing {filteredItems.length} of {items.length} experiment{items.length === 1 ? '' : 's'}
            </span>
          </div>
        ) : null}

        {loading ? (
          <div className="live-banner">
            <span className="spinner" aria-hidden="true" />
            <span>Loading history...</span>
          </div>
        ) : null}
        {error ? <p className="error" role="alert">{error}</p> : null}
        {!loading && !error && items.length === 0 ? (
          <div className="empty-state">
            <p>No saved experiments yet.</p>
            <Link className="link-button" to="/run">
              Start your first experiment
            </Link>
          </div>
        ) : null}
        {!loading && !error && items.length > 0 && filteredItems.length === 0 ? (
          <div className="empty-state">
            <p>No experiments match &ldquo;{query}&rdquo;.</p>
            <button className="btn-secondary" onClick={() => setQuery('')} type="button">
              Clear filter
            </button>
          </div>
        ) : null}

        <div className="history-grid">
          {filteredItems.map((item) => (
            <article className="history-card" key={item.id}>
              <div className="header-row">
                <h3>{item.name}</h3>
                <span className={`status-pill status-${item.status}`}>{item.status}</span>
              </div>

              <p className="history-id">{item.id}</p>

              <div className="history-meta-list">
                <p>
                  <strong className="muted">Log:</strong> <span>{item.logPath}</span>
                </p>
                <div className="metric-chip-row" aria-label="Experiment metrics">
                  {item.metrics.length ? (
                    item.metrics.map((metric) => (
                      <span className="chip chip-accent" key={metric}>
                        {metric}
                      </span>
                    ))
                  ) : (
                    <span className="chip">Default metrics</span>
                  )}
                </div>
              </div>

              <div className="history-stats-row">
                <div className="history-stat">
                  <span className="history-stat-label">Evaluations</span>
                  <span className="history-stat-val">{item.maxEvaluations}</span>
                </div>
                <div className="history-stat">
                  <span className="history-stat-label">Population</span>
                  <span className="history-stat-val">{item.populationSize}</span>
                </div>
                <div className="history-stat">
                  <span className="history-stat-label">Workers</span>
                  <span className="history-stat-val">{item.workers}</span>
                </div>
                <div className="history-stat">
                  <span className="history-stat-label">Seed</span>
                  <span className="history-stat-val">{item.seed}</span>
                </div>
              </div>

              <div className="header-row small">
                <span className="tabular-nums">
                  <strong>Solutions:</strong> {item.counts.all_solutions ?? 0}{' '}
                  <span className="pareto-tag">Pareto: {item.counts.pareto_solutions ?? 0}</span>
                </span>
                <span className="muted">
                  Start: {toLocalDate(item.createdAt)} · End: {toLocalDate(item.finishedAt)}
                </span>
              </div>

              <div className="history-card-footer">
                <div className="inline-actions">
                  <Link className="link-button btn-sm" to={`/results/${item.id}`}>
                    View Results
                  </Link>
                  {source === 'db' && (
                    <Link className="link-button secondary btn-sm" to={`/experiments/${item.id}/exploration`}>
                      Explore Population
                    </Link>
                  )}
                </div>

                <div className="inline-actions">
                  {source === 'jobs' && isCancelableStatus(item.status) ? (
                    <button
                      className="link-button danger btn-sm"
                      disabled={cancellingId === item.id}
                      onClick={() => handleCancel(item.id)}
                      type="button"
                    >
                      {cancellingId === item.id ? 'Cancelling...' : 'Cancel'}
                    </button>
                  ) : null}
                  {source === 'db' ? (
                    <button
                      className="btn-ghost-danger btn-sm"
                      disabled={deletingId === item.id}
                      onClick={() => handleDelete(item)}
                      type="button"
                    >
                      {deletingId === item.id ? 'Deleting...' : 'Delete'}
                    </button>
                  ) : null}
                </div>
              </div>
            </article>
          ))}
        </div>
      </section>
    </main>
  )
}

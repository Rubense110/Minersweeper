import { test as base, expect } from '@playwright/test'

export { expect }
export const test = base.extend({
  page: async ({ page }, use) => {
    const errors = []
    page.on('pageerror', error => errors.push(error.message))
    // A forgotten mock must fail locally instead of contacting a running API.
    await page.route('http://localhost:8080/**', route => route.abort())
    await page.route('https://fonts.googleapis.com/**', route => route.abort())
    await use(page)
    expect(errors).toEqual([])
  },
})

export async function installApi(page, options = {}) {
  await page.addInitScript(options => {
    Object.defineProperty(navigator, 'hardwareConcurrency', { value: 8 })
    sessionStorage.setItem('results:auto-refresh:fixture', '1')
    const graph = {
      places: [{ id: 'p0' }, { id: 'p1' }],
      transitions: [{ id: 't', label: 'tau', invisible: false }],
      arcs: [{ source: 'p0', target: 't', weight: 2 }, { source: 't', target: 'p1', weight: 3 }],
      initial_marking: [{ place_id: 'p0', tokens: 2 }],
      final_marking: [{ place_id: 'p1', tokens: 3 }],
      final_markings: [[{ place_id: 'p1', tokens: 3 }], []],
    }
    const solutions = (options.emptyPopulation ? [] : [1, 2]).map(id => ({
      ...graph, solution_id: id, objectives: [-1 + id / 10], metrics: { fitness: 1 - id / 10 },
      is_feasible: true, is_pareto: true, model_schema_version: 3, pipeline: {},
    }))
    const experiment = {
      experiment_id: 'fixture', experiment_name: 'Browser fixture', metrics: ['fitness'],
      max_evals: 2, pop_size: 2, workers: 1, log_path: 'tiny.xes',
    }
    const state = window.__test = {
      requests: [], renders: [], urls: [], revoked: [], streams: [],
      status: options.status || 'completed',
    }
    const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL)
    URL.createObjectURL = blob => { const url = create(blob); state.urls.push(url); return url }
    URL.revokeObjectURL = url => { state.revoked.push(url); revoke(url) }
    window.EventSource = class {
      constructor(url) { this.url = url; this.handlers = {}; this.closed = false; state.streams.push(this) }
      addEventListener(name, handler) { this.handlers[name] = handler }
      close() { this.closed = true }
    }
    state.emit = (name, data) => state.streams.at(-1).handlers[name]({ data: JSON.stringify(data) })
    const json = (body, status = 200) => new Response(JSON.stringify(body), {
      status, headers: { 'Content-Type': 'application/json' },
    })
    window.fetch = async (url, init = {}) => {
      const path = new URL(url, location.href).pathname
      const method = init.method || 'GET'
      const body = init.body ? JSON.parse(init.body) : null
      state.requests.push({ path, method, body })
      if (path === '/explorations/pending' && options.exploration) {
        state.explorationCalls = (state.explorationCalls || 0) + 1
        return new Promise(resolve => { state.finishExploration = () => resolve(json({
          exploration_id: 'pending', experiment_id: 'fixture', status: 'running', representation: 'petri',
        })) })
      }
      if (path.endsWith('/render')) return new Promise(resolve => {
        state.renders.push({ path, body, finish(status = 200, message = '') {
          resolve(status === 200
            ? new Response('<svg xmlns="http://www.w3.org/2000/svg"><text>fixture</text></svg>', { headers: { 'Content-Type': 'image/svg+xml' } })
            : json({ message }, status))
        } })
      })
      if (path.endsWith('/cancel')) { state.status = 'cancelling'; return json({ status: state.status }) }
      if (path === '/optimizations' && method === 'POST') return json({ job_id: 'fixture', status: 'queued' })
      if (path === '/optimizations') return json({ jobs: [{ job_id: 'fixture', status: 'running', request: { execution_name: 'Live fixture' } }] })
      if (path === '/optimizations/fixture') {
        if (options.historical) return json({ message: 'not found' }, 404)
        if (state.deferJob) await new Promise(resolve => { state.releaseJob = resolve })
        return json({ job_id: 'fixture', status: state.status, error: { message: 'Fixture failure' },
          request: { execution_name: 'Browser fixture', metrics: ['fitness'] },
          progress: { evaluations_done: 1, max_evaluations: 2, percentage: 50 } })
      }
      if (path.endsWith('/solutions')) return json({ solutions: options.emptyPareto ? solutions.map(s => ({ ...s, is_pareto: false })) : solutions })
      if (path.endsWith('/select-model')) return json({ selected_solution_id: 1, candidate_count: 2 })
      if (path === '/experiments') return options.historyFailure ? json({ message: 'DB unavailable' }, 500) : json({ experiments: [experiment] })
      if (path === '/experiments/fixture') return json(method === 'DELETE' ? { deleted: true } : experiment)
      if (path === '/logs') return json({ logs: ['tiny.xes'] })
      throw new Error(`Unmocked API: ${method} ${path}`)
    }
  }, options)
}

export async function finishRender(page, index, status = 200, message = '') {
  await expect.poll(() => page.evaluate(() => window.__test.renders.length)).toBeGreaterThan(index)
  await page.evaluate(async ({ index, status, message }) => {
    window.__test.renders[index].finish(status, message)
    await new Promise(requestAnimationFrame)
  }, { index, status, message })
}

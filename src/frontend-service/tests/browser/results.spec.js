import { test, expect, installApi, finishRender } from './fixtures'

const detail = page => page.locator('.solution-detail')

test('images preserve semantic markings and ignore late responses after changing notation', async ({ page }) => {
  await installApi(page)
  await page.goto('/results/fixture')
  await detail(page).getByRole('button', { name: 'PM4Py image', exact: true }).click()
  await finishRender(page, 0)
  await expect(detail(page).locator('img')).toBeVisible()
  const initial = await page.evaluate(() => window.__test.renders[0].body)
  expect(initial.initial_marking).toEqual([{ place_id: 'p0', tokens: 2 }])
  expect(initial.final_marking).toEqual([{ place_id: 'p1', tokens: 3 }])
  expect(initial.transitions[0].invisible).toBe(false)
  await detail(page).locator('button').filter({ has: page.locator('.marking-final-number', { hasText: '#2' }) }).click()
  await expect.poll(() => page.evaluate(() => window.__test.renders.length)).toBe(2)
  expect(await page.evaluate(() => window.__test.renders[1].body.final_marking)).toEqual([])
  await detail(page).getByRole('button', { name: 'PM4Py BPMN', exact: true }).click()
  await finishRender(page, 2)
  await expect(detail(page).locator('img')).toBeVisible()
  const url = await detail(page).locator('img').getAttribute('src')
  await finishRender(page, 1)
  await expect(detail(page).locator('img')).toHaveAttribute('src', url)
  expect(await page.evaluate(() => window.__test.renders[2].path)).toBe('/bpmn/render')
  expect(await page.evaluate(() => window.__test.urls.length)).toBe(2)
  expect(await page.evaluate(() => window.__test.revoked)).toHaveLength(1)
})

test('detail and weighted preview remain independent and resetting weights ignores pending errors', async ({ page }) => {
  await installApi(page)
  await page.goto('/results/fixture')
  await page.getByRole('button', { name: /^Group #2 / }).click()
  await detail(page).getByRole('button', { name: 'PM4Py image', exact: true }).click()
  await finishRender(page, 0)
  const detailUrl = await detail(page).locator('img').getAttribute('src')
  await page.locator('details.weighted-selection-panel').evaluate(el => { el.open = true })
  await page.locator('.weighted-selection-content').getByRole('button', { name: 'Submit', exact: true }).click()
  const preview = page.locator('.weighted-selection-preview')
  await preview.getByRole('button', { name: 'PM4Py image', exact: true }).click()
  await finishRender(page, 1)
  await expect(preview.locator('img')).toBeVisible()
  await preview.getByRole('button', { name: 'PM4Py BPMN', exact: true }).click()
  await page.getByRole('button', { name: 'Reset Weights', exact: true }).click()
  await finishRender(page, 2, 500, 'obsolete failure')
  await expect(preview).toHaveCount(0)
  await expect(page.getByText('obsolete failure')).toHaveCount(0)
  await expect(detail(page).locator('img')).toHaveAttribute('src', detailUrl)
})

test('current render errors are shown and returning to interactive clears them', async ({ page }) => {
  await installApi(page)
  await page.goto('/results/fixture')
  await detail(page).getByRole('button', { name: 'PM4Py image', exact: true }).click()
  await finishRender(page, 0, 500, 'render fixture failed')
  await expect(detail(page).getByText('render fixture failed')).toBeVisible()
  await detail(page).getByRole('button', { name: 'Interactive', exact: true }).click()
  await expect(detail(page).getByText('render fixture failed')).toHaveCount(0)
})

test('navigation revokes image URLs and pending renders cannot allocate another URL', async ({ page }) => {
  await installApi(page)
  await page.goto('/results/fixture')
  await detail(page).getByRole('button', { name: 'PM4Py image', exact: true }).click()
  await finishRender(page, 0)
  await expect(detail(page).locator('img')).toBeVisible()
  await detail(page).getByRole('button', { name: 'PM4Py BPMN', exact: true }).click()
  await page.getByRole('navigation').getByRole('link', { name: 'History', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Experiment History' })).toBeVisible()
  await finishRender(page, 1)
  const state = await page.evaluate(() => ({ urls: window.__test.urls, revoked: window.__test.revoked }))
  expect(state.urls).toHaveLength(1)
  expect(state.revoked).toEqual(state.urls)
})

test('SSE completion updates progress, closes the stream and loads persisted results', async ({ page }) => {
  await installApi(page, { status: 'running' })
  await page.goto('/results/fixture')
  await expect.poll(() => page.evaluate(() => window.__test.streams.length)).toBeGreaterThan(0)
  await page.evaluate(async () => {
    window.__test.emit('progress', { evaluations_done: 2, max_evaluations: 2, percentage: 100 })
    window.__test.status = 'completed'
    await window.__test.emit('status_changed', { status: 'completed' })
  })
  await expect(detail(page)).toBeVisible()
  expect(await page.evaluate(() => window.__test.streams.at(-1).closed)).toBe(true)
  expect(await page.evaluate(() => sessionStorage.getItem('results:auto-refresh:fixture'))).toBe(null)
})

for (const status of ['failed', 'cancelled']) {
  test(`SSE ${status} settles the job and closes its subscription`, async ({ page }) => {
    await installApi(page, { status: 'running' })
    await page.goto('/results/fixture')
    await expect(page.getByRole('button', { name: 'Cancel', exact: true })).toBeVisible()
    if (status === 'cancelled') {
      await page.getByRole('button', { name: 'Cancel', exact: true }).click()
      await expect(page.getByText('Cancelling experiment...', { exact: true })).toBeVisible()
    }
    await page.evaluate(async status => {
      window.__test.status = status
      await window.__test.emit('status_changed', { status })
    }, status)
    await expect(page.getByText(status === 'failed' ? 'Fixture failure' : 'Experiment cancelled. No results were kept.', { exact: true })).toBeVisible()
    expect(await page.evaluate(() => window.__test.streams.at(-1).closed)).toBe(true)
  })
}

test('unmount during terminal fetch prevents late result publication', async ({ page }) => {
  await installApi(page, { status: 'running' })
  await page.goto('/results/fixture')
  await expect.poll(() => page.evaluate(() => window.__test.streams.length)).toBeGreaterThan(0)
  await page.evaluate(() => {
    window.__test.status = 'completed'
    window.__test.deferJob = true
    window.__test.delivery = window.__test.emit('status_changed', { status: 'completed' })
  })
  await expect.poll(() => page.evaluate(() => Boolean(window.__test.releaseJob))).toBe(true)
  await page.getByRole('navigation').getByRole('link', { name: 'History', exact: true }).click()
  await page.evaluate(async () => { window.__test.releaseJob(); await window.__test.delivery })
  await expect(page.getByRole('heading', { name: 'Experiment History' })).toBeVisible()
  expect(await page.evaluate(() => window.__test.requests.filter(r => r.path.endsWith('/solutions')))).toHaveLength(0)
})

test('historical results load from the database after job 404 without opening SSE', async ({ page }) => {
  await installApi(page, { historical: true })
  await page.goto('/results/fixture')
  await expect(detail(page)).toBeVisible()
  expect(await page.evaluate(() => window.__test.streams)).toHaveLength(0)
})

test('an empty Pareto remains empty while the full population can be inspected', async ({ page }) => {
  await installApi(page, { emptyPareto: true })
  await page.goto('/results/fixture')
  await expect(detail(page)).toBeVisible()
  await expect(page.getByText('Empty Pareto front: no eligible non-dominated models.', { exact: true })).toBeVisible()
})

test('terminal bootstrap retries empty persisted populations and accepts the final empty result', async ({ page }) => {
  await installApi(page)
  await page.clock.install()
  await page.addInitScript(() => {
    const originalFetch = window.fetch
    window.fetch = async (url, options) => {
      if (new URL(url, location.href).pathname.endsWith('/solutions')) {
        window.__test.emptyAttempts = (window.__test.emptyAttempts || 0) + 1
        return new Response(JSON.stringify({ solutions: [] }), { headers: { 'Content-Type': 'application/json' } })
      }
      return originalFetch(url, options)
    }
  })
  await page.goto('/results/fixture')
  for (let attempt = 1; attempt <= 8; attempt += 1) {
    await expect.poll(() => page.evaluate(() => window.__test.emptyAttempts)).toBe(attempt)
    if (attempt < 8) await page.clock.runFor(1200)
  }
  await expect(page.getByText('No solutions recorded for this experiment.', { exact: true })).toBeVisible()
  expect(await page.evaluate(() => window.__test.streams)).toHaveLength(0)
  expect(await page.evaluate(() => sessionStorage.getItem('results:auto-refresh:fixture'))).toBe(null)
})

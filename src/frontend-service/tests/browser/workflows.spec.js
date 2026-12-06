import { test, expect, installApi } from './fixtures'

test('the experiment form submits established defaults, an explicit seed and selected metrics', async ({ page }) => {
  await installApi(page, { status: 'running' })
  await page.goto('/run')
  await expect(page.getByText('1 logs detected', { exact: true })).toBeVisible()
  await expect(page.getByLabel('Workers', { exact: true })).toHaveValue('4')
  await page.getByLabel('Experiment name', { exact: true }).fill('test experiment')
  await page.getByLabel('Seed', { exact: true }).fill('9007199254740991')
  await page.getByRole('button', { name: 'Start optimization', exact: true }).click()
  await expect(page).toHaveURL(/\/results\/fixture$/)
  const request = await page.evaluate(() => window.__test.requests.find(r => r.path === '/optimizations' && r.method === 'POST').body)
  expect(request).toMatchObject({
    execution_name: 'test experiment', log_path: 'tiny.xes', seed: 9007199254740991,
    max_evaluations: 1836, population_size: 36, n_partitions: 4, n_workers: 4,
    conformance_mode: 'replay-token', metrics: ['fitness', 'precision', 'simplicity', 'generalisation'],
    constraints: [], excluded_miners: ['ilp', 'hybrid_ilp'],
  })
})

test('history deletion requires confirmation and removes the chosen experiment', async ({ page }) => {
  await installApi(page)
  await page.goto('/history')
  await expect(page.getByText('Browser fixture', { exact: true })).toBeVisible()
  page.once('dialog', dialog => dialog.dismiss())
  await page.getByRole('button', { name: 'Delete', exact: true }).click()
  expect(await page.evaluate(() => window.__test.requests.filter(r => r.method === 'DELETE'))).toHaveLength(0)
  page.once('dialog', dialog => dialog.accept())
  await page.getByRole('button', { name: 'Delete', exact: true }).click()
  await expect(page.getByText('No saved experiments yet.', { exact: true })).toBeVisible()
  expect(await page.evaluate(() => window.__test.requests.filter(r => r.method === 'DELETE').map(r => r.path))).toEqual(['/experiments/fixture'])
})

test('history falls back to live jobs and can request cancellation', async ({ page }) => {
  await installApi(page, { historyFailure: true })
  await page.goto('/history')
  await expect(page.getByText('Source: in-memory jobs', { exact: true })).toBeVisible()
  await expect(page.getByText('Live fixture', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'Cancel', exact: true }).click()
  await expect(page.locator('.status-cancelling')).toBeVisible()
  expect(await page.evaluate(() => window.__test.requests.filter(r => r.path.endsWith('/cancel')))).toHaveLength(1)
})

test('an exploration response arriving after navigation cannot publish or schedule polling', async ({ page }) => {
  await installApi(page, { exploration: true })
  await page.clock.install()
  await page.goto('/exploration/pending')
  await expect.poll(() => page.evaluate(() => Boolean(window.__test.finishExploration))).toBe(true)
  const callsBeforeNavigation = await page.evaluate(() => window.__test.explorationCalls)
  await page.getByRole('navigation').getByRole('link', { name: 'History', exact: true }).click()
  await page.evaluate(async () => { window.__test.finishExploration(); await Promise.resolve(); await Promise.resolve() })
  await page.clock.runFor(1400)
  await expect(page.getByRole('heading', { name: 'Experiment History' })).toBeVisible()
  expect(await page.evaluate(() => window.__test.explorationCalls)).toBe(callsBeforeNavigation)
})

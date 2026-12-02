import { test, expect, installApi } from './fixtures'

const SPANISH_RE = /\b(Exploración|Superposición|Puntos de variación|Plantilla común|Procedencia|Individuos|Alternativa|Explorar población|sin digest|No disponible)\b/i

test('RunPage constraint builder, metric reset, and English UI work without overflow', async ({ page }) => {
  await installApi(page)
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto('/run')

  await expect(page.getByRole('navigation').getByRole('link', { name: 'Exploration', exact: true })).toBeVisible()
  await expect(page.locator('body')).not.toContainText(SPANISH_RE)

  // Uncheck a default metric, then restore defaults
  await page.getByLabel('fitness', { exact: true }).uncheck()
  await expect(page.getByText('3 selected', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'Reset defaults', exact: true }).click()
  await expect(page.getByText('4 selected', { exact: true })).toBeVisible()

  // Add top-level constraint and OR group, then remove them
  await page.getByRole('button', { name: 'Add constraint', exact: true }).click()
  await expect(page.getByLabel('Threshold for constraint 1')).toBeVisible()
  await page.getByRole('button', { name: 'Add OR group', exact: true }).click()
  await expect(page.getByText('Group 2')).toBeVisible()
  await page.getByRole('button', { name: 'Remove constraint 2', exact: true }).click()
  await expect(page.getByText('Group 2')).toHaveCount(0)

  const hasOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth)
  expect(hasOverflow).toBe(false)
})

test('HistoryPage client-side filter works and keeps English labels', async ({ page }) => {
  await installApi(page)
  await page.goto('/history')
  await expect(page.getByRole('link', { name: 'Explore Population', exact: true })).toBeVisible()
  await expect(page.locator('body')).not.toContainText(SPANISH_RE)

  const search = page.getByLabel('Filter experiments', { exact: true })
  await search.fill('nonexistent-run-xyz')
  await expect(page.getByText('No experiments match “nonexistent-run-xyz”.')).toBeVisible()
  await page.getByRole('button', { name: 'Clear filter', exact: true }).click()
  await expect(page.getByText('Browser fixture', { exact: true })).toBeVisible()
})

test('ExplorationPage completed analysis renders Overlay, Variation Points, and Template in English', async ({ page }) => {
  await page.addInitScript(() => {
    const petri = {
      places: [{ id: 'p0', label: 'Start' }, { id: 'p1', label: 'End' }],
      transitions: [{ id: 't1', label: 'Review', invisible: false }],
      arcs: [{ id: 'a1', source: 'p0', target: 't1', weight: 1 }, { id: 'a2', source: 't1', target: 'p1', weight: 1 }],
      initial_marking: [{ place_id: 'p0', tokens: 1 }],
      final_marking: [{ place_id: 'p1', tokens: 1 }],
      final_markings: [[{ place_id: 'p1', tokens: 1 }]],
    }
    const exploration = {
      exploration_id: 'done-1',
      experiment_id: 'fixture',
      experiment_name: 'Exploration fixture',
      status: 'completed',
      version: 'structural-exploration-v2',
      representation: 'petri',
      population_size: 2,
      statistics: { common_nodes: 2, common_arcs: 2, ambiguous_original_nodes: 0, variation_regions: 1, variation_depth: 1, analysis_seconds: 0.42 },
      references: {
        merging: { title: 'La Rosa et al.', url: 'https://example.org/m' },
        variation: { title: 'RPST', url: 'https://example.org/v' },
        template: { title: 'Templates', url: 'https://example.org/t' },
      },
      models: [
        { model_id: 'm1', display_name: 'Model A', solution_id: 1, evaluation_id: 1, pipeline: { miner: { variant: 'inductive' } }, metrics: { fitness: 0.95, precision: 0.9, generalisation: 0.85, simplicity: 0.8 } },
        { model_id: 'm2', display_name: 'Model B', solution_id: 2, evaluation_id: 2, pipeline: { miner: { variant: 'split' } }, metrics: { fitness: 0.9, precision: 0.92, generalisation: 0.88, simplicity: 0.82 } },
      ],
    }
    const merging = {
      nodes: [{ id: 't1', label: 'Review', kind: 'transition', support: 2, common: true, model_ids: ['m1', 'm2'] }],
      edges: [],
      activities: { nodes: [{ id: 't1', label: 'Review', kind: 'transition', support: 2, common: true, model_ids: ['m1', 'm2'] }], edges: [] },
    }
    const variation = {
      max_depth: 1,
      boundary_details: { b1: { label: 'Start', description: 'Start' }, b2: { label: 'End', description: 'End' } },
      regions: [
        {
          id: 'root', parent_id: null, label: 'Population', scope: 'global', support: 2, depth: 0, entries: [], exits: [], children: ['vp1'], is_variation_point: false,
          alternatives: [{ id: 'g1', support: 2, node_count: 3, invisible_transitions: 0, arc_count: 2, visible_activities: ['Review'], model_ids: ['m1', 'm2'], sources: [{ model_id: 'm1', node_ids: ['p0', 't1', 'p1'], arc_ids: ['a1', 'a2'], entry_ids: [], exit_ids: [] }] }],
        },
        {
          id: 'vp1', parent_id: 'root', label: 'Region 1', scope: 'local', interface_status: 'validated_shared_entry_exit', is_variation_point: true, support: 2, depth: 1, entries: ['b1'], exits: ['b2'], children: [],
          alternatives: [
            { id: 'alt1', support: 1, node_count: 1, invisible_transitions: 0, arc_count: 2, visible_activities: ['Review'], model_ids: ['m1'], sources: [{ model_id: 'm1', node_ids: ['t1'], arc_ids: ['a1', 'a2'], entry_ids: ['p0'], exit_ids: ['p1'] }] },
            { id: 'alt2', support: 1, node_count: 1, invisible_transitions: 0, arc_count: 2, visible_activities: ['Review'], model_ids: ['m2'], sources: [{ model_id: 'm2', node_ids: ['t1'], arc_ids: ['a1', 'a2'], entry_ids: ['p0'], exit_ids: ['p1'] }] },
          ],
        },
      ],
      additional_regions: [],
    }
    const template = {
      common_core_empty: false,
      nodes: merging.nodes,
      edges: [],
      blocks: [{ id: 'blk1', label: 'Block 1', support: 2, model_ids: ['m1', 'm2'], multiple_occurrences: false, alternatives: variation.regions[1].alternatives }],
    }
    const json = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
    window.fetch = async (url) => {
      const p = new URL(url, location.href).pathname
      if (p === '/experiments') return json({ experiments: [] })
      if (p === '/explorations/done-1') return json(exploration)
      if (p === '/explorations/done-1/views/merging') return json(merging)
      if (p === '/explorations/done-1/views/variation') return json(variation)
      if (p === '/explorations/done-1/views/template') return json(template)
      if (p.startsWith('/explorations/done-1/models/')) {
        return json({ ...petri, display_name: 'Model A', solution_id: 1, evaluation_id: 1, metrics_status: 'ok', is_feasible: true, metrics: exploration.models[0].metrics, pipeline: exploration.models[0].pipeline, pnml_sha256: 'a'.repeat(64), constraint_violations: [] })
      }
      throw new Error(`Unmocked ${p}`)
    }
  })

  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto('/exploration/done-1')

  await expect(page.getByRole('heading', { name: 'Model Exploration' })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Overlay', exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Variation Points', exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Common / Variable Template', exact: true })).toBeVisible()
  await expect(page.locator('body')).not.toContainText(SPANISH_RE)

  // Switch to Variation Points and verify English labels + fragment preview renders cleanly
  await page.getByRole('button', { name: 'Variation Points', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Region Tree' })).toBeVisible()
  await expect(page.getByText('Compare variation point alternatives')).toBeVisible()
  await expect(page.locator('body')).not.toContainText(SPANISH_RE)

  // Switch to Template tab
  await page.getByRole('button', { name: 'Common / Variable Template', exact: true }).click()
  await expect(page.getByText('Query which structures from different blocks co-occur')).toBeVisible()

  // Click model in Provenance & Metrics table and check Original Petri Net renders
  await page.getByRole('button', { name: 'Model A', exact: true }).click()
  await expect(page.getByRole('link', { name: 'Download original PNML', exact: true })).toBeVisible()
  await expect(page.locator('body')).not.toContainText(SPANISH_RE)

  const hasOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth)
  expect(hasOverflow).toBe(false)
})

test('mobile viewport renders Run, History, and Results without horizontal overflow', async ({ page }) => {
  await installApi(page)
  await page.setViewportSize({ width: 390, height: 844 })
  for (const route of ['/run', '/history', '/results/fixture']) {
    await page.goto(route)
    await page.waitForSelector('main.page')
    const hasOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth)
    expect(hasOverflow, `Overflow detected on ${route}`).toBe(false)
  }
})

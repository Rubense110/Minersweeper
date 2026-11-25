import { readFile } from 'node:fs/promises'
import { test, expect, installApi } from './fixtures.js'

async function fixture(page) {
  await installApi(page)
  await page.addInitScript(() => {
    const original = window.fetch
    const range = { id: 'activity_count', kind: 'range', min: 1, max: 2, title: '¿Cuántas actividades quieres que contenga el modelo?', help: 'Etiquetas visibles distintas.' }
    const repeat = { id: 'repeat_any', kind: 'boolean', title: '¿Tu proceso debe permitir repetir alguna actividad?', help: 'Ejecución completa.' }
    window.fetch = async (url, init = {}) => {
      if (!String(url).endsWith('/declarative-selection')) return original(url, init)
      const body = JSON.parse(init.body)
      window.__test.requests.push({ path: '/declarative-selection', body })
      if (window.__test.failSelection) return new Response(JSON.stringify({ message: 'Temporalmente no disponible' }), { status: 503 })
      const answers = body.answers || {}, skipped = body.skipped || []
      const suggestions = [1, 2].map(id => {
        const facts = { activity_count: id, labels: ['A'], repeat_any: id === 2, behavior_note: null }
        const checks = Object.entries(answers).map(([key, wanted]) => {
          const actual = facts[key], gap = key === 'activity_count' ? Math.max(wanted.min - actual, 0, actual - wanted.max) : Number(actual !== wanted)
          return { rule_id: key, title: key === 'activity_count' ? range.title : repeat.title, wanted, actual, status: gap ? 'conflict' : 'satisfied', distance: key === 'activity_count' ? gap / (gap + 1) : gap }
        })
        return { solution_id: id, digest: String(id).repeat(64), facts, checks, unverified: 0, exact: checks.every(c => c.status === 'satisfied'), distance: checks.reduce((s, c) => s + c.distance, 0) / Math.max(1, checks.length) }
      }).sort((a, b) => a.distance - b.distance || a.solution_id - b.solution_id)
      const exact = suggestions.filter(c => c.exact)
      const eligible = exact.length ? exact : suggestions.filter(c => c.distance === suggestions[0].distance)
      const question = eligible.length > 1 ? [range, repeat].find(q => !(q.id in answers) && !skipped.includes(q.id)) : null
      return new Response(JSON.stringify({ method: 'declarative-v1', front_version: 'fixture-v1', answers, skipped,
        answer_labels: Object.fromEntries(Object.keys(answers).map(key => [key, key === 'activity_count' ? range.title : repeat.title])),
        rules: [range, repeat], next_question: question, suggestions, candidate_count: 2, structure_count: 2,
        exact_count: exact.length, nearest_count: eligible.length, selected_solution_id: suggestions[0].solution_id, log_activity_count: null,
      }), { headers: { 'Content-Type': 'application/json' } })
    }
  })
  await page.goto('/results/fixture')
  await page.getByRole('button', { name: 'Empezar selección guiada' }).click()
  return page.getByRole('region', { name: 'Selección guiada por preferencias' })
}

test('dynamic interview, manual impossible preference, undo and explicit choice export', async ({ page }) => {
  const panel = await fixture(page)
  await expect(panel.getByRole('heading', { name: '2 modelos cumplen lo pedido' })).toBeVisible()
  await panel.getByLabel('Mínimo de actividades', { exact: true }).fill('2')
  await panel.getByRole('button', { name: 'Aplicar intervalo' }).click()
  await expect(panel.getByRole('heading', { name: '1 modelo cumple lo pedido' })).toBeVisible()
  await expect(panel.getByRole('heading', { name: 'Inspeccionar Solution #2' })).toBeVisible()
  await panel.screenshot({ path: test.info().outputPath('guided-selection.png') })
  await panel.getByLabel('Elegir otra preferencia').selectOption('activity_count')
  await panel.getByLabel('Mínimo de actividades', { exact: true }).fill('5')
  await panel.getByLabel('Máximo de actividades', { exact: true }).fill('5')
  await panel.getByRole('button', { name: 'Aplicar intervalo' }).click()
  await expect(panel.getByRole('heading', { name: 'No hay coincidencia completa' })).toBeVisible()
  await expect(panel.getByText('✕ No cumple', { exact: false })).toBeVisible()
  await panel.getByRole('button', { name: 'Elegir este modelo' }).click()
  await expect(panel.getByText('Modelo elegido: Solution #2')).toBeVisible()
  const downloaded = page.waitForEvent('download')
  await panel.getByRole('button', { name: 'Descargar decisión' }).click()
  const download = await downloaded
  const decision = JSON.parse(await readFile(await download.path(), 'utf8'))
  expect(decision.chosen_solution_id).toBe(2)
  expect(decision.answers.activity_count).toEqual({ min: 5, max: 5 })
  await panel.getByRole('button', { name: 'Atrás' }).click()
  await expect(panel.getByRole('heading', { name: '1 modelo cumple lo pedido' })).toBeVisible()
  await expect(panel.getByText('Modelo elegido: Solution #2')).toHaveCount(0)
  await panel.getByRole('button', { name: 'Reiniciar preferencias' }).click()
  await panel.getByRole('button', { name: 'Me da igual / omitir' }).click()
  await expect(panel.getByRole('heading', { name: '¿Tu proceso debe permitir repetir alguna actividad?' })).toBeVisible()
  await panel.getByRole('button', { name: 'No', exact: true }).click()
  await expect(panel.getByRole('heading', { name: 'Inspeccionar Solution #1' })).toBeVisible()
  await panel.getByLabel('Elegir otra preferencia').selectOption('repeat_any')
  await panel.getByRole('button', { name: 'Me da igual / omitir' }).click()
  await expect(panel.getByRole('heading', { name: '2 modelos cumplen lo pedido' })).toBeVisible()
})

test('a failed answer keeps current preferences and retry usable', async ({ page }) => {
  const panel = await fixture(page)
  await page.evaluate(() => { window.__test.failSelection = true })
  await panel.getByRole('button', { name: 'Aplicar intervalo' }).click()
  await expect(panel.getByRole('alert')).toHaveText('Temporalmente no disponible')
  await expect(panel.getByRole('heading', { name: '2 modelos cumplen lo pedido' })).toBeVisible()
  await page.evaluate(() => { window.__test.failSelection = false })
  await panel.getByLabel('Mínimo de actividades', { exact: true }).fill('2')
  await panel.getByRole('button', { name: 'Aplicar intervalo' }).click()
  await expect(panel.getByRole('heading', { name: '1 modelo cumple lo pedido' })).toBeVisible()
})

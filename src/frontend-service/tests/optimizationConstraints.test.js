import { test } from 'node:test'
import assert from 'node:assert/strict'
import { parseConstraints, formatConstraint } from '../src/optimizationConstraints.js'

test('constraint thresholds accept zero and preserve strict operators', () => {
  assert.deepEqual(parseConstraints([{ metric: 'fitness', operator: '>', value: '0' }]), [{ metric: 'fitness', operator: '>', value: 0 }])
  assert.deepEqual(parseConstraints([]), [])
})
test('empty, malformed and infinite thresholds are rejected before submission', () => {
  for (const value of ['', ' ', '1x', 'NaN', 'Infinity']) assert.throws(() => parseConstraints([{ metric: 'precision', operator: '>=', value }]))
  assert.throws(() => parseConstraints([{ metric: '', operator: '>=', value: '.8' }]))
})

test('nested OR and AND preserve alternatives and numeric leaf values', () => {
  const rows = [{ any: [{ metric: 'elc', operator: '<=', value: '137.5' }, { all: [
    { metric: 'cfc', operator: '>', value: '69' }, { metric: 'transitions', operator: '<=', value: '178' },
  ] }] }]
  const parsed = parseConstraints(rows)
  assert.equal(parsed[0].any[1].all[0].value, 69)
  assert.equal(rows[0].any[1].all[0].value, '69')
  assert.equal(formatConstraint(parsed[0]), '(elc <= 137.5 OR (cfc > 69 AND transitions <= 178))')
  assert.match(formatConstraint(parsed[0], { elc: 137.5 }), /actual: 137.5/)
})

test('groups reject empty, ambiguous, invalid and oversized trees', () => {
  for (const node of [{ any: [] }, { all: null }, { any: {}, all: [] }, { any: [], metric: 'elc' }, null]) {
    assert.throws(() => parseConstraints([node]))
  }
  let node = { metric: 'elc', operator: '<=', value: 137.5 }
  for (let i = 0; i < 9; i++) node = { all: [node] }
  assert.throws(() => parseConstraints([node]))
  assert.throws(() => parseConstraints(Array(257).fill({ metric: 'elc', operator: '<=', value: 137.5 })))
  assert.throws(() => parseConstraints([{ metric: 'elc', operator: '<=', value: true }]))
})

test('formatConstraint resolves explicit v2 bpmn_* metrics and legacy v1 familiarity fallback', () => {
  const v2Rule = {
    any: [
      { metric: 'bpmn_elc', operator: '<=', value: 137.5 },
      { all: [{ metric: 'bpmn_cfc_yinyang', operator: '>', value: 69 }, { metric: 'bpmn_flows', operator: '<=', value: 178 }] },
    ],
  }
  const formattedV2 = formatConstraint(v2Rule, { elc: 300, bpmn_elc: 42.5, bpmn_cfc_yinyang: 8, bpmn_flows: 20 })
  assert.match(formattedV2, /bpmn_elc <= 137\.5 \[actual: 42\.5\]/)
  assert.match(formattedV2, /bpmn_flows <= 178 \[actual: 20\]/)

  const legacyRule = {
    any: [
      { metric: 'elc', operator: '<=', value: 137.5 },
      { all: [{ metric: 'cfc', operator: '>', value: 69 }, { metric: 'transitions', operator: '<=', value: 178 }] },
    ],
  }
  const formattedLegacy = formatConstraint(
    legacyRule,
    { elc: 289.96, cfc: 20, transitions: 40 },
    { mode: 'yinyang_bpmn', status: 'computed', metrics: { elc: 43.06, cfc: 10, t: 25 } },
  )
  assert.match(formattedLegacy, /elc <= 137\.5 \[actual: 43\.06\]/)
  assert.match(formattedLegacy, /transitions <= 178 \[actual: 25\]/)
})

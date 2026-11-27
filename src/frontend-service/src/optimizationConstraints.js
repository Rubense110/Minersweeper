export const CONSTRAINT_OPERATORS = ['<=', '<', '>=', '>', '==']
export const MAX_CONSTRAINT_DEPTH = 8
export const MAX_CONSTRAINT_NODES = 256
export const newConstraint = () => ({ metric: 'fitness', operator: '>=', value: '' })

export function parseConstraints(rows) {
  let count = 0
  function parse(row, path, depth) {
    if (++count > MAX_CONSTRAINT_NODES || depth > MAX_CONSTRAINT_DEPTH) throw new Error('Too many constraints or nested groups.')
    if (!row || typeof row !== 'object' || Array.isArray(row)) throw new Error(`Constraint ${path}: invalid condition.`)
    const groups = ['all', 'any'].filter(key => key in row)
    if (groups.length) {
      if (groups.length !== 1 || Object.keys(row).length !== 1) throw new Error(`Constraint ${path}: ambiguous group.`)
      const key = groups[0]
      if (!Array.isArray(row[key]) || !row[key].length) throw new Error(`Constraint ${path}: add at least one condition to the group.`)
      return { [key]: row[key].map((child, i) => parse(child, `${path}.${i + 1}`, depth + 1)) }
    }
    const text = String(row.value ?? '').trim(), value = Number(text)
    if (!row.metric || !CONSTRAINT_OPERATORS.includes(row.operator) || typeof row.value === 'boolean' || !text || !Number.isFinite(value)) {
      throw new Error(`Constraint #${path}: select a metric, an operator and a finite threshold.`)
    }
    return { metric: row.metric, operator: row.operator, value }
  }
  if (!Array.isArray(rows)) throw new Error('Constraints must be a list.')
  return rows.map((row, index) => parse(row, `${index + 1}`, 1))
}

const LEGACY_YINYANG_MAP = { elc: 'bpmn_elc', cfc: 'bpmn_cfc_yinyang', transitions: 'bpmn_flows' }

function isLegacyYinYangRule(node) {
  if (!node || !Array.isArray(node.any) || node.any.length !== 2) return false
  const [first, second] = node.any
  return first?.metric === 'elc' && first?.operator === '<=' && Number(first?.value) === 137.5
    && Array.isArray(second?.all) && second.all.length === 2
    && second.all[0]?.metric === 'cfc' && second.all[1]?.metric === 'transitions'
}

export function formatConstraint(node, metrics, familiarity = null) {
  const effectiveMetrics = metrics && familiarity?.mode === 'yinyang_bpmn' && isLegacyYinYangRule(node)
    ? {
        ...metrics,
        elc: metrics.bpmn_elc ?? familiarity?.metrics?.elc ?? metrics.elc,
        cfc: metrics.bpmn_cfc_yinyang ?? metrics.bpmn_cfc ?? familiarity?.metrics?.cfc ?? metrics.cfc,
        transitions: metrics.bpmn_flows ?? metrics.bpmn_t ?? familiarity?.metrics?.t ?? metrics.transitions,
      }
    : metrics
  const resolveActual = (metric) => {
    if (!effectiveMetrics) return undefined
    if (effectiveMetrics[metric] !== undefined) return effectiveMetrics[metric]
    if (metric === 'bpmn_cfc_yinyang') return effectiveMetrics.bpmn_cfc ?? familiarity?.metrics?.cfc
    if (metric === 'bpmn_flows') return effectiveMetrics.bpmn_t ?? familiarity?.metrics?.t
    if (LEGACY_YINYANG_MAP[metric] && familiarity?.mode === 'yinyang_bpmn' && isLegacyYinYangRule(node)) {
      return effectiveMetrics[LEGACY_YINYANG_MAP[metric]]
    }
    return undefined
  }
  const render = (current) => {
    for (const [key, join] of [['all', ' AND '], ['any', ' OR ']]) {
      if (key in current) return `(${current[key].map(render).join(join)})`
    }
    const value = resolveActual(current.metric)
    const actual = effectiveMetrics ? ` [actual: ${value ?? 'not evaluated'}]` : ''
    return `${current.metric} ${current.operator} ${current.value}${actual}`
  }
  return render(node)
}

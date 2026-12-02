import { useMemo } from 'react'
import { objectiveMetricKeys, eligibleParetoSolutions } from '../paretoProfileData'

function asFiniteNumber(value) {
  if (typeof value !== 'number' || !Number.isFinite(value)) return null
  return value
}

function rangeFromValues(values) {
  if (!values.length) return { min: 0, max: 1 }
  let min = values[0]
  let max = values[0]
  for (const value of values) {
    if (value < min) min = value
    if (value > max) max = value
  }
  if (min === max) return { min: min - 1, max: max + 1 }
  return { min, max }
}

function normalize(value, range) {
  const size = range.max - range.min
  if (size === 0) return 0.5
  return (value - range.min) / size
}

export default function ParetoFrontScatter({ metricOrder = [], selectedSolutionIds = [], solutions = [] }) {
  const metricKeys = useMemo(() => objectiveMetricKeys(solutions, metricOrder), [solutions, metricOrder])
  const selectedIdsSet = useMemo(() => new Set(selectedSolutionIds), [selectedSolutionIds])

  const paretoSolutions = useMemo(() => {
    return eligibleParetoSolutions(solutions)
  }, [solutions])

  const series = useMemo(() => {
    if (metricKeys.length === 0) return []
    const all = paretoSolutions
      .map((solution) => {
        const values = metricKeys.map((metric) => asFiniteNumber(solution.metrics?.[metric]))
        if (values.some((value) => value === null)) return null
        return {
          id: solution.id,
          label: solution.label,
          values,
          highlighted: selectedIdsSet.has(solution.id),
        }
      })
      .filter(Boolean)
    // Paint highlighted group trajectories above background front lines.
    return [...all.filter((item) => !item.highlighted), ...all.filter((item) => item.highlighted)]
  }, [paretoSolutions, metricKeys, selectedIdsSet])

  const yValues = useMemo(() => series.flatMap((item) => item.values), [series])
  const yRange = useMemo(() => rangeFromValues(yValues), [yValues])
  const maxMetricLabelLength = useMemo(
    () => metricKeys.reduce((max, key) => Math.max(max, String(key).length), 0),
    [metricKeys]
  )

  const width = 680
  const xLabelAngle = -30
  const projectedLabelDepth = maxMetricLabelLength * 6.8 * Math.sin((Math.abs(xLabelAngle) * Math.PI) / 180)
  const bottomPadding = Math.max(78, Math.min(180, Math.ceil(projectedLabelDepth + 28)))
  const height = 270 + bottomPadding
  const margin = { top: 22, right: 28, bottom: bottomPadding, left: 64 }
  const plotWidth = width - margin.left - margin.right
  const plotHeight = height - margin.top - margin.bottom
  const xStep = metricKeys.length > 1 ? plotWidth / (metricKeys.length - 1) : 0
  const gridLines = 4
  const xAt = (index) => (metricKeys.length === 1 ? margin.left + plotWidth / 2 : margin.left + index * xStep)
  const yAt = (value) => margin.top + (1 - normalize(value, yRange)) * plotHeight
  const xLabelY = margin.top + plotHeight + 16
  const highlightedCount = series.filter((item) => item.highlighted).length

  return (
    <details className="pareto-front-panel" open>
      <summary>
        <span>Pareto Front (objective profile)</span>
      </summary>

      {metricKeys.length === 0 ? (
        <p className="small muted">Not enough metrics to draw the front.</p>
      ) : (
        <>
          <div className="pareto-front-legend small muted">
            <span className="legend-chip">
              <span className="legend-swatch legend-swatch-front" aria-hidden="true" />
              Pareto front: <strong>{series.length}</strong>
            </span>
            <span className="legend-chip">
              <span className="legend-swatch legend-swatch-active" aria-hidden="true" />
              Selected group: <strong>{highlightedCount}</strong>
            </span>
          </div>

          {series.length === 0 ? (
            <p className="small muted">
              {paretoSolutions.length === 0
                ? 'Empty Pareto front: no eligible non-dominated models.'
                : 'No Pareto solutions have all objective metrics.'}
            </p>
          ) : (
            <svg
              aria-label="Pareto front profile plot"
              className="pareto-front-svg"
              role="img"
              viewBox={`0 0 ${width} ${height}`}
            >
              <rect
                fill="#ffffff"
                height={plotHeight}
                rx="6"
                stroke="#e2e8f0"
                width={plotWidth}
                x={margin.left}
                y={margin.top}
              />

              {Array.from({ length: gridLines + 1 }).map((_, idx) => {
                const t = idx / gridLines
                const y = margin.top + t * plotHeight
                const value = yRange.max - t * (yRange.max - yRange.min)
                return (
                  <g key={`grid-${idx}`}>
                    <line
                      stroke="#eef2f6"
                      strokeDasharray={idx === gridLines ? undefined : '3 3'}
                      strokeWidth="1"
                      x1={margin.left}
                      x2={margin.left + plotWidth}
                      y1={y}
                      y2={y}
                    />
                    <text className="pareto-axis-value" textAnchor="end" x={margin.left - 8} y={y + 4}>
                      {value.toFixed(4)}
                    </text>
                  </g>
                )
              })}

              {metricKeys.map((metric, index) => {
                const x = xAt(index)
                return (
                  <g key={metric}>
                    <line
                      stroke="#f1f5f9"
                      strokeWidth="1"
                      x1={x}
                      x2={x}
                      y1={margin.top}
                      y2={margin.top + plotHeight}
                    />
                    <line
                      stroke="#94a3b8"
                      strokeWidth="1.2"
                      x1={x}
                      x2={x}
                      y1={margin.top + plotHeight}
                      y2={margin.top + plotHeight + 6}
                    />
                    <text
                      className="pareto-axis-label"
                      textAnchor="end"
                      transform={`translate(${x + 5} ${xLabelY}) rotate(${xLabelAngle})`}
                    >
                      {metric}
                    </text>
                  </g>
                )
              })}

              <line
                stroke="#94a3b8"
                strokeWidth="1.4"
                x1={margin.left}
                x2={margin.left + plotWidth}
                y1={margin.top + plotHeight}
                y2={margin.top + plotHeight}
              />
              <line
                stroke="#94a3b8"
                strokeWidth="1.4"
                x1={margin.left}
                x2={margin.left}
                y1={margin.top}
                y2={margin.top + plotHeight}
              />

              {series.map((solution) => {
                const polyline = solution.values.map((value, index) => `${xAt(index)},${yAt(value)}`).join(' ')
                return (
                  <g key={solution.id}>
                    {solution.values.length > 1 ? (
                      <polyline
                        fill="none"
                        opacity={solution.highlighted ? 0.95 : 0.28}
                        points={polyline}
                        stroke={solution.highlighted ? '#ea580c' : '#0d9488'}
                        strokeLinecap="round"
                        strokeLinejoin="round"
                        strokeWidth={solution.highlighted ? 2.5 : 1.25}
                      />
                    ) : null}
                    {solution.values.map((value, index) => (
                      <circle
                        cx={xAt(index)}
                        cy={yAt(value)}
                        fill={solution.highlighted ? '#ea580c' : '#0f766e'}
                        key={`${solution.id}-${metricKeys[index]}`}
                        opacity={solution.highlighted ? 1 : 0.55}
                        r={solution.highlighted ? 4.2 : 2.5}
                        stroke={solution.highlighted ? '#ffffff' : 'none'}
                        strokeWidth={solution.highlighted ? 1.5 : 0}
                      >
                        <title>{`${solution.label}: ${metricKeys[index]}=${value.toFixed(6)}`}</title>
                      </circle>
                    ))}
                  </g>
                )
              })}
            </svg>
          )}
        </>
      )}
    </details>
  )
}

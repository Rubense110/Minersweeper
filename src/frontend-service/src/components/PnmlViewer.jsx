import { useEffect, useMemo, useRef } from 'react'
import cytoscape from 'cytoscape'
import { markingTokenMap, selectedFinalMarking } from '../petriMarkings'

const NO_HIGHLIGHTS = []
const NO_LABELS = {}

function toArray(value) {
  if (!value) return []
  return Array.isArray(value) ? value : [value]
}

function parseStoredPetri(petri, finalIndex, compactPlaces, nodeLabels) {
  if (!petri || typeof petri !== 'object') return { nodes: [], edges: [] }

  const initialTokens = markingTokenMap(petri.initial_marking)
  const finalTokens = markingTokenMap(selectedFinalMarking(petri, finalIndex))

  const placeNodes = Array.isArray(petri.places)
    ? petri.places.map((item, index) => {
        const id = item?.id || `place-${index + 1}`
        const label = nodeLabels[id] || (compactPlaces ? '' : item?.label || id)
        const tokenCount = initialTokens.get(id) || 0
        return {
          data: {
            id,
            label: tokenCount ? `${label}\n${tokenCount === 1 ? '●' : tokenCount}` : label,
            kind: 'place',
            hasInitialTokens: tokenCount > 0,
            hasFinalTokens: (finalTokens.get(id) || 0) > 0,
          },
        }
      })
    : []

  const transitionNodes = Array.isArray(petri.transitions)
    ? petri.transitions.map((item, index) => {
        const id = item?.id || `transition-${index + 1}`
        const isInvisible = item?.invisible === true || item?.is_invisible === true
        const label = nodeLabels[id] || (isInvisible ? '' : item?.label || id)
        const data = { id, label, kind: 'transition' }
        if (isInvisible) data.isInvisible = true
        return { data }
      })
    : []

  const nodeIds = new Set([...placeNodes, ...transitionNodes].map((node) => node.data.id))

  const edges = Array.isArray(petri.arcs)
    ? petri.arcs
        .map((item, index) => {
          const source = item?.source
          const target = item?.target
          if (!source || !target || !nodeIds.has(source) || !nodeIds.has(target)) return null
          return {
            data: {
              id: item?.id || `arc-${index + 1}-${source}-${target}`,
              source,
              target,
              weightLabel: item.weight > 1 ? `×${item.weight}` : '',
            },
          }
        })
        .filter(Boolean)
    : []

  return { nodes: [...placeNodes, ...transitionNodes], edges }
}

export default function PnmlViewer({
  petri = null,
  selectedFinalIndex = 0,
  highlightedIds = NO_HIGHLIGHTS,
  boundaryIds = NO_HIGHLIGHTS,
  controls = false,
  compactPlaces = false,
  nodeLabels = NO_LABELS,
}) {
  const containerRef = useRef(null)
  const cyRef = useRef(null)

  const elements = useMemo(
    () => parseStoredPetri(petri, selectedFinalIndex, compactPlaces, nodeLabels),
    [petri, selectedFinalIndex, compactPlaces, nodeLabels]
  )

  useEffect(() => {
    if (!containerRef.current) return undefined

    if (cyRef.current) {
      cyRef.current.destroy()
      cyRef.current = null
    }

    cyRef.current = cytoscape({
      container: containerRef.current,
      elements: [...toArray(elements.nodes), ...toArray(elements.edges)],
      style: [
        {
          selector: 'node',
          style: {
            label: 'data(label)',
            'font-size': 10.5,
            'font-family': 'IBM Plex Sans, Inter, system-ui, sans-serif',
            'font-weight': 500,
            color: '#0f172a',
            'text-wrap': 'wrap',
            'text-max-width': 96,
          },
        },
        {
          selector: 'node[kind = "place"]',
          style: {
            shape: 'ellipse',
            width: 30,
            height: 30,
            'background-color': '#ffffff',
            'border-width': 2,
            'border-color': '#334155',
            'text-valign': compactPlaces ? 'center' : 'bottom',
            'text-halign': 'center',
            'text-margin-y': compactPlaces ? 0 : 6,
            ...(compactPlaces
              ? {}
              : {
                  'text-background-color': '#ffffff',
                  'text-background-opacity': 0.88,
                  'text-background-padding': 2,
                }),
          },
        },
        {
          selector: 'node[kind = "transition"]',
          style: {
            shape: 'round-rectangle',
            width: 22,
            height: 48,
            'background-color': '#0f172a',
            color: '#0f172a',
            'text-valign': 'bottom',
            'text-margin-y': 8,
            'text-background-color': '#ffffff',
            'text-background-opacity': 0.85,
            'text-background-padding': 2,
          },
        },
        {
          selector: 'node[?hasInitialTokens]',
          style: {
            'background-color': '#e0f2fe',
            'border-color': '#0284c7',
          },
        },
        {
          selector: 'node[?hasFinalTokens]',
          style: {
            'border-color': '#059669',
            'border-width': 4,
          },
        },
        {
          selector: 'node[isInvisible]',
          style: {
            'background-color': '#94a3b8',
            'border-width': 1,
            'border-color': '#475569',
          },
        },
        {
          selector: 'edge',
          style: {
            label: 'data(weightLabel)',
            'font-size': 11,
            'font-weight': 600,
            color: '#334155',
            width: 1.75,
            'line-color': '#64748b',
            'target-arrow-color': '#64748b',
            'target-arrow-shape': 'triangle',
            'curve-style': 'bezier',
            'text-background-color': '#ffffff',
            'text-background-opacity': 0.9,
            'text-background-padding': 2,
          },
        },
        {
          selector: '.fragment-boundary',
          style: { 'border-style': 'dashed', 'border-color': '#0f766e', 'border-width': 3 },
        },
        {
          selector: '.source-highlight',
          style: {
            'border-color': '#d97706',
            'border-width': 4,
            'line-color': '#d97706',
            'target-arrow-color': '#d97706',
          },
        },
      ],
      layout: {
        name: 'breadthfirst',
        directed: true,
        padding: 20,
        spacingFactor: 1.22,
        // Rotate the top-to-bottom breadthfirst result into left-to-right.
        transform(_node, position) {
          return { x: position.y, y: position.x }
        },
      },
    })

    const observer = new ResizeObserver(() => cyRef.current?.resize())
    observer.observe(containerRef.current)

    return () => {
      observer.disconnect()
      if (cyRef.current) {
        cyRef.current.destroy()
        cyRef.current = null
      }
    }
  }, [elements, compactPlaces])

  useEffect(() => {
    const cy = cyRef.current
    if (!cy) return
    cy.elements().removeClass('source-highlight')
    highlightedIds.forEach((id) => cy.getElementById(id).addClass('source-highlight'))
  }, [elements, highlightedIds])

  useEffect(() => {
    const cy = cyRef.current
    if (!cy) return
    cy.elements().removeClass('fragment-boundary')
    boundaryIds.forEach((id) => cy.getElementById(id).addClass('fragment-boundary'))
  }, [elements, boundaryIds])

  if (!petri) {
    return <div className="pnml-empty">No Petri model is available for this solution.</div>
  }

  if (!elements.nodes.length) {
    return <div className="pnml-empty">Petri model is empty or not compatible.</div>
  }

  function zoom(factor) {
    const cy = cyRef.current
    if (cy) {
      cy.zoom({
        level: cy.zoom() * factor,
        renderedPosition: { x: cy.width() / 2, y: cy.height() / 2 },
      })
    }
  }

  return (
    <div className="pnml-shell">
      {controls && (
        <div className="graph-toolbar">
          <span className="graph-toolbar-legend">
            ● Initial marking · Green border: final marking · Gray bar: τ
          </span>
          <div className="graph-toolbar-controls">
            <button type="button" aria-label="Zoom in Petri net" onClick={() => zoom(1.4)}>
              +
            </button>
            <button type="button" aria-label="Zoom out Petri net" onClick={() => zoom(1 / 1.4)}>
              −
            </button>
            <button type="button" onClick={() => cyRef.current?.fit(undefined, 20)}>
              Fit net
            </button>
          </div>
        </div>
      )}
      <div className="pnml-canvas" ref={containerRef} />
    </div>
  )
}

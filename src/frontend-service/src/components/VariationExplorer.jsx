import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { getExplorationModel } from '../api'
import PnmlViewer from './PnmlViewer'
import BpmnViewer from './BpmnViewer'

const isVariation = (region) =>
  region.is_variation_point === true &&
  region.scope === 'local' &&
  region.interface_status === 'validated_shared_entry_exit'

const metrics = (m) =>
  `F ${m?.fitness?.toFixed(3) ?? '—'} · P ${m?.precision?.toFixed(3) ?? '—'} · G ${(m?.generalisation ?? m?.generalization)?.toFixed(3) ?? '—'} · S ${m?.simplicity?.toFixed(3) ?? '—'}`

function FragmentPreview({
  alternative,
  explorationId,
  models,
  total,
  onSelect,
  boundaryDetails,
  wholeModel,
  representation,
}) {
  const [modelId, setModelId] = useState(alternative.model_ids[0])
  const [source, setSource] = useState(null)
  const [error, setError] = useState('')
  const [expanded, setExpanded] = useState(false)
  const [finalIndex, setFinalIndex] = useState(0)
  const dialogRef = useRef(null)

  // Open before the child graph measures its container for layout.
  useLayoutEffect(() => {
    if (expanded) dialogRef.current?.showModal()
  }, [expanded])

  useEffect(() => {
    let active = true
    setSource(null)
    setError('')
    setFinalIndex(0)
    getExplorationModel(explorationId, modelId)
      .then((r) => {
        if (active) setSource(r)
      })
      .catch((e) => {
        if (active) setError(e.message)
      })
    return () => {
      active = false
    }
  }, [explorationId, modelId])

  const fragment = alternative.sources.find((f) => f.model_id === modelId)
  const boundaryIds = useMemo(
    () => [...new Set([...(fragment?.entry_ids || []), ...(fragment?.exit_ids || [])])],
    [fragment]
  )
  const nodeLabels = useMemo(
    () =>
      Object.fromEntries(
        Object.entries(fragment?.boundary_mapping || {}).map(([nid, key]) => [nid, boundaryDetails[key]?.label || key])
      ),
    [fragment, boundaryDetails]
  )
  const petri = useMemo(() => {
    if (!source || !fragment) return null
    const ids = new Set([...fragment.node_ids, ...boundaryIds])
    const arcs = new Set(fragment.arc_ids)
    const project = (marking) => marking.filter((e) => ids.has(e.place_id))
    return {
      ...source,
      places: source.places.filter((n) => ids.has(n.id)),
      transitions: source.transitions.filter((n) => ids.has(n.id)),
      arcs: source.arcs.filter((a) => arcs.has(a.id)),
      initial_marking: project(source.initial_marking),
      final_markings: source.final_markings.map(project),
    }
  }, [source, fragment, boundaryIds])

  const bpmn = useMemo(() => {
    if (!source?.bpmn || !fragment) return null
    const ids = new Set([...fragment.node_ids, ...boundaryIds])
    const arcs = new Set(fragment.arc_ids)
    return {
      nodes: source.bpmn.nodes.filter((n) => ids.has(n.id)),
      edges: source.bpmn.edges.filter((a) => arcs.has(a.id)),
    }
  }, [source, fragment, boundaryIds])

  const loaded = representation === 'bpmn' ? bpmn : petri
  const preview = () =>
    representation === 'bpmn' ? (
      <BpmnViewer graph={bpmn} modelId={modelId} boundaryIds={boundaryIds} nodeLabels={nodeLabels} />
    ) : (
      <PnmlViewer
        petri={petri}
        selectedFinalIndex={finalIndex}
        boundaryIds={boundaryIds}
        nodeLabels={nodeLabels}
        controls
        compactPlaces
      />
    )

  return (
    <article className="fragment-preview">
      <div className="header-row">
        <strong className="tabular-nums">
          {alternative.support}/{total} individuals
        </strong>
        <button className="btn-secondary btn-sm" type="button" onClick={() => onSelect(alternative)}>
          View provenance
        </button>
      </div>
      <p className="small muted tabular-nums">
        {alternative.node_count} {wholeModel ? '' : 'interior '}nodes
        {representation !== 'bpmn' ? ` · ${alternative.invisible_transitions} τ` : ' (BPMN)'} ·{' '}
        {alternative.arc_count} included connections
      </p>
      <label>
        Displayed original
        <select value={modelId} onChange={(e) => setModelId(e.target.value)}>
          {alternative.model_ids.map((mid) => (
            <option key={mid} value={mid}>
              {models.find((m) => m.model_id === mid)?.display_name || mid}
            </option>
          ))}
        </select>
      </label>
      <p className="small mono">{metrics(source?.metrics)} (full model metrics)</p>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {!loaded && !error && <p className="small muted">Loading fragment…</p>}
      {loaded && (
        <>
          <div className="inline-actions">
            <button className="btn-secondary btn-sm" type="button" onClick={() => setExpanded(true)}>
              Expand fragment
            </button>
            {representation !== 'bpmn' && (
              <label>
                Displayed final marking
                <select value={finalIndex} onChange={(e) => setFinalIndex(Number(e.target.value))}>
                  {source.final_markings.map((_, i) => (
                    <option key={i} value={i}>
                      #{i + 1}
                    </option>
                  ))}
                </select>
              </label>
            )}
          </div>
          {preview()}
        </>
      )}
      {expanded && loaded && (
        <dialog
          className="fragment-dialog"
          ref={dialogRef}
          onCancel={() => setExpanded(false)}
          onClick={(e) => {
            if (e.target === dialogRef.current) setExpanded(false)
          }}
        >
          <div className="header-row" style={{ marginBottom: 8 }}>
            <h3 style={{ margin: 0 }}>
              Fragment of {source.display_name} · <span className="mono">{metrics(source.metrics)}</span>
            </h3>
            <button className="btn-secondary btn-sm" type="button" onClick={() => setExpanded(false)}>
              Close fragment
            </button>
          </div>
          <p className="small muted" style={{ marginTop: 0 }}>
            {alternative.node_count} {wholeModel ? '' : 'interior '}nodes. Use zoom controls to inspect the structure.
          </p>
          {preview()}
        </dialog>
      )}
      <p className="small muted">
        {representation === 'bpmn'
          ? 'BPMN derived from the original model. Dashed border: region entry/exit. You can inspect the Petri net and its markings below.'
          : wholeModel
            ? 'Complete original model, with its markings and invisible transitions.'
            : 'Boundary-validated slice of original arcs. Dashed border: entry/exit; P and τ identify its ports. This fragment is not an independent executable net.'}
      </p>
      <button
        className="btn-primary btn-sm"
        type="button"
        onClick={() =>
          onSelect(
            { ...alternative, model_ids: [modelId, ...alternative.model_ids.filter((mid) => mid !== modelId)] },
            modelId
          )
        }
      >
        Inspect full original model &amp; markings
      </button>
    </article>
  )
}

function RegionComparison({ region, explorationId, models, total, onSelect, boundaryDetails, representation }) {
  const alternatives = region.alternatives
  const [left, setLeft] = useState(alternatives[0]?.id)
  const [right, setRight] = useState(alternatives[1]?.id || '')
  const choice = (value, change, title) => (
    <label>
      {title}
      <select value={value} onChange={(e) => change(e.target.value)}>
        {alternatives.map((alt, i) => (
          <option key={alt.id} value={alt.id}>
            A{i + 1} · {alt.support}/{total} · {alt.node_count} nodes
            {representation !== 'bpmn' ? ` · ${alt.invisible_transitions} τ` : ' BPMN'} ·{' '}
            {alt.visible_activities.join(', ') || 'routing'}
          </option>
        ))}
      </select>
    </label>
  )
  return (
    <>
      <h4>
        {region.scope === 'global'
          ? 'Compare global variation: full models'
          : region.comparison?.status === 'unresolved'
            ? 'Unresolved structural comparison'
            : isVariation(region)
              ? 'Compare variation point alternatives'
              : 'Fragment with no distinct alternatives in this region'}
      </h4>
      {region.comparison?.status === 'unresolved' && (
        <p className="exploration-notice">
          A comparison limit was reached. Groups are provisional and do not prove structural differences. All original models are preserved for inspection.
        </p>
      )}
      <div className="fragment-comparison">
        <div>
          {choice(left, setLeft, 'Alternative A')}
          <FragmentPreview
            key={left}
            alternative={alternatives.find((a) => a.id === left)}
            explorationId={explorationId}
            models={models}
            total={total}
            onSelect={onSelect}
            boundaryDetails={boundaryDetails}
            wholeModel={region.scope === 'global'}
            representation={representation}
          />
        </div>
        {right && (
          <div>
            {choice(right, setRight, 'Alternative B')}
            <FragmentPreview
              key={right}
              alternative={alternatives.find((a) => a.id === right)}
              explorationId={explorationId}
              models={models}
              total={total}
              onSelect={onSelect}
              boundaryDetails={boundaryDetails}
              wholeModel={region.scope === 'global'}
              representation={representation}
            />
          </div>
        )}
      </div>
      {left === right && (
        <p className="exploration-notice">You are viewing the same alternative in both panels.</p>
      )}
    </>
  )
}

export default function VariationExplorer({
  variation,
  overlay,
  regionId,
  onRegion,
  explorationId,
  models,
  total,
  onSelect,
  representation = 'petri',
}) {
  const [showStable, setShowStable] = useState(false)
  const treeRef = useRef(null)

  useEffect(() => {
    const container = treeRef.current
    const selected = container?.querySelector('.active')
    if (!selected) return
    const box = container.getBoundingClientRect()
    const node = selected.getBoundingClientRect()
    if (node.bottom > box.bottom) container.scrollTop += node.bottom - box.bottom + 8
    else if (node.top < box.top) container.scrollTop -= box.top - node.top + 8
  }, [regionId, showStable])

  const treeRegions = variation?.regions || []
  const extra = variation?.additional_regions || []
  const regions = [...treeRegions, ...extra]
  const current = regions.find((r) => r.id === regionId)
  const boundaryDetails = variation?.boundary_details || {}
  const lookup = new Map((overlay?.nodes || []).map((n) => [n.id, n]))
  const points = regions.filter(isVariation)
  const numbers = new Map(points.map((r, i) => [r.id, i + 1]))
  const byId = new Map(regions.map((r) => [r.id, r]))
  const relevant = new Set(points.map((r) => r.id))
  for (const point of points) {
    let r = point
    while (r?.parent_id) {
      relevant.add(r.parent_id)
      r = byId.get(r.parent_id)
    }
  }
  const names = (ids) => ids.map((id) => boundaryDetails[id]?.description || lookup.get(id)?.label || id).join(' + ')
  const title = (r) =>
    !r.parent_id
      ? 'Full population'
      : `${names(r.entries) || 'Boundary without entries'} → ${names(r.exits) || 'Boundary without exits'}`

  function tree(id) {
    const r = byId.get(id)
    if (!r || (!showStable && r.parent_id && !relevant.has(id))) return null
    return (
      <li key={r.id}>
        <button
          type="button"
          className={`hierarchy-node ${r.id === regionId ? 'active' : ''}`}
          onClick={() => onRegion(r.id)}
        >
          <span className="region-badge">
            {isVariation(r) ? `VP${numbers.get(r.id)}` : r.parent_id ? 'Fragment' : 'Root'}
          </span>
          <strong>{title(r)}</strong>
          <small className="tabular-nums">
            {r.support}/{total} individuals
            {r.parent_id ? ` · ${r.alternatives.length} alternative${r.alternatives.length === 1 ? '' : 's'}` : ''}
          </small>
        </button>
        {r.children.length > 0 && <ul>{r.children.map(tree)}</ul>}
      </li>
    )
  }

  const ancestors = []
  let parent = current
  while (parent) {
    ancestors.unshift(parent)
    parent = byId.get(parent.parent_id)
  }
  const visibleChildren = (current?.children || []).filter((id) => showStable || relevant.has(id))

  return (
    <div className="variation-workspace">
      <aside className="variation-hierarchy">
        <h4>Region Tree</h4>
        <p className="muted tabular-nums">
          {points.length} variation points · {Math.max(0, regions.length - points.length - 1)} other regions
        </p>
        <label className="checkbox-inline">
          <input type="checkbox" checked={showStable} onChange={(e) => setShowStable(e.target.checked)} />
          Also show regions without verified VP
        </label>
        <p className="small muted">Tree lines indicate fragment containment, not execution flow.</p>
        <div className="hierarchy-scroll" ref={treeRef}>
          <ul className="hierarchy-tree">{regions[0] && tree(regions[0].id)}</ul>
          {extra.length > 0 && (
            <div style={{ marginTop: 14 }}>
              <h4>Validated regions outside tree</h4>
              <p className="small muted">These overlap with other regions; no containment relation is forced.</p>
              {extra
                .filter((r) => showStable || isVariation(r))
                .map((r) => (
                  <button
                    type="button"
                    key={r.id}
                    className={`hierarchy-node${r.id === regionId ? ' active' : ''}`}
                    style={{ marginTop: 8 }}
                    onClick={() => onRegion(r.id)}
                  >
                    {numbers.has(r.id) ? `VP${numbers.get(r.id)}` : 'Fragment'} · {title(r)}
                  </button>
                ))}
            </div>
          )}
        </div>
      </aside>

      <section className="variation-region">
        <nav className="region-breadcrumb" aria-label="Region path">
          {ancestors.map((r) => (
            <button type="button" key={r.id} onClick={() => onRegion(r.id)}>
              {r.parent_id ? (numbers.has(r.id) ? `VP${numbers.get(r.id)}` : r.label) : 'Population'}
            </button>
          ))}
        </nav>

        {current && (
          <>
            {!current.parent_id ? (
              <>
                <h3>Global Population Variation</h3>
                {points.length === 0 && (
                  <p className="exploration-notice">
                    No validated local variation points were found with the current correspondences and candidates. This does not imply the models are equivalent.
                  </p>
                )}
                <p className="small muted">
                  The population has {current.alternatives.length} complete structures. You can compare them here. Local tree regions verify membership and directions of all boundaries, plus directed reachability in each original.
                </p>
                <RegionComparison
                  key={current.id}
                  region={current}
                  explorationId={explorationId}
                  models={models}
                  total={total}
                  onSelect={onSelect}
                  boundaryDetails={boundaryDetails}
                  representation={representation}
                />
              </>
            ) : (
              <>
                <div className="variation-interface">
                  <div>
                    <small>Shared entries</small>
                    <strong>{names(current.entries) || 'No incoming external arcs'}</strong>
                  </div>
                  <div className="variation-point">
                    <strong>
                      {isVariation(current)
                        ? `VP${numbers.get(current.id)}`
                        : current.comparison?.status === 'unresolved'
                          ? 'Unresolved comparison'
                          : 'Stable fragment in this region'}
                    </strong>
                    <span className="tabular-nums">
                      {current.alternatives.length} alternatives · {current.support}/{total} individuals
                    </span>
                  </div>
                  <div>
                    <small>Shared exits</small>
                    <strong>{names(current.exits) || 'No outgoing external arcs'}</strong>
                  </div>
                </div>
                <p className="small muted">
                  Common interface for this group of {current.support} individuals. The schematic shows boundary placement; it does not impose ordering or independence between VPs.
                </p>
                <button className="btn-secondary btn-sm" type="button" onClick={() => onSelect(current)}>
                  Locate region in a full model
                </button>
                <RegionComparison
                  key={current.id}
                  region={current}
                  explorationId={explorationId}
                  models={models}
                  total={total}
                  onSelect={onSelect}
                  boundaryDetails={boundaryDetails}
                  representation={representation}
                />
              </>
            )}

            {visibleChildren.length > 0 && (
              <div className="region-children">
                <h4>Nested Subregions</h4>
                {visibleChildren.map((id) => {
                  const r = byId.get(id)
                  return (
                    <button type="button" key={id} onClick={() => onRegion(id)}>
                      {numbers.has(id) ? `VP${numbers.get(id)}` : 'Fragment'} · {title(r)} · {r.alternatives.length}{' '}
                      alternatives
                    </button>
                  )
                })}
              </div>
            )}

            <p className="small muted" style={{ marginTop: 16 }}>
              Hierarchy by original arc containment · depth {variation.max_depth}. Candidate search is conservative; it does not prove behavioral equivalence or enumerate all maximal SESE/SHESHE regions.
            </p>
          </>
        )}
      </section>
    </div>
  )
}

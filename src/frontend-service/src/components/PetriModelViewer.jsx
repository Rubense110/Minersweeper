import PetriMarkings from './PetriMarkings'
import PnmlViewer from './PnmlViewer'

const VIEW_MODES = [
  ['interactive', 'Interactive'],
  ['image', 'PM4Py image'],
  ['bpmn', 'PM4Py BPMN'],
]

export default function PetriModelViewer({
  petri,
  viewMode,
  onViewModeChange,
  selectedFinalIndex,
  onSelectFinal,
  image,
  modeLabel,
  imageAlt,
}) {
  return (
    <div className="petri-model-viewer">
      <div className="petri-view-toggle" role="group" aria-label={modeLabel}>
        {VIEW_MODES.map(([mode, label]) => (
          <button
            aria-pressed={viewMode === mode}
            className={viewMode === mode ? 'petri-view-button active' : 'petri-view-button'}
            key={mode}
            onClick={() => onViewModeChange(mode)}
            type="button"
          >
            {label}
          </button>
        ))}
      </div>

      <PetriMarkings petri={petri} selectedFinalIndex={selectedFinalIndex} onSelectFinal={onSelectFinal} />

      {viewMode === 'interactive' ? (
        <PnmlViewer petri={petri} selectedFinalIndex={selectedFinalIndex} controls />
      ) : (
        <div className="petri-image-panel">
          {image.loading ? (
            <div className="petri-image-loading">
              <span className="spinner" aria-hidden="true" />
              <span className="small muted">Generating model image...</span>
            </div>
          ) : null}
          {image.error ? <p className="error">{image.error}</p> : null}
          {!image.loading && !image.error && image.url ? (
            <img alt={imageAlt} className="petri-image" src={image.url} />
          ) : null}
        </div>
      )}
    </div>
  )
}

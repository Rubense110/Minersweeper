import { useEffect, useRef, useState } from 'react'
import { renderPetriImage } from '../api'
import { selectedFinalMarking } from '../petriMarkings'

function hasRenderablePetri(petri) {
  if (!petri || typeof petri !== 'object') return false
  const places = Array.isArray(petri.places) ? petri.places : []
  const transitions = Array.isArray(petri.transitions) ? petri.transitions : []
  return places.length > 0 || transitions.length > 0
}

export default function usePetriImage(solution, viewMode, selectedFinalIndex, emptyMessage) {
  const [url, setUrl] = useState('')
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const urlRef = useRef('')

  function replaceUrl(nextUrl) {
    if (urlRef.current) URL.revokeObjectURL(urlRef.current)
    urlRef.current = nextUrl
    setUrl(nextUrl)
  }

  function clear() {
    replaceUrl('')
    setError('')
    setLoading(false)
  }

  useEffect(() => {
    return () => {
      if (urlRef.current) {
        URL.revokeObjectURL(urlRef.current)
        urlRef.current = ''
      }
    }
  }, [])

  useEffect(() => {
    let cancelled = false

    async function loadImage() {
      if (!['image', 'bpmn'].includes(viewMode)) {
        setLoading(false)
        setError('')
        return
      }
      if (!solution || !hasRenderablePetri(solution.petri)) {
        replaceUrl('')
        setLoading(false)
        setError(emptyMessage)
        return
      }

      setLoading(true)
      setError('')
      replaceUrl('')
      try {
        const blob = await renderPetriImage(
          {
            places: solution.petri.places || [],
            transitions: solution.petri.transitions || [],
            arcs: solution.petri.arcs || [],
            initial_marking: solution.petri.initial_marking || [],
            final_marking: selectedFinalMarking(solution.petri, selectedFinalIndex),
            final_markings: solution.petri.final_markings || [],
          },
          'svg',
          viewMode === 'bpmn' ? 'bpmn' : 'petri'
        )
        // A superseded request must not publish an image or create a new URL.
        if (cancelled) return
        replaceUrl(URL.createObjectURL(blob))
      } catch (loadError) {
        if (cancelled) return
        replaceUrl('')
        setError(loadError.message || 'Could not generate PM4Py image.')
      } finally {
        if (!cancelled) setLoading(false)
      }
    }

    loadImage()
    return () => {
      cancelled = true
    }
  }, [viewMode, solution, selectedFinalIndex, emptyMessage])

  return { url, loading, error, clear }
}

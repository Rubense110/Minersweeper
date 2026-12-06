import { useEffect, useMemo, useRef, useState } from 'react'

export default function FancySelect({
  ariaLabel,
  disabled = false,
  onChange,
  options = [],
  placeholder = 'Select...',
  value,
}) {
  const rootRef = useRef(null)
  const [open, setOpen] = useState(false)

  const selected = useMemo(() => options.find((item) => item.value === value) || null, [options, value])

  useEffect(() => {
    function handlePointerDown(event) {
      if (!rootRef.current) return
      if (rootRef.current.contains(event.target)) return
      setOpen(false)
    }

    function handleKeyDown(event) {
      if (event.key === 'Escape') setOpen(false)
    }

    document.addEventListener('mousedown', handlePointerDown)
    document.addEventListener('touchstart', handlePointerDown)
    document.addEventListener('keydown', handleKeyDown)
    return () => {
      document.removeEventListener('mousedown', handlePointerDown)
      document.removeEventListener('touchstart', handlePointerDown)
      document.removeEventListener('keydown', handleKeyDown)
    }
  }, [])

  function selectValue(nextValue) {
    onChange(nextValue)
    setOpen(false)
  }

  function handleTriggerKeyDown(event) {
    if (disabled) return

    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      const currentIndex = options.findIndex((item) => item.value === value)
      const fromIndex = currentIndex >= 0 ? currentIndex : 0
      const delta = event.key === 'ArrowDown' ? 1 : -1
      const nextIndex = Math.max(0, Math.min(options.length - 1, fromIndex + delta))
      if (options[nextIndex]) {
        selectValue(options[nextIndex].value)
      }
      return
    }

    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      setOpen((previous) => !previous)
      return
    }

    if (event.key === 'Escape') {
      setOpen(false)
    }
  }

  return (
    <div className={`fancy-select${disabled ? ' is-disabled' : ''}${open ? ' is-open' : ''}`} ref={rootRef}>
      <button
        aria-expanded={open}
        aria-haspopup="listbox"
        aria-label={ariaLabel}
        className="fancy-select-trigger"
        disabled={disabled}
        onClick={() => setOpen((previous) => !previous)}
        onKeyDown={handleTriggerKeyDown}
        type="button"
      >
        <span className={selected ? 'fancy-select-value' : 'fancy-select-placeholder'} title={selected ? selected.label : placeholder}>
          {selected ? selected.label : placeholder}
        </span>
        <svg
          aria-hidden="true"
          className={open ? 'fancy-select-chevron is-open' : 'fancy-select-chevron'}
          viewBox="0 0 16 16"
          fill="none"
        >
          <path d="M4.25 6.25L8 10l3.75-3.75" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" />
        </svg>
      </button>

      {open && !disabled ? (
        <div className="fancy-select-menu" role="listbox">
          {options.map((item) => {
            const isActive = item.value === value
            return (
              <button
                aria-selected={isActive}
                className={isActive ? 'fancy-select-option is-active' : 'fancy-select-option'}
                key={item.value}
                onClick={() => selectValue(item.value)}
                role="option"
                type="button"
              >
                <span className="fancy-select-option-label">{item.label}</span>
                {isActive ? (
                  <svg className="fancy-select-check" viewBox="0 0 16 16" fill="none" aria-hidden="true">
                    <path d="M3.5 8.5L6.5 11.5L12.5 4.5" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
                  </svg>
                ) : null}
              </button>
            )
          })}
        </div>
      ) : null}
    </div>
  )
}

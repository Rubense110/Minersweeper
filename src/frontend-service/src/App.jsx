import { Link, NavLink, Navigate, Route, Routes } from 'react-router-dom'
import RunPage from './pages/RunPage'
import ResultsPage from './pages/ResultsPage'
import HistoryPage from './pages/HistoryPage'
import ExplorationPage from './pages/ExplorationPage'

function BrandMark() {
  return (
    <svg className="brand-mark" viewBox="0 0 32 32" aria-hidden="true">
      <rect width="32" height="32" rx="9" fill="currentColor" />
      <circle cx="9.5" cy="16" r="3.4" fill="none" stroke="#ffffff" strokeWidth="2.1" />
      <rect x="17" y="11" width="5.2" height="10" rx="1.6" fill="#ffffff" />
      <path d="M13 16h4M22.2 16h3.8" stroke="#99f6e4" strokeWidth="2" strokeLinecap="round" />
    </svg>
  )
}

function PlusIcon() {
  return (
    <svg className="nav-icon" viewBox="0 0 16 16" fill="none" aria-hidden="true">
      <path d="M8 3.25v9.5M3.25 8h9.5" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
    </svg>
  )
}

function HistoryIcon() {
  return (
    <svg className="nav-icon" viewBox="0 0 16 16" fill="none" aria-hidden="true">
      <path d="M3 8a5 5 0 1 0 1.46-3.54L3 6" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" />
      <path d="M3 3.25V6h2.75M8 5.25V8l2 1.25" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  )
}

function ExploreIcon() {
  return (
    <svg className="nav-icon" viewBox="0 0 16 16" fill="none" aria-hidden="true">
      <circle cx="4" cy="8" r="2" stroke="currentColor" strokeWidth="1.5" />
      <circle cx="12" cy="4.25" r="2" stroke="currentColor" strokeWidth="1.5" />
      <circle cx="12" cy="11.75" r="2" stroke="currentColor" strokeWidth="1.5" />
      <path d="M5.8 7.1l4.4-2.1M5.8 8.9l4.4 2.1" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
    </svg>
  )
}

export default function App() {
  return (
    <div className="app-shell">
      <header className="topbar">
        <div className="topbar-inner">
          <Link className="brand-block" to="/run">
            <BrandMark />
            <div className="brand-copy">
              <h1>MinerSweeper</h1>
              <span className="brand-subtitle">Process Mining Optimizer</span>
            </div>
          </Link>
          <nav className="topnav" aria-label="Main navigation">
            <NavLink className={({ isActive }) => (isActive ? 'nav-link active' : 'nav-link')} to="/run">
              <PlusIcon />
              <span>New Experiment</span>
            </NavLink>
            <NavLink className={({ isActive }) => (isActive ? 'nav-link active' : 'nav-link')} to="/history">
              <HistoryIcon />
              <span>History</span>
            </NavLink>
            <NavLink className={({ isActive }) => (isActive ? 'nav-link active' : 'nav-link')} to="/exploration">
              <ExploreIcon />
              <span>Exploration</span>
            </NavLink>
          </nav>
        </div>
      </header>

      <Routes>
        <Route path="/" element={<Navigate to="/run" replace />} />
        <Route path="/run" element={<RunPage />} />
        <Route path="/history" element={<HistoryPage />} />
        <Route path="/exploration" element={<ExplorationPage />} />
        <Route path="/exploration/:explorationId" element={<ExplorationPage />} />
        <Route path="/experiments/:experimentId/exploration" element={<ExplorationPage />} />
        <Route path="/results/:jobId" element={<ResultsPage />} />
        <Route path="*" element={<Navigate to="/run" replace />} />
      </Routes>
    </div>
  )
}

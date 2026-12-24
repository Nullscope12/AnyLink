import { useState, useEffect, useMemo, useRef, useCallback } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import {
  Folder,
  Settings,
  Gauge,
  DownloadCloud,
  Sparkles,
  Trash2,
  Music,
  Film,
  Globe,
  PauseCircle,
  PlayCircle,
  RotateCcw,
  CheckCircle2,
  Layers,
  Search,
  X,
} from 'lucide-react'
import { THEMES, DEFAULT_CUSTOM_THEME, buildCustomTheme } from './themes'
import { formatBytes, formatSpeed } from './utils/format'
import ThemeSelector from './components/ThemeSelector'
import ThemeStudioModal from './components/ThemeStudioModal'
import LinkComposer from './components/LinkComposer'
import DownloadCard from './components/DownloadCard'
import SettingsModal from './components/SettingsModal'
import MiniPlayer from './components/MiniPlayer'

const FILTERS = [
  { id: 'all', label: 'All' },
  { id: 'active', label: 'Active' },
  { id: 'paused', label: 'Paused' },
  { id: 'completed', label: 'Completed' },
]

async function apiJson(path, options = {}) {
  const res = await fetch(path, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  })
  const data = await res.json().catch(() => ({}))
  if (!res.ok) {
    throw new Error(data.detail || `Request failed (${res.status})`)
  }
  return data
}

export default function App() {
  const [theme, setTheme] = useState(
    () => localStorage.getItem('anylink_theme') || 'obsidian-prism'
  )
  const [customThemeConfig, setCustomThemeConfig] = useState(() => {
    try {
      const saved = localStorage.getItem('anylink_custom_theme')
      return saved ? JSON.parse(saved) : DEFAULT_CUSTOM_THEME
    } catch {
      return DEFAULT_CUSTOM_THEME
    }
  })

  const [jobs, setJobs] = useState([])
  const [settings, setSettings] = useState({
    save_dir: '',
    theme: 'obsidian-prism',
    default_mp3_bitrate: '320',
    max_concurrent: 5,
    speed_limit_kbps: 0,
    turbo_threads: 8,
    auto_sort_folders: true,
    site_scanner_enabled: false,
    custom_theme: null,
  })
  const [filter, setFilter] = useState('all')
  const [searchQuery, setSearchQuery] = useState('')
  const [highlightedId, setHighlightedId] = useState(null)
  const [settingsOpen, setSettingsOpen] = useState(false)
  const [studioOpen, setStudioOpen] = useState(false)
  const [playingJob, setPlayingJob] = useState(null)
  const [inlineStream, setInlineStream] = useState(null)
  const [scanProgress, setScanProgress] = useState(null)
  const [sessionKey, setSessionKey] = useState(0)
  const [wsConnected, setWsConnected] = useState(false)
  const wsRef = useRef(null)
  const serverSessionRef = useRef(null)

  // Apply CSS variables whenever active theme or custom theme config changes
  useEffect(() => {
    const t =
      theme === 'custom'
        ? buildCustomTheme(customThemeConfig)
        : THEMES[theme] || THEMES['obsidian-prism']
    const root = document.documentElement
    Object.entries(t.vars).forEach(([k, v]) => {
      root.style.setProperty(k, v)
    })
    root.style.colorScheme = t.isLight ? 'light' : 'dark'
    localStorage.setItem('anylink_theme', t.id)
  }, [theme, customThemeConfig])

  // Initial HTTP hydration
  useEffect(() => {
    apiJson('/api/downloads').then(setJobs).catch(() => {})
    apiJson('/api/settings')
      .then((s) => {
        setSettings(s)
        if (s.custom_theme) {
          setCustomThemeConfig(s.custom_theme)
          localStorage.setItem(
            'anylink_custom_theme',
            JSON.stringify(s.custom_theme)
          )
        }
        if (s.theme && (s.theme === 'custom' || THEMES[s.theme])) {
          setTheme(s.theme)
        }
      })
      .catch(() => {})
  }, [])

  // Live WebSocket telemetry with auto-reconnect
  useEffect(() => {
    let alive = true
    let retryTimer = null

    const connect = () => {
      if (!alive) return
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
      const ws = new WebSocket(`${proto}//${window.location.host}/ws`)
      wsRef.current = ws

      ws.onopen = () => {
        if (alive) setWsConnected(true)
      }

      ws.onmessage = (evt) => {
        try {
          const msg = JSON.parse(evt.data)
          if (msg.type === 'initial_state') {
            if (
              msg.session_id &&
              serverSessionRef.current &&
              serverSessionRef.current !== msg.session_id
            ) {
              setSearchQuery('')
              setFilter('all')
              setPlayingJob(null)
              setHighlightedId(null)
              setSessionKey((k) => k + 1)
            }
            if (msg.session_id) {
              serverSessionRef.current = msg.session_id
            }
            setJobs(msg.jobs || [])
            if (msg.settings) setSettings(msg.settings)
          } else if (msg.type === 'job_update' && msg.job) {
            setJobs((prev) => {
              const idx = prev.findIndex((j) => j.id === msg.job.id)
              if (idx === -1) return [msg.job, ...prev]
              const next = [...prev]
              next[idx] = msg.job
              return next
            })
          } else if (msg.type === 'job_removed') {
            setJobs((prev) => prev.filter((j) => j.id !== msg.job_id))
            setPlayingJob((cur) => (cur?.id === msg.job_id ? null : cur))
          } else if (msg.type === 'scan_progress') {
            setScanProgress(msg)
          }
        } catch {
          // ignore malformed frames
        }
      }

      ws.onclose = () => {
        if (!alive) return
        setWsConnected(false)
        retryTimer = setTimeout(connect, 1800)
      }

      ws.onerror = () => {
        ws.close()
      }
    }

    connect()
    return () => {
      alive = false
      if (retryTimer) clearTimeout(retryTimer)
      wsRef.current?.close()
    }
  }, [])

  const handleChangeTheme = useCallback(async (themeId) => {
    setTheme(themeId)
    try {
      const updated = await apiJson('/api/settings', {
        method: 'POST',
        body: JSON.stringify({ theme: themeId }),
      })
      setSettings(updated)
    } catch {
      // local theme updates immediately
    }
  }, [])

  const handleApplyCustomTheme = useCallback(async (cfg) => {
    setCustomThemeConfig(cfg)
    localStorage.setItem('anylink_custom_theme', JSON.stringify(cfg))
    setTheme('custom')
    try {
      const updated = await apiJson('/api/settings', {
        method: 'POST',
        body: JSON.stringify({ theme: 'custom', custom_theme: cfg }),
      })
      setSettings(updated)
    } catch {
      // ignore
    }
  }, [])

  const handleProbe = useCallback(
    (url) =>
      apiJson('/api/probe', {
        method: 'POST',
        body: JSON.stringify({ url }),
      }),
    []
  )

  const handleStreamInline = useCallback(
    async ({ url, audioOnly = false, targetUrl = null, title = null, requestHeaders = null }) => {
      const res = await apiJson('/api/inline-stream', {
        method: 'POST',
        body: JSON.stringify({
          url,
          audio_only: audioOnly,
          target_url: targetUrl,
          title,
          request_headers: requestHeaders,
        }),
      })
      setPlayingJob(null)
      setInlineStream(res)
      return res
    },
    []
  )

  const handleScanSite = useCallback(
    async (url, deepScan = true, maxPages = 75) => {
      setScanProgress({ pages_scanned: 0, videos_found: 0, queue_remaining: 0 })
      try {
        return await apiJson('/api/scan-site', {
          method: 'POST',
          body: JSON.stringify({ url, deep_scan: deepScan, max_pages: maxPages }),
        })
      } finally {
        setScanProgress(null)
      }
    },
    []
  )

  const handleStopScanSite = useCallback(
    () => apiJson('/api/scan-site/stop', { method: 'POST' }),
    []
  )

  const handleStartDownload = useCallback(async (payload) => {
    const job = await apiJson('/api/downloads', {
      method: 'POST',
      body: JSON.stringify(payload),
    })
    setJobs((prev) => {
      if (prev.some((j) => j.id === job.id)) return prev
      return [job, ...prev]
    })
  }, [])

  const handleStartBatch = useCallback(async (payload) => {
    const res = await apiJson('/api/downloads/batch', {
      method: 'POST',
      body: JSON.stringify(payload),
    })
    if (res.created?.length) {
      setJobs((prev) => {
        const existing = new Set(prev.map((j) => j.id))
        const fresh = res.created.filter((j) => !existing.has(j.id))
        return [...fresh.reverse(), ...prev]
      })
    }
  }, [])

  const handlePause = useCallback(
    (id) => apiJson(`/api/downloads/${id}/pause`, { method: 'POST' }),
    []
  )
  const handleResume = useCallback(
    (id) => apiJson(`/api/downloads/${id}/resume`, { method: 'POST' }),
    []
  )
  const handleCancel = useCallback(
    (id) => apiJson(`/api/downloads/${id}/cancel`, { method: 'POST' }),
    []
  )
  const handleDelete = useCallback(
    (id) => apiJson(`/api/downloads/${id}`, { method: 'DELETE' }),
    []
  )
  const handleOpenFolder = useCallback(
    (id) => apiJson(`/api/downloads/${id}/open-folder`, { method: 'POST' }),
    []
  )
  const handleOpenFile = useCallback(
    (id) => apiJson(`/api/downloads/${id}/open-file`, { method: 'POST' }),
    []
  )

  const handlePauseAll = useCallback(
    () => apiJson('/api/downloads/pause-all', { method: 'POST' }),
    []
  )
  const handleResumeAll = useCallback(
    () => apiJson('/api/downloads/resume-all', { method: 'POST' }),
    []
  )
  const handleRetryAll = useCallback(
    () => apiJson('/api/downloads/retry-all', { method: 'POST' }),
    []
  )
  const handleClearCompleted = useCallback(
    () => apiJson('/api/downloads/clear-completed', { method: 'POST' }),
    []
  )

  const handlePickFolder = useCallback(async () => {
    const res = await apiJson('/api/pick-folder', { method: 'POST' })
    if (res.changed && res.save_dir) {
      setSettings((s) => ({ ...s, save_dir: res.save_dir }))
    }
    return res.save_dir
  }, [])

  const handleSaveSettings = useCallback(async (updates) => {
    const updated = await apiJson('/api/settings', {
      method: 'POST',
      body: JSON.stringify(updates),
    })
    setSettings(updated)
  }, [])

  const handleHighlightJob = useCallback((jobId) => {
    setFilter('all')
    setSearchQuery('')
    setHighlightedId(jobId)
    setTimeout(() => {
      document
        .getElementById(`job-card-${jobId}`)
        ?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    }, 60)
    setTimeout(() => setHighlightedId(null), 2600)
  }, [])

  const stats = useMemo(() => {
    let activeCount = 0
    let pausedCount = 0
    let completedCount = 0
    let errorCount = 0
    let totalSpeed = 0
    let totalDownloaded = 0

    for (const j of jobs) {
      if (['downloading', 'queued', 'probing', 'converting'].includes(j.status)) {
        activeCount += 1
      }
      if (j.status === 'paused') pausedCount += 1
      if (j.status === 'completed') completedCount += 1
      if (j.status === 'error' || j.status === 'cancelled') errorCount += 1
      if (j.status === 'downloading') totalSpeed += j.speed_bps || 0
      totalDownloaded += j.downloaded_bytes || 0
    }
    return {
      activeCount,
      pausedCount,
      completedCount,
      errorCount,
      totalSpeed,
      totalDownloaded,
    }
  }, [jobs])

  const filteredJobs = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    return jobs.filter((j) => {
      if (
        filter === 'active' &&
        !['downloading', 'queued', 'probing', 'converting'].includes(j.status)
      ) {
        return false
      }
      if (filter === 'paused' && j.status !== 'paused') return false
      if (filter === 'completed' && j.status !== 'completed') return false
      if (q) {
        const hay = `${j.title} ${j.filename} ${j.extractor} ${j.url}`.toLowerCase()
        return hay.includes(q)
      }
      return true
    })
  }, [jobs, filter, searchQuery])

  const hasFinished = jobs.some((j) =>
    ['completed', 'cancelled', 'error'].includes(j.status)
  )

  const activeThemeName =
    theme === 'custom'
      ? 'Custom Studio'
      : THEMES[theme]?.name || 'Obsidian Prism'

  return (
    <div
      className={`relative min-h-screen flex flex-col selection:bg-violet-500/30 ${
        playingJob ? 'pb-36' : ''
      }`}
    >
      {/* Animated Ambient Theme Backdrop */}
      <div className="fixed inset-0 pointer-events-none overflow-hidden z-0">
        <div className="absolute inset-0 bg-grid-pattern opacity-45" />
        <div
          className="animate-orb-a absolute -top-32 -left-24 h-[30rem] w-[30rem] rounded-full blur-[120px] transition-colors duration-700"
          style={{ background: 'var(--orb-1)' }}
        />
        <div
          className="animate-orb-b absolute top-1/3 -right-28 h-[28rem] w-[28rem] rounded-full blur-[130px] transition-colors duration-700"
          style={{ background: 'var(--orb-2)' }}
        />
        <div
          className="animate-orb-a absolute -bottom-32 left-1/3 h-[26rem] w-[26rem] rounded-full blur-[130px] transition-colors duration-700"
          style={{ background: 'var(--orb-3)' }}
        />
      </div>

      {/* Header */}
      <header className="relative z-20 w-full max-w-6xl mx-auto px-4 sm:px-6 pt-5 pb-3 flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <motion.div
            whileHover={{ rotate: 12, scale: 1.06 }}
            transition={{ type: 'spring', stiffness: 360, damping: 18 }}
            className="h-11 w-11 rounded-2xl prism-gradient-bg flex items-center justify-center shadow-lg relative overflow-hidden"
            style={{ boxShadow: 'var(--glow-shadow)' }}
          >
            <svg viewBox="0 0 24 24" className="h-6 w-6 text-white" fill="none">
              <path
                d="M12 3L21 18.5H3L12 3Z"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinejoin="round"
              />
              <path
                d="M12 8.5V15M12 15L9.5 12.5M12 15L14.5 12.5"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </svg>
          </motion.div>

          <div>
            <div className="flex items-center gap-2">
              <span className="text-xl font-display font-bold tracking-tight">
                Any<span className="prism-text">Link</span>
              </span>
              <span
                className="inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[11px] font-medium border"
                style={{
                  borderColor: 'var(--border-subtle)',
                  background: 'var(--bg-card)',
                  color: wsConnected ? 'var(--success)' : 'var(--warning)',
                }}
              >
                <span
                  className={`h-1.5 w-1.5 rounded-full ${
                    wsConnected ? 'animate-pulse' : ''
                  }`}
                  style={{
                    backgroundColor: wsConnected
                      ? 'var(--success)'
                      : 'var(--warning)',
                  }}
                />
                {wsConnected ? 'Live' : 'Connecting'}
              </span>

              {settings.speed_limit_kbps > 0 && (
                <span
                  className="hidden sm:inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-mono-num border"
                  style={{
                    borderColor: 'var(--border-subtle)',
                    background: 'var(--bg-card)',
                    color: 'var(--warning)',
                  }}
                >
                  Cap {settings.speed_limit_kbps} KB/s
                </span>
              )}
            </div>
            <p className="text-xs" style={{ color: 'var(--text-muted)' }}>
              Universal Video, MP3 & Direct File Engine
            </p>
          </div>
        </div>

        <div className="flex items-center gap-2.5">
          <motion.button
            whileHover={{ scale: 1.02 }}
            whileTap={{ scale: 0.97 }}
            onClick={() => setSettingsOpen(true)}
            className="hidden md:flex glass-card items-center gap-2 rounded-xl px-3.5 py-2 text-xs font-medium max-w-[230px] cursor-pointer"
            style={{ color: 'var(--text-secondary)' }}
            title={`Saving to: ${settings.save_dir}`}
          >
            <Folder
              className="h-3.5 w-3.5 shrink-0"
              style={{ color: 'var(--accent-2)' }}
            />
            <span className="truncate font-mono-num">
              {settings.save_dir || 'Downloads'}
            </span>
          </motion.button>

          <ThemeSelector
            activeTheme={theme}
            customThemeConfig={customThemeConfig}
            onChangeTheme={handleChangeTheme}
            onOpenStudio={() => setStudioOpen(true)}
          />

          <motion.button
            whileHover={{ scale: 1.05, rotate: 18 }}
            whileTap={{ scale: 0.95 }}
            onClick={() => setSettingsOpen(true)}
            className="glass-card h-10 w-10 rounded-xl flex items-center justify-center cursor-pointer"
            style={{ color: 'var(--text-primary)' }}
            title="Engine & Extension Settings"
          >
            <Settings className="h-4 w-4" />
          </motion.button>
        </div>
      </header>

      {/* Main Content */}
      <main className="relative z-10 flex-1 w-full max-w-6xl mx-auto px-4 sm:px-6 py-6 space-y-7">
        {/* Hero Headline + Link Input */}
        <section className="space-y-5">
          <div className="text-center max-w-2xl mx-auto space-y-2">
            <motion.div
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              className="inline-flex items-center gap-1.5 rounded-full px-3 py-1 text-xs font-semibold border"
              style={{
                background: 'var(--bg-card)',
                borderColor: 'var(--border-subtle)',
                color: 'var(--text-secondary)',
              }}
            >
              <Sparkles
                className="h-3.5 w-3.5"
                style={{ color: 'var(--accent-1)' }}
              />
              <span>
                Playlists · Clip Trimming · Studio MP3 · Turbo Multi-Thread
              </span>
            </motion.div>

            <motion.h1
              initial={{ opacity: 0, y: 12 }}
              animate={{ opacity: 1, y: 0 }}
              transition={{ delay: 0.05 }}
              className="text-3xl sm:text-4xl md:text-5xl font-display font-bold tracking-tight"
            >
              Drop any link.{' '}
              <span className="prism-text">Download anything.</span>
            </motion.h1>
          </div>

          <LinkComposer
            key={sessionKey}
            defaultMp3Bitrate={settings.default_mp3_bitrate}
            defaultTurboThreads={settings.turbo_threads}
            siteScannerEnabled={Boolean(settings.site_scanner_enabled)}
            scanProgress={scanProgress}
            onProbe={handleProbe}
            onScanSite={handleScanSite}
            onStopScanSite={handleStopScanSite}
            onStartDownload={handleStartDownload}
            onStartBatch={handleStartBatch}
            onHighlightJob={handleHighlightJob}
            onStreamInline={handleStreamInline}
          />
        </section>

        {/* Live Telemetry Summary Strip */}
        <section className="grid grid-cols-2 lg:grid-cols-4 gap-3">
          {[
            {
              icon: DownloadCloud,
              label: 'Active Transfers',
              value: stats.activeCount,
              color: 'var(--accent-2)',
            },
            {
              icon: Gauge,
              label: 'Live Speed',
              value: formatSpeed(stats.totalSpeed),
              color: 'var(--accent-1)',
              mono: true,
            },
            {
              icon: CheckCircle2,
              label: 'Completed',
              value: stats.completedCount,
              color: 'var(--success)',
            },
            {
              icon: Layers,
              label: 'Data Received',
              value: formatBytes(stats.totalDownloaded),
              color: 'var(--accent-3)',
              mono: true,
            },
          ].map((stat, i) => {
            const Icon = stat.icon
            return (
              <motion.div
                key={stat.label}
                initial={{ opacity: 0, y: 12 }}
                animate={{ opacity: 1, y: 0 }}
                transition={{ delay: 0.06 * i }}
                className="glass-card rounded-2xl px-4 py-3.5 flex items-center gap-3.5"
              >
                <div
                  className="h-10 w-10 rounded-xl flex items-center justify-center shrink-0"
                  style={{ background: 'var(--bar-track)', color: stat.color }}
                >
                  <Icon className="h-5 w-5" />
                </div>
                <div className="min-w-0">
                  <div
                    className="text-xs font-medium truncate"
                    style={{ color: 'var(--text-muted)' }}
                  >
                    {stat.label}
                  </div>
                  <div
                    className={`text-lg font-bold truncate ${
                      stat.mono ? 'font-mono-num' : 'font-display'
                    }`}
                    style={{ color: 'var(--text-primary)' }}
                  >
                    {stat.value}
                  </div>
                </div>
              </motion.div>
            )
          })}
        </section>

        {/* Queue Toolbar: Filter Tabs, Search & Bulk Actions */}
        <section className="space-y-4">
          <div className="flex flex-col lg:flex-row lg:items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-3">
              <div
                className="glass-card inline-flex items-center p-1 rounded-xl gap-1"
                style={{ background: 'var(--bg-elevated)' }}
              >
                {FILTERS.map((f) => {
                  const active = filter === f.id
                  const count =
                    f.id === 'all'
                      ? jobs.length
                      : f.id === 'active'
                        ? stats.activeCount
                        : f.id === 'paused'
                          ? stats.pausedCount
                          : stats.completedCount

                  return (
                    <button
                      key={f.id}
                      onClick={() => setFilter(f.id)}
                      className="relative px-3.5 py-1.5 rounded-lg text-xs font-semibold transition-colors cursor-pointer flex items-center gap-1.5"
                      style={{
                        color: active ? '#fff' : 'var(--text-secondary)',
                      }}
                    >
                      {active && (
                        <motion.span
                          layoutId="queue-filter-pill"
                          className="absolute inset-0 rounded-lg prism-gradient-bg shadow"
                          transition={{
                            type: 'spring',
                            stiffness: 420,
                            damping: 30,
                          }}
                        />
                      )}
                      <span className="relative z-10">{f.label}</span>
                      <span
                        className="relative z-10 rounded-full px-1.5 py-0.2 text-[10px] font-mono-num"
                        style={{
                          background: active
                            ? 'rgba(255,255,255,0.22)'
                            : 'var(--bar-track)',
                        }}
                      >
                        {count}
                      </span>
                    </button>
                  )
                })}
              </div>

              {/* Search Bar */}
              {jobs.length > 0 && (
                <div
                  className="glass-card rounded-xl px-3 py-1.5 flex items-center gap-2 min-w-[200px]"
                  style={{ background: 'var(--bg-input)' }}
                >
                  <Search
                    className="h-3.5 w-3.5 shrink-0"
                    style={{ color: 'var(--text-muted)' }}
                  />
                  <input
                    type="text"
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    placeholder="Search queue..."
                    className="bg-transparent text-xs outline-none w-36 sm:w-48"
                    style={{ color: 'var(--text-primary)' }}
                  />
                  {searchQuery && (
                    <button
                      type="button"
                      onClick={() => setSearchQuery('')}
                      className="cursor-pointer"
                      style={{ color: 'var(--text-muted)' }}
                    >
                      <X className="h-3.5 w-3.5" />
                    </button>
                  )}
                </div>
              )}
            </div>

            {/* Bulk Queue Controls */}
            <div className="flex flex-wrap items-center gap-2">
              {stats.activeCount > 0 && (
                <motion.button
                  whileTap={{ scale: 0.96 }}
                  onClick={handlePauseAll}
                  className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                  style={{ color: 'var(--warning)' }}
                >
                  <PauseCircle className="h-3.5 w-3.5" />
                  <span>Pause All</span>
                </motion.button>
              )}

              {stats.pausedCount > 0 && (
                <motion.button
                  whileTap={{ scale: 0.96 }}
                  onClick={handleResumeAll}
                  className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                  style={{ color: 'var(--accent-2)' }}
                >
                  <PlayCircle className="h-3.5 w-3.5" />
                  <span>Resume All</span>
                </motion.button>
              )}

              {stats.errorCount > 0 && (
                <motion.button
                  whileTap={{ scale: 0.96 }}
                  onClick={handleRetryAll}
                  className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                  style={{ color: 'var(--text-primary)' }}
                >
                  <RotateCcw className="h-3.5 w-3.5" />
                  <span>Retry Failed</span>
                </motion.button>
              )}

              {hasFinished && (
                <motion.button
                  whileHover={{ scale: 1.03 }}
                  whileTap={{ scale: 0.96 }}
                  onClick={handleClearCompleted}
                  className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                  style={{ color: 'var(--text-secondary)' }}
                >
                  <Trash2 className="h-3.5 w-3.5" />
                  <span>Clear Finished</span>
                </motion.button>
              )}
            </div>
          </div>

          {/* Queue Cards / Empty State */}
          {filteredJobs.length === 0 ? (
            <motion.div
              initial={{ opacity: 0, y: 10 }}
              animate={{ opacity: 1, y: 0 }}
              className="glass-panel rounded-3xl p-8 sm:p-12 text-center space-y-6"
            >
              <div className="mx-auto h-16 w-16 rounded-2xl prism-gradient-bg flex items-center justify-center text-white shadow-xl">
                <DownloadCloud className="h-8 w-8" />
              </div>
              <div className="space-y-1.5 max-w-md mx-auto">
                <h3
                  className="text-lg font-display font-bold"
                  style={{ color: 'var(--text-primary)' }}
                >
                  {jobs.length === 0
                    ? 'Ready for your first link'
                    : searchQuery
                      ? 'No matching downloads'
                      : `No ${filter} downloads`}
                </h3>
                <p className="text-sm" style={{ color: 'var(--text-secondary)' }}>
                  Paste any video, playlist, SoundCloud track, or direct file
                  link above — trim clips, embed subtitles, extract 320 kbps
                  MP3s, or accelerate direct downloads with Turbo streams.
                </p>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-3 gap-3 max-w-2xl mx-auto text-left">
                {[
                  {
                    icon: Film,
                    title: 'Playlists, 4K & Clips',
                    desc: 'Select tracks from playlists, trim time ranges, and embed subtitles.',
                  },
                  {
                    icon: Music,
                    title: 'Studio MP3 & Player',
                    desc: 'Extract 320 kbps MP3s and play them right inside AnyLink.',
                  },
                  {
                    icon: PauseCircle,
                    title: 'Turbo Pause & Resume',
                    desc: 'Multi-thread HTTP segments, live speed cap, and full resumability.',
                  },
                ].map((feat) => {
                  const Icon = feat.icon
                  return (
                    <div
                      key={feat.title}
                      className="glass-card rounded-2xl p-4 space-y-1.5"
                    >
                      <Icon
                        className="h-5 w-5"
                        style={{ color: 'var(--accent-2)' }}
                      />
                      <div
                        className="text-sm font-semibold"
                        style={{ color: 'var(--text-primary)' }}
                      >
                        {feat.title}
                      </div>
                      <div
                        className="text-xs leading-relaxed"
                        style={{ color: 'var(--text-muted)' }}
                      >
                        {feat.desc}
                      </div>
                    </div>
                  )
                })}
              </div>
            </motion.div>
          ) : (
            <motion.div layout className="space-y-3">
              <AnimatePresence mode="popLayout">
                {filteredJobs.map((job) => (
                  <DownloadCard
                    key={job.id}
                    job={job}
                    highlighted={highlightedId === job.id}
                    onPause={handlePause}
                    onResume={handleResume}
                    onCancel={handleCancel}
                    onDelete={handleDelete}
                    onOpenFolder={handleOpenFolder}
                    onOpenFile={handleOpenFile}
                    onPlayMedia={(j) => {
                      setInlineStream(null)
                      setPlayingJob(j)
                    }}
                  />
                ))}
              </AnimatePresence>
            </motion.div>
          )}
        </section>
      </main>

      {/* Footer */}
      <footer
        className="relative z-10 w-full max-w-6xl mx-auto px-4 sm:px-6 py-5 flex flex-wrap items-center justify-between gap-2 text-xs"
        style={{ color: 'var(--text-muted)' }}
      >
        <span className="inline-flex items-center gap-1.5">
          <Globe className="h-3.5 w-3.5" />
          AnyLink Universal Downloader · Powered by yt-dlp, FFmpeg & Turbo HTTP
          Streams
        </span>
        <span className="font-mono-num">Theme: {activeThemeName}</span>
      </footer>

      <MiniPlayer
        job={playingJob}
        inlineStream={inlineStream}
        onClose={() => {
          setPlayingJob(null)
          setInlineStream(null)
        }}
        onDownloadInline={(stream) => {
          if (stream?.source_url) {
            handleStartDownload({
              url: stream.source_url,
              mode: stream.is_video ? 'video' : 'audio_mp3',
              mp3_bitrate: settings.default_mp3_bitrate || '320',
              turbo_threads: settings.turbo_threads || 8,
            }).catch(() => {})
          }
        }}
      />

      <SettingsModal
        open={settingsOpen}
        settings={settings}
        onClose={() => setSettingsOpen(false)}
        onSaveSettings={handleSaveSettings}
        onPickFolder={handlePickFolder}
      />

      <ThemeStudioModal
        open={studioOpen}
        initialConfig={customThemeConfig}
        onClose={() => setStudioOpen(false)}
        onApplyCustomTheme={handleApplyCustomTheme}
      />
    </div>
  )
}

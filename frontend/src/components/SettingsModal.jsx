import { useState, useEffect } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import {
  X,
  FolderOpen,
  Save,
  SlidersHorizontal,
  Loader2,
  Zap,
  Gauge,
  FolderTree,
  Puzzle,
  Copy,
  Check,
  Radar,
  KeyRound,
} from 'lucide-react'

const SPEED_PRESETS = [
  { label: 'Unlimited', kbps: 0 },
  { label: '2 MB/s', kbps: 2048 },
  { label: '5 MB/s', kbps: 5120 },
  { label: '15 MB/s', kbps: 15360 },
]

export default function SettingsModal({
  open,
  settings,
  onClose,
  onSaveSettings,
  onPickFolder,
}) {
  const [saveDir, setSaveDir] = useState(settings.save_dir || '')
  const [bitrate, setBitrate] = useState(settings.default_mp3_bitrate || '320')
  const [maxConcurrent, setMaxConcurrent] = useState(
    settings.max_concurrent || 5
  )
  const [turboThreads, setTurboThreads] = useState(settings.turbo_threads || 16)
  const [speedLimit, setSpeedLimit] = useState(settings.speed_limit_kbps || 0)
  const [autoSort, setAutoSort] = useState(Boolean(settings.auto_sort_folders))
  const [siteScanner, setSiteScanner] = useState(
    Boolean(settings.site_scanner_enabled)
  )
  const [teraboxNdus, setTeraboxNdus] = useState('')
  const [extPath, setExtPath] = useState('')
  const [copiedExt, setCopiedExt] = useState(false)
  const [picking, setPicking] = useState(false)
  const [saving, setSaving] = useState(false)

  useEffect(() => {
    if (open) {
      setSaveDir(settings.save_dir || '')
      setBitrate(settings.default_mp3_bitrate || '320')
      setMaxConcurrent(settings.max_concurrent || 5)
      setTurboThreads(settings.turbo_threads || 16)
      setSpeedLimit(settings.speed_limit_kbps || 0)
      setAutoSort(Boolean(settings.auto_sort_folders))
      setSiteScanner(Boolean(settings.site_scanner_enabled))
      setTeraboxNdus('')
      fetch('/api/extension/info')
        .then((r) => r.json())
        .then((d) => setExtPath(d.path || ''))
        .catch(() => {})
    }
  }, [open, settings])

  const handleBrowse = async () => {
    setPicking(true)
    try {
      const chosen = await onPickFolder()
      if (chosen) setSaveDir(chosen)
    } finally {
      setPicking(false)
    }
  }

  const handleSave = async (e) => {
    e.preventDefault()
    setSaving(true)
    try {
      const payload = {
        save_dir: saveDir,
        default_mp3_bitrate: bitrate,
        max_concurrent: Number(maxConcurrent),
        turbo_threads: Number(turboThreads),
        speed_limit_kbps: Number(speedLimit) || 0,
        auto_sort_folders: autoSort,
        site_scanner_enabled: siteScanner,
      }
      if (teraboxNdus.trim()) {
        payload.terabox_ndus = teraboxNdus.trim()
      }
      await onSaveSettings(payload)
      onClose()
    } finally {
      setSaving(false)
    }
  }

  const copyExtPath = () => {
    if (!extPath) return
    navigator.clipboard.writeText(extPath)
    setCopiedExt(true)
    setTimeout(() => setCopiedExt(false), 1800)
  }

  return (
    <AnimatePresence>
      {open && (
        <motion.div
          initial={{ opacity: 0 }}
          animate={{ opacity: 1 }}
          exit={{ opacity: 0 }}
          className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/60 backdrop-blur-md"
          onClick={onClose}
        >
          <motion.form
            initial={{ opacity: 0, scale: 0.94, y: 12 }}
            animate={{ opacity: 1, scale: 1, y: 0 }}
            exit={{ opacity: 0, scale: 0.94, y: 12 }}
            transition={{ type: 'spring', stiffness: 380, damping: 28 }}
            onClick={(e) => e.stopPropagation()}
            onSubmit={handleSave}
            className="glass-panel w-full max-w-xl max-h-[90vh] overflow-y-auto rounded-2xl p-6 shadow-2xl space-y-5"
          >
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2.5">
                <div className="h-9 w-9 rounded-xl prism-gradient-bg flex items-center justify-center text-white">
                  <SlidersHorizontal className="h-4 w-4" />
                </div>
                <div>
                  <h2
                    className="text-lg font-display font-bold"
                    style={{ color: 'var(--text-primary)' }}
                  >
                    Engine & Folder Settings
                  </h2>
                  <p className="text-xs" style={{ color: 'var(--text-muted)' }}>
                    Turbo streams, bandwidth cap, auto-sorting & browser extension
                  </p>
                </div>
              </div>
              <button
                type="button"
                onClick={onClose}
                className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                style={{ color: 'var(--text-muted)' }}
              >
                <X className="h-5 w-5" />
              </button>
            </div>

            <div className="space-y-4">
              {/* Save Folder */}
              <div>
                <label
                  className="block text-xs font-semibold uppercase tracking-wider mb-2"
                  style={{ color: 'var(--text-secondary)' }}
                >
                  Save Folder
                </label>
                <div className="flex gap-2">
                  <input
                    type="text"
                    value={saveDir}
                    onChange={(e) => setSaveDir(e.target.value)}
                    className="flex-1 rounded-xl px-3.5 py-2.5 text-sm outline-none border font-mono-num"
                    style={{
                      background: 'var(--bg-input)',
                      borderColor: 'var(--border-subtle)',
                      color: 'var(--text-primary)',
                    }}
                  />
                  <motion.button
                    type="button"
                    whileTap={{ scale: 0.96 }}
                    disabled={picking}
                    onClick={handleBrowse}
                    className="glass-card rounded-xl px-3.5 py-2.5 text-sm font-medium flex items-center gap-1.5 cursor-pointer"
                    style={{ color: 'var(--text-primary)' }}
                  >
                    {picking ? (
                      <Loader2 className="h-4 w-4 animate-spin" />
                    ) : (
                      <FolderOpen className="h-4 w-4" />
                    )}
                    <span>Browse</span>
                  </motion.button>
                </div>
              </div>

              {/* Auto-Sort Folders */}
              <div
                className="rounded-xl p-3.5 border flex items-center justify-between gap-3"
                style={{
                  background: 'var(--bg-input)',
                  borderColor: 'var(--border-subtle)',
                }}
              >
                <div className="flex items-center gap-3">
                  <FolderTree
                    className="h-5 w-5 shrink-0"
                    style={{ color: 'var(--accent-2)' }}
                  />
                  <div>
                    <div
                      className="text-sm font-semibold"
                      style={{ color: 'var(--text-primary)' }}
                    >
                      Auto-Sort Into Subfolders
                    </div>
                    <div className="text-xs" style={{ color: 'var(--text-muted)' }}>
                      Organize into Videos/, Music/, Pictures/, and Files/ automatically
                    </div>
                  </div>
                </div>
                <button
                  type="button"
                  onClick={() => setAutoSort((v) => !v)}
                  className="w-12 h-6 rounded-full p-0.5 transition-colors cursor-pointer shrink-0"
                  style={{
                    background: autoSort ? 'var(--accent-2)' : 'var(--bar-track)',
                  }}
                >
                  <div
                    className={`h-5 w-5 rounded-full bg-white shadow transition-transform ${
                      autoSort ? 'translate-x-6' : 'translate-x-0'
                    }`}
                  />
                </button>
              </div>

              {/* Site Video Scanner Feature Toggle */}
              <div
                className="rounded-xl p-3.5 border flex items-center justify-between gap-3"
                style={{
                  background: 'var(--bg-input)',
                  borderColor: siteScanner
                    ? 'var(--border-strong)'
                    : 'var(--border-subtle)',
                }}
              >
                <div className="flex items-center gap-3">
                  <Radar
                    className="h-5 w-5 shrink-0"
                    style={{ color: 'var(--accent-1)' }}
                  />
                  <div>
                    <div
                      className="text-sm font-semibold"
                      style={{ color: 'var(--text-primary)' }}
                    >
                      Site Video Scanner
                    </div>
                    <div className="text-xs" style={{ color: 'var(--text-muted)' }}>
                      Unlock scanning any website link to list, filter &amp; remove videos before downloading
                    </div>
                  </div>
                </div>
                <button
                  type="button"
                  role="switch"
                  aria-checked={siteScanner}
                  onClick={() => setSiteScanner((v) => !v)}
                  className="w-12 h-6 rounded-full p-0.5 transition-colors cursor-pointer shrink-0"
                  style={{
                    background: siteScanner
                      ? 'var(--accent-1)'
                      : 'var(--bar-track)',
                  }}
                >
                  <div
                    className={`h-5 w-5 rounded-full bg-white shadow transition-transform ${
                      siteScanner ? 'translate-x-6' : 'translate-x-0'
                    }`}
                  />
                </button>
              </div>

              {/* Default MP3 Bitrate */}
              <div>
                <label
                  className="block text-xs font-semibold uppercase tracking-wider mb-2"
                  style={{ color: 'var(--text-secondary)' }}
                >
                  Default MP3 Bitrate
                </label>
                <div className="grid grid-cols-3 gap-2">
                  {['320', '192', '128'].map((val) => {
                    const active = bitrate === val
                    return (
                      <button
                        key={val}
                        type="button"
                        onClick={() => setBitrate(val)}
                        className="rounded-xl py-2.5 text-xs font-semibold border cursor-pointer transition-all"
                        style={{
                          background: active
                            ? 'var(--bg-card-hover)'
                            : 'var(--bar-track)',
                          borderColor: active
                            ? 'var(--accent-2)'
                            : 'var(--border-subtle)',
                          color: active
                            ? 'var(--text-primary)'
                            : 'var(--text-secondary)',
                        }}
                      >
                        {val} kbps
                      </button>
                    )
                  })}
                </div>
              </div>

              {/* Turbo Threads & Concurrent */}
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                <div>
                  <div className="flex items-center justify-between mb-2">
                    <label
                      className="text-xs font-semibold uppercase tracking-wider flex items-center gap-1"
                      style={{ color: 'var(--text-secondary)' }}
                    >
                      <Zap className="h-3.5 w-3.5" style={{ color: 'var(--warning)' }} />
                      Turbo Threads
                    </label>
                    <span
                      className="text-sm font-mono-num font-bold"
                      style={{ color: 'var(--warning)' }}
                    >
                      {turboThreads}x
                    </span>
                  </div>
                  <input
                    type="range"
                    min={1}
                    max={16}
                    value={turboThreads}
                    onChange={(e) => setTurboThreads(Number(e.target.value))}
                    className="w-full accent-amber-400 cursor-pointer"
                  />
                </div>

                <div>
                  <div className="flex items-center justify-between mb-2">
                    <label
                      className="text-xs font-semibold uppercase tracking-wider"
                      style={{ color: 'var(--text-secondary)' }}
                    >
                      Max Concurrent
                    </label>
                    <span
                      className="text-sm font-mono-num font-bold"
                      style={{ color: 'var(--accent-2)' }}
                    >
                      {maxConcurrent}
                    </span>
                  </div>
                  <input
                    type="range"
                    min={1}
                    max={10}
                    value={maxConcurrent}
                    onChange={(e) => setMaxConcurrent(Number(e.target.value))}
                    className="w-full accent-violet-500 cursor-pointer"
                  />
                </div>
              </div>

              {/* Speed Limiter */}
              <div>
                <div className="flex items-center justify-between mb-2">
                  <label
                    className="text-xs font-semibold uppercase tracking-wider flex items-center gap-1.5"
                    style={{ color: 'var(--text-secondary)' }}
                  >
                    <Gauge className="h-3.5 w-3.5" style={{ color: 'var(--accent-2)' }} />
                    Speed Limiter (KB/s, 0 = Unlimited)
                  </label>
                  <span
                    className="text-xs font-mono-num"
                    style={{ color: 'var(--text-primary)' }}
                  >
                    {speedLimit > 0 ? `${speedLimit} KB/s` : 'Unlimited'}
                  </span>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  {SPEED_PRESETS.map((p) => (
                    <button
                      key={p.kbps}
                      type="button"
                      onClick={() => setSpeedLimit(p.kbps)}
                      className="rounded-lg px-2.5 py-1.5 text-xs font-medium border cursor-pointer"
                      style={{
                        background:
                          Number(speedLimit) === p.kbps
                            ? 'var(--bg-card-hover)'
                            : 'var(--bar-track)',
                        borderColor:
                          Number(speedLimit) === p.kbps
                            ? 'var(--accent-2)'
                            : 'var(--border-subtle)',
                        color:
                          Number(speedLimit) === p.kbps
                            ? 'var(--text-primary)'
                            : 'var(--text-secondary)',
                      }}
                    >
                      {p.label}
                    </button>
                  ))}
                  <input
                    type="number"
                    min={0}
                    step={256}
                    value={speedLimit}
                    onChange={(e) => setSpeedLimit(Number(e.target.value) || 0)}
                    className="w-24 rounded-lg px-2.5 py-1 text-xs font-mono-num border outline-none"
                    style={{
                      background: 'var(--bg-input)',
                      borderColor: 'var(--border-subtle)',
                      color: 'var(--text-primary)',
                    }}
                  />
                </div>
              </div>

              {/* Chrome / Edge Extension Card */}
              <div
                className="rounded-xl p-3.5 border space-y-2"
                style={{
                  background: 'var(--bg-input)',
                  borderColor: 'var(--border-subtle)',
                }}
              >
                <div className="flex items-center justify-between gap-2">
                  <div className="flex items-center gap-2 text-xs font-semibold" style={{ color: 'var(--text-primary)' }}>
                    <KeyRound className="h-4 w-4" style={{ color: 'var(--warning)' }} />
                    TeraBox Session Cookie (RAM-Only · Optional)
                  </div>
                  {settings.has_terabox_cookie && (
                    <button
                      type="button"
                      onClick={() => onSaveSettings({ terabox_ndus: '' })}
                      className="text-[11px] underline cursor-pointer"
                      style={{ color: 'var(--danger)' }}
                    >
                      Clear Active Cookie
                    </button>
                  )}
                </div>
                <p className="text-xs leading-relaxed" style={{ color: 'var(--text-muted)' }}>
                  Only needed if TeraBox blocks anonymous downloads. Kept strictly in memory and wiped when the server stops.
                </p>
                <input
                  type="password"
                  value={teraboxNdus}
                  onChange={(e) => setTeraboxNdus(e.target.value)}
                  placeholder={
                    settings.has_terabox_cookie
                      ? 'Active in RAM (paste new ndus cookie to replace)'
                      : 'Paste ndus cookie value (optional)...'
                  }
                  className="w-full rounded-xl px-3 py-2 text-xs font-mono-num border outline-none"
                  style={{
                    background: 'var(--bar-track)',
                    borderColor: 'var(--border-subtle)',
                    color: 'var(--text-primary)',
                  }}
                />
              </div>

              <div
                className="rounded-xl p-3.5 border space-y-2"
                style={{
                  background: 'var(--bg-input)',
                  borderColor: 'var(--border-subtle)',
                }}
              >
                <div className="flex items-center gap-2 text-xs font-semibold" style={{ color: 'var(--text-primary)' }}>
                  <Puzzle className="h-4 w-4" style={{ color: 'var(--accent-1)' }} />
                  Chrome / Edge Companion Extension
                </div>
                <p className="text-xs leading-relaxed" style={{ color: 'var(--text-muted)' }}>
                  Open <code>chrome://extensions</code> or <code>edge://extensions</code>, enable <strong>Developer mode</strong>, click <strong>Load unpacked</strong>, and select:
                </p>
                {extPath && (
                  <div className="flex items-center gap-2">
                    <code
                      className="flex-1 truncate rounded-lg px-2.5 py-1.5 text-[11px] font-mono-num border"
                      style={{
                        background: 'var(--bar-track)',
                        borderColor: 'var(--border-subtle)',
                        color: 'var(--text-secondary)',
                      }}
                    >
                      {extPath}
                    </code>
                    <button
                      type="button"
                      onClick={copyExtPath}
                      className="glass-card rounded-lg px-2.5 py-1.5 text-xs flex items-center gap-1 cursor-pointer"
                      style={{ color: 'var(--text-primary)' }}
                    >
                      {copiedExt ? (
                        <Check className="h-3.5 w-3.5" style={{ color: 'var(--success)' }} />
                      ) : (
                        <Copy className="h-3.5 w-3.5" />
                      )}
                      <span>{copiedExt ? 'Copied' : 'Copy'}</span>
                    </button>
                  </div>
                )}
              </div>
            </div>

            <div className="flex justify-end gap-2 pt-2">
              <button
                type="button"
                onClick={onClose}
                className="glass-card rounded-xl px-4 py-2 text-sm font-medium cursor-pointer"
                style={{ color: 'var(--text-secondary)' }}
              >
                Cancel
              </button>
              <motion.button
                type="submit"
                disabled={saving}
                whileTap={{ scale: 0.96 }}
                className="prism-gradient-bg rounded-xl px-5 py-2 text-sm font-semibold text-white flex items-center gap-2 shadow-lg cursor-pointer"
              >
                {saving ? (
                  <Loader2 className="h-4 w-4 animate-spin" />
                ) : (
                  <Save className="h-4 w-4" />
                )}
                <span>Save Settings</span>
              </motion.button>
            </div>
          </motion.form>
        </motion.div>
      )}
    </AnimatePresence>
  )
}

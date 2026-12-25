import { useState, useRef, useEffect } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import {
  Link2,
  ClipboardPaste,
  Search,
  Download,
  Film,
  Music,
  FileArchive,
  X,
  Loader2,
  Sparkles,
  ShieldCheck,
  Clock,
  HardDrive,
  Scissors,
  Captions,
  Image as ImageIcon,
  Zap,
  ListMusic,
  CheckSquare,
  Square,
  AlertTriangle,
  Upload,
  Layers,
  Radar,
  Trash2,
  Play,
  Folder,
  ChevronDown,
  ChevronRight,
} from 'lucide-react'
import { formatBytes, formatDuration } from '../utils/format'

const MP3_BITRATES = [
  { value: '320', label: '320 kbps · Studio' },
  { value: '192', label: '192 kbps · High' },
  { value: '128', label: '128 kbps · Compact' },
]

export default function LinkComposer({
  defaultMp3Bitrate,
  defaultTurboThreads,
  siteScannerEnabled,
  scanProgress,
  onProbe,
  onScanSite,
  onStopScanSite,
  onStartDownload,
  onStartBatch,
  onHighlightJob,
  onStreamInline,
}) {
  const [composerTab, setComposerTab] = useState('single') // 'single' | 'batch' | 'scan'
  const [url, setUrl] = useState('')
  const [batchText, setBatchText] = useState('')
  const [batchMode, setBatchMode] = useState('video')
  const [focused, setFocused] = useState(false)
  const [probing, setProbing] = useState(false)
  const [streaming, setStreaming] = useState(false)
  const [starting, setStarting] = useState(false)
  const [error, setError] = useState('')
  const [probe, setProbe] = useState(null)

  // Site Video Scanner state (only active when siteScannerEnabled === true)
  const [scanUrl, setScanUrl] = useState('')
  const [deepScan, setDeepScan] = useState(true)
  const [maxScanPages, setMaxScanPages] = useState(75)
  const [scanning, setScanning] = useState(false)
  const [scanResult, setScanResult] = useState(null)
  const [scanFilter, setScanFilter] = useState('')
  const [scanMode, setScanMode] = useState('video')

  useEffect(() => {
    if (!siteScannerEnabled && composerTab === 'scan') {
      setComposerTab('single')
      setScanResult(null)
    }
  }, [siteScannerEnabled, composerTab])

  // Receive URLs detected by the Windows Desktop Clipboard Link Watcher
  useEffect(() => {
    const onClipboardUrl = (evt) => {
      const incoming = evt?.detail?.url?.trim()
      if (!incoming) return
      setError('')
      setComposerTab((tab) => {
        if (tab === 'batch') {
          setBatchText((prev) => (prev ? `${prev}\n${incoming}` : incoming))
          return tab
        }
        if (tab === 'scan') {
          setScanUrl(incoming)
          return tab
        }
        lastAnalyzedUrlRef.current = ''
        pendingImmediateAnalyzeRef.current = true
        setUrl(incoming)
        return tab
      })
    }
    window.addEventListener('anylink:clipboard-url', onClipboardUrl)
    return () => window.removeEventListener('anylink:clipboard-url', onClipboardUrl)
  }, [])

  const [mode, setMode] = useState('video')
  const [selectedFormatId, setSelectedFormatId] = useState('')
  const [mp3Bitrate, setMp3Bitrate] = useState(defaultMp3Bitrate || '320')
  const [customFilename, setCustomFilename] = useState('')

  // Advanced options
  const [showAdvanced, setShowAdvanced] = useState(false)
  const [trimStart, setTrimStart] = useState('')
  const [trimEnd, setTrimEnd] = useState('')
  const [downloadSubtitles, setDownloadSubtitles] = useState(false)
  const [saveThumbnail, setSaveThumbnail] = useState(false)
  const [turboThreads, setTurboThreads] = useState(defaultTurboThreads || 16)

  // Playlist / Folder selection
  const [selectedPlaylistIds, setSelectedPlaylistIds] = useState(new Set())
  const [expandedFolders, setExpandedFolders] = useState(new Set())
  const fileInputRef = useRef(null)
  const probeSeqRef = useRef(0)
  const lastAnalyzedUrlRef = useRef('')
  const pendingImmediateAnalyzeRef = useRef(false)

  const isLikelyHttpUrl = (val) =>
    /^https?:\/\/(?:localhost|[^\s/.]+\.[^\s/]+)/i.test((val || '').trim())

  const runAutoAnalyze = async (targetUrl) => {
    const trimmed = (targetUrl || '').trim()
    if (!trimmed) return
    const seq = ++probeSeqRef.current
    lastAnalyzedUrlRef.current = trimmed
    setError('')
    setProbing(true)
    setProbe(null)
    try {
      const result = await onProbe(trimmed)
      if (probeSeqRef.current !== seq) return
      setProbe(result)
      setCustomFilename(
        result.kind === 'direct'
          ? result.filename || result.title || ''
          : result.title || result.filename || ''
      )
      setMp3Bitrate(defaultMp3Bitrate || '320')
      setTurboThreads(defaultTurboThreads || 16)
      setTrimStart('')
      setTrimEnd('')
      setDownloadSubtitles(false)
      setSaveThumbnail(false)

      if (result.is_playlist && result.playlist_entries?.length) {
        setSelectedPlaylistIds(
          new Set(result.playlist_entries.map((entry) => entry.id))
        )
        setExpandedFolders(
          new Set(result.playlist_entries.map((entry) => entry.folder_path || 'Files'))
        )
      } else {
        setSelectedPlaylistIds(new Set())
        setExpandedFolders(new Set())
      }

      if (result.kind === 'direct') {
        setMode('direct')
        setSelectedFormatId('')
      } else {
        setMode('video')
        setSelectedFormatId(
          result.formats?.[0]?.format_id || 'bestvideo+bestaudio/best'
        )
      }
    } catch (err) {
      if (probeSeqRef.current !== seq) return
      setError(err.message || 'Could not detect media at that link')
    } finally {
      if (probeSeqRef.current === seq) {
        setProbing(false)
      }
    }
  }

  useEffect(() => {
    if (composerTab !== 'single') return
    const trimmed = url.trim()
    if (!trimmed) {
      probeSeqRef.current += 1
      lastAnalyzedUrlRef.current = ''
      setProbing(false)
      setProbe(null)
      return
    }
    if (!isLikelyHttpUrl(trimmed)) return
    if (trimmed === lastAnalyzedUrlRef.current) return

    const immediate = pendingImmediateAnalyzeRef.current
    pendingImmediateAnalyzeRef.current = false
    const timer = setTimeout(() => {
      runAutoAnalyze(trimmed)
    }, immediate ? 15 : 420)
    return () => clearTimeout(timer)
  }, [url, composerTab])

  const handlePaste = async () => {
    try {
      const text = await navigator.clipboard.readText()
      if (text) {
        const clean = text.trim()
        if (composerTab === 'batch') {
          setBatchText((prev) => (prev ? `${prev}\n${clean}` : clean))
        } else if (composerTab === 'scan') {
          setScanUrl(clean)
        } else {
          lastAnalyzedUrlRef.current = ''
          pendingImmediateAnalyzeRef.current = true
          setUrl(clean)
        }
        setError('')
      }
    } catch {
      setError('Clipboard access blocked — paste manually with Ctrl+V')
    }
  }

  const handleAnalyze = async (e) => {
    e?.preventDefault()
    const trimmed = url.trim()
    if (!trimmed) {
      setError('Paste a video, audio, or file link first')
      return
    }
    if (probe && !probing) {
      await handleQuickStart()
    } else {
      lastAnalyzedUrlRef.current = ''
      await runAutoAnalyze(trimmed)
    }
  }

  const handleInstantDownload = async () => {
    const trimmed = url.trim()
    if (!trimmed) {
      setError('Paste a video, audio, or file link first')
      return
    }
    setError('')
    setStarting(true)
    try {
      await onStartDownload({
        url: trimmed,
        mode: 'video',
        mp3_bitrate: defaultMp3Bitrate || '320',
        turbo_threads: defaultTurboThreads || 16,
      })
      setUrl('')
      setProbe(null)
    } catch (err) {
      setError(err.message || 'Failed to start download')
    } finally {
      setStarting(false)
    }
  }

  const handleStreamNow = async (overridePayload = null) => {
    const targetUrl = overridePayload?.url || url.trim()
    if (!targetUrl) {
      setError('Paste a video or music link first')
      return
    }
    if (!onStreamInline) return
    setError('')
    setStreaming(true)
    try {
      await onStreamInline({
        url: targetUrl,
        audioOnly: overridePayload?.audioOnly ?? (mode === 'audio_mp3'),
        targetUrl: overridePayload?.directTarget || null,
        title: overridePayload?.title || null,
        requestHeaders: overridePayload?.requestHeaders || null,
      })
    } catch (err) {
      setError(err.message || 'Could not start inline stream')
    } finally {
      setStreaming(false)
    }
  }

  const handleQuickStart = async () => {
    if (!probe) return
    setStarting(true)
    setError('')
    try {
      // Playlist batch queue
      if (probe.is_playlist && probe.playlist_entries?.length) {
        const chosenEntries = probe.playlist_entries.filter((entry) =>
          selectedPlaylistIds.has(entry.id)
        )
        if (chosenEntries.length === 0) {
          setError('Select at least one playlist item')
          setStarting(false)
          return
        }
        const selectedFmt = probe.formats?.find(
          (f) => f.format_id === selectedFormatId
        )
        for (const entry of chosenEntries) {
          const entryIsDirect = Boolean(entry.is_direct) || (probe.kind === 'direct' && !['hubcloud', 'hubdrive', '4khdhub', 'gdflix', 'filepress', 'vcloud', 'fastdl', 'vidbox'].includes((probe.extractor || '').toLowerCase()) && entry.is_direct !== false)
          const entryMode = mode === 'audio_mp3' ? 'audio_mp3' : entryIsDirect ? 'direct' : 'video'
          await onStartDownload({
            url: entry.url,
            source_url: probe.source_url,
            request_headers:
              entry.request_headers && Object.keys(entry.request_headers).length
                ? entry.request_headers
                : probe.request_headers || {},
            mode: entryMode,
            kind: entryIsDirect ? 'direct' : 'media',
            format_id: entryMode === 'video' ? selectedFormatId : undefined,
            quality_label:
              entryMode === 'audio_mp3'
                ? `MP3 ${mp3Bitrate}k`
                : entryIsDirect
                  ? 'Direct File'
                  : selectedFmt?.resolution || 'Best',
            mp3_bitrate: mp3Bitrate,
            title: entry.title,
            filename:
              entryMode === 'audio_mp3'
                ? `${entry.title.replace(/\.[^.]+$/, '')}.mp3`
                : entryIsDirect
                  ? entry.title
                  : `${entry.title.replace(/\.(mp4|mkv|webm)$/i, '')}.mp4`,
            thumbnail: entry.thumbnail || probe.thumbnail,
            total_bytes: entry.filesize || undefined,
            extractor: entryIsDirect ? probe.extractor : 'auto',
            download_subtitles: entryMode === 'video' && downloadSubtitles,
            save_thumbnail: saveThumbnail,
            turbo_threads: entryIsDirect ? turboThreads : 1,
            stream_meta: entry.stream_meta && Object.keys(entry.stream_meta).length ? entry.stream_meta : probe.stream_meta || {},
          })
        }
        setUrl('')
        setProbe(null)
        return
      }

      const selectedFmt = probe.formats?.find(
        (f) => f.format_id === selectedFormatId
      )
      const ext =
        mode === 'audio_mp3'
          ? '.mp3'
          : probe.kind === 'direct'
            ? probe.filename.match(/\.[^.]+$/)?.[0] || ''
            : '.mp4'

      let cleanName = (customFilename || probe.filename || 'download').trim()
      if (ext && !cleanName.toLowerCase().endsWith(ext.toLowerCase())) {
        cleanName = cleanName.replace(/\.[^.]+$/, '') + ext
      }

      await onStartDownload({
        url: probe.url,
        source_url: probe.source_url,
        request_headers: probe.request_headers,
        mode,
        kind: probe.kind,
        format_id: mode === 'video' ? selectedFormatId : undefined,
        quality_label:
          mode === 'audio_mp3'
            ? `MP3 ${mp3Bitrate}k`
            : mode === 'video'
              ? selectedFmt?.resolution || 'Best'
              : turboThreads > 1 && probe.supports_resume
                ? `Turbo ${turboThreads}x`
                : 'Direct File',
        mp3_bitrate: mp3Bitrate,
        filename: cleanName,
        title: customFilename.trim() || probe.title,
        thumbnail: probe.thumbnail,
        extractor: probe.extractor,
        total_bytes:
          mode === 'video'
            ? selectedFmt?.filesize || probe.filesize
            : mode === 'direct'
              ? probe.filesize
              : undefined,
        supports_resume: probe.supports_resume,
        trim_start: trimStart.trim() || undefined,
        trim_end: trimEnd.trim() || undefined,
        download_subtitles: mode === 'video' && downloadSubtitles,
        save_thumbnail: saveThumbnail,
        turbo_threads: probe.kind === 'direct' ? turboThreads : 1,
        stream_meta: probe.stream_meta || {},
      })

      setUrl('')
      setProbe(null)
    } catch (err) {
      setError(err.message || 'Failed to start download')
    } finally {
      setStarting(false)
    }
  }

  const handleBatchSubmit = async (e) => {
    e.preventDefault()
    const urls = batchText
      .split(/\r?\n/)
      .map((s) => s.trim())
      .filter((s) => s && !s.startsWith('#'))
    if (urls.length === 0) {
      setError('Paste one or more URLs (one per line) or upload a .txt file')
      return
    }
    setStarting(true)
    setError('')
    try {
      await onStartBatch({
        urls,
        mode: batchMode,
        mp3_bitrate: defaultMp3Bitrate || '320',
      })
      setBatchText('')
      setComposerTab('single')
    } catch (err) {
      setError(err.message || 'Batch import failed')
    } finally {
      setStarting(false)
    }
  }

  const handleTxtUpload = async (e) => {
    const file = e.target.files?.[0]
    if (!file) return
    const text = await file.text()
    setBatchText((prev) => (prev ? `${prev}\n${text}` : text))
    e.target.value = ''
  }

  const togglePlaylistItem = (id) => {
    setSelectedPlaylistIds((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const handleScanSiteSubmit = async (e) => {
    e?.preventDefault()
    const trimmed = scanUrl.trim()
    if (!trimmed) {
      setError('Paste a website URL to scan for videos')
      return
    }
    setError('')
    setScanning(true)
    setScanResult(null)
    try {
      const res = await onScanSite(trimmed, deepScan, maxScanPages)
      setScanResult(res)
      setScanFilter('')
      if (!res.videos?.length) {
        setError('No downloadable videos were detected on that website')
      }
    } catch (err) {
      setError(err.message || 'Could not scan website')
    } finally {
      setScanning(false)
    }
  }

  const removeScannedVideo = (id) => {
    setScanResult((prev) =>
      prev
        ? { ...prev, videos: prev.videos.filter((v) => v.id !== id) }
        : prev
    )
  }

  const handleDownloadScanned = async () => {
    const videos = scanResult?.videos || []
    if (videos.length === 0) return
    setStarting(true)
    setError('')
    try {
      for (const vid of videos) {
        const isMp3 = scanMode === 'audio_mp3'
        await onStartDownload({
          url: vid.url,
          source_url: vid.source_page || vid.url,
          request_headers: vid.request_headers || {},
          mode: isMp3 ? 'audio_mp3' : vid.kind === 'direct' ? 'direct' : 'video',
          kind: vid.kind,
          quality_label: isMp3
            ? `MP3 ${defaultMp3Bitrate || '320'}k`
            : vid.ext || 'VIDEO',
          mp3_bitrate: defaultMp3Bitrate || '320',
          title: vid.title,
          filename: isMp3
            ? `${vid.title}.mp3`
            : vid.filename || `${vid.title}.mp4`,
          thumbnail: vid.thumbnail,
          extractor: new URL(vid.source_page || vid.url).hostname,
          total_bytes: isMp3 ? undefined : vid.filesize,
          supports_resume: true,
          turbo_threads: vid.kind === 'direct' ? defaultTurboThreads || 4 : 1,
          fallback_urls: vid.fallback_urls || [],
        })
      }
      setScanResult(null)
      setScanUrl('')
    } catch (err) {
      setError(err.message || 'Failed to queue scanned videos')
    } finally {
      setStarting(false)
    }
  }

  const selectedFmtObj = probe?.formats?.find(
    (f) => f.format_id === selectedFormatId
  )
  const previewSize =
    mode === 'video'
      ? selectedFmtObj?.filesize || probe?.filesize
      : mode === 'direct'
        ? probe?.filesize
        : null

  return (
    <div className="w-full space-y-3">
      {/* Mode Pills: Single Link vs Batch Import */}
      <div className="flex justify-center">
        <div
          className="glass-card inline-flex items-center p-1 rounded-xl gap-1"
          style={{ background: 'var(--bg-elevated)' }}
        >
          {[
            { id: 'single', label: 'Single Link / Playlist', icon: Link2 },
            { id: 'batch', label: 'Batch Multi-Link', icon: Layers },
            ...(siteScannerEnabled
              ? [{ id: 'scan', label: 'Scan Site Videos', badge: 'BETA', icon: Radar }]
              : []),
          ].map((tab) => {
            const Icon = tab.icon
            const active = composerTab === tab.id
            return (
              <button
                key={tab.id}
                type="button"
                onClick={() => {
                  setComposerTab(tab.id)
                  setError('')
                }}
                className="relative px-3.5 py-1.5 rounded-lg text-xs font-semibold flex items-center gap-1.5 cursor-pointer transition-colors"
                style={{ color: active ? '#fff' : 'var(--text-secondary)' }}
              >
                {active && (
                  <motion.span
                    layoutId="composer-tab-pill"
                    className="absolute inset-0 rounded-lg prism-gradient-bg shadow"
                    transition={{ type: 'spring', stiffness: 420, damping: 30 }}
                  />
                )}
                <Icon className="h-3.5 w-3.5 relative z-10" />
                <span className="relative z-10">{tab.label}</span>
                {tab.badge && (
                  <span
                    className="relative z-10 ml-0.5 rounded px-1 py-[1px] text-[9px] font-bold tracking-wider uppercase border"
                    style={{
                      background: active ? 'rgba(255,255,255,0.2)' : 'rgba(245,158,11,0.16)',
                      borderColor: active ? 'rgba(255,255,255,0.35)' : 'rgba(245,158,11,0.45)',
                      color: active ? '#fff' : 'var(--warning)',
                    }}
                  >
                    {tab.badge}
                  </span>
                )}
              </button>
            )
          })}
        </div>
      </div>

      {composerTab === 'single' ? (
        <form onSubmit={handleAnalyze} className="relative">
          <motion.div
            animate={{
              opacity: focused || probing ? 0.9 : 0.35,
              scale: focused || probing ? 1.005 : 1,
            }}
            transition={{ duration: 0.3 }}
            className="absolute -inset-[1.5px] rounded-2xl prism-gradient-bg blur-[6px] pointer-events-none"
          />

          <div
            className="relative glass-panel rounded-2xl p-2 flex flex-col sm:flex-row items-stretch sm:items-center gap-2"
            style={{
              background: 'var(--bg-input)',
              borderColor: focused
                ? 'var(--border-strong)'
                : 'var(--border-subtle)',
            }}
          >
            <div className="flex items-center flex-1 min-w-0 px-2.5 gap-3">
              <motion.div
                animate={probing ? { rotate: 360 } : { rotate: 0 }}
                transition={
                  probing
                    ? { repeat: Infinity, duration: 1.4, ease: 'linear' }
                    : { duration: 0.25 }
                }
                className="shrink-0"
                style={{ color: 'var(--accent-2)' }}
              >
                {probing ? (
                  <Loader2 className="h-5 w-5" />
                ) : (
                  <Link2 className="h-5 w-5" />
                )}
              </motion.div>

              <input
                type="text"
                value={url}
                onFocus={() => setFocused(true)}
                onBlur={() => setFocused(false)}
                onPaste={() => {
                  lastAnalyzedUrlRef.current = ''
                  pendingImmediateAnalyzeRef.current = true
                }}
                onChange={(e) => {
                  setUrl(e.target.value)
                  if (error) setError('')
                }}
                placeholder="Paste any link — auto-detects video, playlist, audio, or file..."
                className="w-full bg-transparent py-2.5 text-sm sm:text-base outline-none placeholder:opacity-50"
                style={{ color: 'var(--text-primary)' }}
              />

              {url && (
                <motion.button
                  type="button"
                  initial={{ opacity: 0, scale: 0.8 }}
                  animate={{ opacity: 1, scale: 1 }}
                  onClick={() => {
                    probeSeqRef.current += 1
                    lastAnalyzedUrlRef.current = ''
                    setUrl('')
                    setProbe(null)
                    setProbing(false)
                    setError('')
                  }}
                  className="p-1.5 rounded-lg hover:bg-white/10 transition-colors cursor-pointer"
                  style={{ color: 'var(--text-muted)' }}
                  title="Clear"
                >
                  <X className="h-4 w-4" />
                </motion.button>
              )}
            </div>

            <div className="flex items-center gap-2 shrink-0">
              <motion.button
                type="button"
                whileHover={{ scale: 1.03 }}
                whileTap={{ scale: 0.96 }}
                onClick={handlePaste}
                className="glass-card flex items-center gap-1.5 rounded-xl px-3.5 py-2.5 text-xs sm:text-sm font-medium cursor-pointer"
                style={{ color: 'var(--text-secondary)' }}
              >
                <ClipboardPaste className="h-4 w-4" />
                <span>Paste</span>
              </motion.button>

              <motion.button
                type="button"
                disabled={starting || streaming}
                whileHover={{ scale: 1.02 }}
                whileTap={{ scale: 0.97 }}
                onClick={() => handleStreamNow()}
                className="glass-card flex items-center justify-center gap-2 rounded-xl px-4 py-2.5 text-sm font-semibold cursor-pointer disabled:opacity-60 border"
                style={{ color: 'var(--accent-1)', borderColor: 'var(--border-strong)' }}
                title="Watch or listen immediately without downloading"
              >
                {streaming ? (
                  <>
                    <Loader2 className="h-4 w-4 animate-spin" />
                    <span>Loading...</span>
                  </>
                ) : (
                  <>
                    <Play className="h-4 w-4" />
                    <span>Stream</span>
                  </>
                )}
              </motion.button>

              <motion.button
                type="button"
                disabled={starting || streaming}
                whileHover={{ scale: 1.02 }}
                whileTap={{ scale: 0.97 }}
                onClick={handleInstantDownload}
                className="prism-gradient-bg flex items-center justify-center gap-2 rounded-xl px-5 py-2.5 text-sm font-semibold text-white shadow-lg cursor-pointer disabled:opacity-60"
                style={{ boxShadow: 'var(--glow-shadow)' }}
                title="Start downloading immediately at full speed"
              >
                {starting ? (
                  <>
                    <Loader2 className="h-4 w-4 animate-spin" />
                    <span>Starting...</span>
                  </>
                ) : (
                  <>
                    <Download className="h-4 w-4" />
                    <span>Download Now</span>
                  </>
                )}
              </motion.button>
            </div>
          </div>
          {probing && (
            <div
              className="mt-2 flex items-center gap-2 px-3 py-1.5 text-xs font-medium"
              style={{ color: 'var(--accent-1)' }}
            >
              <Loader2 className="h-3.5 w-3.5 animate-spin" />
              <span>Auto-detecting formats &amp; file details...</span>
            </div>
          )}
        </form>
      ) : composerTab === 'batch' ? (
        /* Batch Multi-Link Import Panel */
        <motion.form
          initial={{ opacity: 0, y: 8 }}
          animate={{ opacity: 1, y: 0 }}
          onSubmit={handleBatchSubmit}
          className="glass-panel rounded-2xl p-4 space-y-3"
        >
          <textarea
            rows={4}
            value={batchText}
            onChange={(e) => setBatchText(e.target.value)}
            placeholder="Paste multiple links (one per line)&#10;https://youtube.com/watch?v=...&#10;https://example.com/archive.zip"
            className="w-full rounded-xl p-3 text-sm outline-none border font-mono-num resize-y"
            style={{
              background: 'var(--bg-input)',
              borderColor: 'var(--border-subtle)',
              color: 'var(--text-primary)',
            }}
          />
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-2">
              <input
                ref={fileInputRef}
                type="file"
                accept=".txt"
                className="hidden"
                onChange={handleTxtUpload}
              />
              <button
                type="button"
                onClick={() => fileInputRef.current?.click()}
                className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                style={{ color: 'var(--text-secondary)' }}
              >
                <Upload className="h-3.5 w-3.5" />
                <span>Import .txt</span>
              </button>
              <button
                type="button"
                onClick={handlePaste}
                className="glass-card rounded-xl px-3 py-2 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                style={{ color: 'var(--text-secondary)' }}
              >
                <ClipboardPaste className="h-3.5 w-3.5" />
                <span>Paste</span>
              </button>

              <div className="flex items-center gap-1 ml-1">
                {[
                  { id: 'video', label: 'Video / Auto' },
                  { id: 'audio_mp3', label: 'All as MP3' },
                ].map((m) => (
                  <button
                    key={m.id}
                    type="button"
                    onClick={() => setBatchMode(m.id)}
                    className="rounded-lg px-2.5 py-1.5 text-xs font-semibold border cursor-pointer"
                    style={{
                      background:
                        batchMode === m.id
                          ? 'var(--bg-card-hover)'
                          : 'var(--bar-track)',
                      borderColor:
                        batchMode === m.id
                          ? 'var(--accent-2)'
                          : 'var(--border-subtle)',
                      color:
                        batchMode === m.id
                          ? 'var(--text-primary)'
                          : 'var(--text-secondary)',
                    }}
                  >
                    {m.label}
                  </button>
                ))}
              </div>
            </div>

            <motion.button
              type="submit"
              disabled={starting}
              whileTap={{ scale: 0.96 }}
              className="prism-gradient-bg rounded-xl px-5 py-2.5 text-sm font-semibold text-white flex items-center gap-2 shadow-lg cursor-pointer disabled:opacity-60"
            >
              {starting ? (
                <Loader2 className="h-4 w-4 animate-spin" />
              ) : (
                <Download className="h-4 w-4" />
              )}
              <span>Queue All Links</span>
            </motion.button>
          </div>
        </motion.form>
      ) : (
        /* Site Video Scanner Panel (enabled only via Settings toggle) */
        <div className="space-y-4">
          <form onSubmit={handleScanSiteSubmit} className="relative">
            <div
              className="relative glass-panel rounded-2xl p-2 flex flex-col sm:flex-row items-stretch sm:items-center gap-2"
              style={{
                background: 'var(--bg-input)',
                borderColor: 'var(--border-strong)',
              }}
            >
              <div className="flex items-center flex-1 min-w-0 px-2.5 gap-3">
                <Radar
                  className={`h-5 w-5 shrink-0 ${scanning ? 'animate-spin' : ''}`}
                  style={{ color: 'var(--accent-1)' }}
                />
                <input
                  type="text"
                  value={scanUrl}
                  onChange={(e) => {
                    setScanUrl(e.target.value)
                    if (error) setError('')
                  }}
                  placeholder="Paste any website URL to scan & list all videos on the site..."
                  className="w-full bg-transparent py-2.5 text-sm sm:text-base outline-none placeholder:opacity-50"
                  style={{ color: 'var(--text-primary)' }}
                />
                {scanUrl && (
                  <button
                    type="button"
                    onClick={() => {
                      setScanUrl('')
                      setScanResult(null)
                    }}
                    className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                    style={{ color: 'var(--text-muted)' }}
                  >
                    <X className="h-4 w-4" />
                  </button>
                )}
              </div>

              <div className="flex items-center gap-2 shrink-0">
                <select
                  value={deepScan ? maxScanPages : 1}
                  onChange={(e) => {
                    const val = Number(e.target.value)
                    if (val === 1) {
                      setDeepScan(false)
                      setMaxScanPages(1)
                    } else {
                      setDeepScan(true)
                      setMaxScanPages(val)
                    }
                  }}
                  className="glass-card rounded-xl px-2.5 py-2.5 text-xs font-semibold cursor-pointer border outline-none"
                  style={{
                    background: 'var(--bg-card)',
                    borderColor: deepScan
                      ? 'var(--accent-2)'
                      : 'var(--border-subtle)',
                    color: 'var(--text-primary)',
                  }}
                  title="Choose how many pages/pagination links to crawl"
                >
                  <option value={1}>This Page Only</option>
                  <option value={25}>Up to 25 Pages</option>
                  <option value={75}>Up to 75 Pages</option>
                  <option value={200}>Deep (200 Pages)</option>
                  <option value={0}>Whole Site (Full Crawl)</option>
                </select>

                <button
                  type="button"
                  onClick={handlePaste}
                  className="glass-card flex items-center gap-1.5 rounded-xl px-3 py-2.5 text-xs font-medium cursor-pointer"
                  style={{ color: 'var(--text-secondary)' }}
                >
                  <ClipboardPaste className="h-4 w-4" />
                  <span>Paste</span>
                </button>

                <motion.button
                  type="submit"
                  disabled={scanning}
                  whileTap={{ scale: 0.97 }}
                  className="prism-gradient-bg flex items-center justify-center gap-2 rounded-xl px-5 py-2.5 text-sm font-semibold text-white shadow-lg cursor-pointer disabled:opacity-60"
                >
                  {scanning ? (
                    <>
                      <Loader2 className="h-4 w-4 animate-spin" />
                      <span>Scanning...</span>
                    </>
                  ) : (
                    <>
                      <Radar className="h-4 w-4" />
                      <span>Scan Website</span>
                    </>
                  )}
                </motion.button>
              </div>
            </div>
          </form>

          {/* Live Scan Progress Bar + Stop Early */}
          <AnimatePresence>
            {scanning && (
              <motion.div
                initial={{ opacity: 0, y: -4 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, y: -4 }}
                className="glass-card rounded-xl px-4 py-2.5 flex flex-wrap items-center justify-between gap-3 text-xs"
              >
                <div className="flex items-center gap-2.5 font-mono-num">
                  <Loader2
                    className="h-4 w-4 animate-spin shrink-0"
                    style={{ color: 'var(--accent-2)' }}
                  />
                  <span style={{ color: 'var(--text-primary)' }}>
                    Scanned <strong>{scanProgress?.pages_scanned ?? 0}</strong> pages · Found{' '}
                    <strong style={{ color: 'var(--accent-2)' }}>
                      {scanProgress?.videos_found ?? 0}
                    </strong>{' '}
                    videos
                  </span>
                </div>
                {onStopScanSite && (
                  <button
                    type="button"
                    onClick={onStopScanSite}
                    className="rounded-lg px-3 py-1 font-semibold border cursor-pointer"
                    style={{
                      background: 'rgba(245, 158, 11, 0.14)',
                      borderColor: 'var(--warning)',
                      color: 'var(--warning)',
                    }}
                  >
                    Stop &amp; Show Found
                  </button>
                )}
              </motion.div>
            )}
          </AnimatePresence>

          {/* Scanned Videos Review & Removal List */}
          <AnimatePresence>
            {scanResult && scanResult.videos?.length > 0 && (
              <motion.div
                initial={{ opacity: 0, y: 10 }}
                animate={{ opacity: 1, y: 0 }}
                exit={{ opacity: 0, y: -8 }}
                className="glass-panel rounded-2xl p-4 sm:p-5 space-y-4"
                style={{ borderColor: 'var(--border-strong)' }}
              >
                <div className="flex flex-wrap items-center justify-between gap-3">
                  <div>
                    <h3
                      className="text-base font-display font-bold"
                      style={{ color: 'var(--text-primary)' }}
                    >
                      Found {scanResult.videos.length} video
                      {scanResult.videos.length === 1 ? '' : 's'} (scanned{' '}
                      {scanResult.pages_scanned} page
                      {scanResult.pages_scanned === 1 ? '' : 's'})
                    </h3>
                    <p className="text-xs" style={{ color: 'var(--text-muted)' }}>
                      Remove any videos you don&apos;t want, then download the rest
                    </p>
                  </div>

                  <div className="flex flex-wrap items-center gap-2">
                    <input
                      type="text"
                      value={scanFilter}
                      onChange={(e) => setScanFilter(e.target.value)}
                      placeholder="Filter found videos..."
                      className="rounded-xl px-3 py-1.5 text-xs border outline-none"
                      style={{
                        background: 'var(--bg-input)',
                        borderColor: 'var(--border-subtle)',
                        color: 'var(--text-primary)',
                      }}
                    />

                    {[
                      { id: 'video', label: 'Video' },
                      { id: 'audio_mp3', label: 'Extract MP3' },
                    ].map((m) => (
                      <button
                        key={m.id}
                        type="button"
                        onClick={() => setScanMode(m.id)}
                        className="rounded-lg px-2.5 py-1.5 text-xs font-semibold border cursor-pointer"
                        style={{
                          background:
                            scanMode === m.id
                              ? 'var(--bg-card-hover)'
                              : 'var(--bar-track)',
                          borderColor:
                            scanMode === m.id
                              ? 'var(--accent-2)'
                              : 'var(--border-subtle)',
                          color:
                            scanMode === m.id
                              ? 'var(--text-primary)'
                              : 'var(--text-secondary)',
                        }}
                      >
                        {m.label}
                      </button>
                    ))}
                  </div>
                </div>

                <div className="max-h-72 overflow-y-auto space-y-2 pr-1">
                  <AnimatePresence>
                    {scanResult.videos
                      .filter((v) =>
                        scanFilter.trim()
                          ? `${v.title} ${v.url} ${v.ext}`
                              .toLowerCase()
                              .includes(scanFilter.trim().toLowerCase())
                          : true
                      )
                      .map((vid, idx) => (
                        <motion.div
                          key={vid.id}
                          layout
                          initial={{ opacity: 0, y: 6 }}
                          animate={{ opacity: 1, y: 0 }}
                          exit={{ opacity: 0, x: 24, height: 0 }}
                          className="glass-card rounded-xl px-3 py-2.5 flex items-center justify-between gap-3"
                        >
                          <div className="flex items-center gap-3 min-w-0 flex-1">
                            <span
                              className="text-xs font-mono-num w-6 shrink-0"
                              style={{ color: 'var(--text-muted)' }}
                            >
                              {idx + 1}.
                            </span>
                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-2">
                                <span
                                  className="text-sm font-medium truncate"
                                  style={{ color: 'var(--text-primary)' }}
                                  title={vid.title}
                                >
                                  {vid.title}
                                </span>
                                <span
                                  className="rounded px-1.5 py-0.5 text-[10px] font-bold shrink-0"
                                  style={{
                                    background: 'var(--bar-track)',
                                    color: 'var(--accent-2)',
                                  }}
                                >
                                  {vid.ext}
                                </span>
                                {vid.filesize && (
                                  <span
                                    className="text-[11px] font-mono-num shrink-0"
                                    style={{ color: 'var(--text-secondary)' }}
                                  >
                                    {formatBytes(vid.filesize)}
                                  </span>
                                )}
                              </div>
                              <p
                                className="text-[11px] truncate font-mono-num opacity-70"
                                style={{ color: 'var(--text-muted)' }}
                                title={vid.url}
                              >
                                {vid.url}
                              </p>
                            </div>
                          </div>

                          <motion.button
                            type="button"
                            whileHover={{ scale: 1.08 }}
                            whileTap={{ scale: 0.92 }}
                            onClick={() => removeScannedVideo(vid.id)}
                            className="glass-card h-8 px-2.5 rounded-lg flex items-center gap-1 text-xs cursor-pointer shrink-0"
                            style={{ color: 'var(--danger)' }}
                            title="Remove video from list"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                            <span className="hidden sm:inline">Remove</span>
                          </motion.button>
                        </motion.div>
                      ))}
                  </AnimatePresence>
                </div>

                <div className="flex items-center justify-between pt-1">
                  <button
                    type="button"
                    onClick={() => setScanResult(null)}
                    className="glass-card rounded-xl px-4 py-2 text-xs font-medium cursor-pointer"
                    style={{ color: 'var(--text-secondary)' }}
                  >
                    Discard List
                  </button>

                  <motion.button
                    type="button"
                    disabled={starting || scanResult.videos.length === 0}
                    whileTap={{ scale: 0.96 }}
                    onClick={handleDownloadScanned}
                    className="prism-gradient-bg rounded-xl px-5 py-2.5 text-sm font-semibold text-white flex items-center gap-2 shadow-lg cursor-pointer disabled:opacity-60"
                  >
                    {starting ? (
                      <Loader2 className="h-4 w-4 animate-spin" />
                    ) : (
                      <Download className="h-4 w-4" />
                    )}
                    <span>
                      Download {scanResult.videos.length} Video
                      {scanResult.videos.length === 1 ? '' : 's'}
                    </span>
                  </motion.button>
                </div>
              </motion.div>
            )}
          </AnimatePresence>
        </div>
      )}

      {/* Error Banner */}
      <AnimatePresence>
        {error && (
          <motion.div
            initial={{ opacity: 0, y: -6 }}
            animate={{ opacity: 1, y: 0 }}
            exit={{ opacity: 0, y: -6 }}
            className="rounded-xl px-4 py-2.5 text-sm flex items-center justify-between border"
            style={{
              background: 'rgba(244, 63, 94, 0.12)',
              borderColor: 'rgba(244, 63, 94, 0.35)',
              color: '#fda4af',
            }}
          >
            <span>{error}</span>
            <button
              onClick={() => setError('')}
              className="p-1 hover:opacity-80 cursor-pointer"
            >
              <X className="h-4 w-4" />
            </button>
          </motion.div>
        )}
      </AnimatePresence>

      {/* Animated Probe Preview Card */}
      <AnimatePresence>
        {probe && (
          <motion.div
            initial={{ opacity: 0, y: 14, scale: 0.98 }}
            animate={{ opacity: 1, y: 0, scale: 1 }}
            exit={{ opacity: 0, y: -10, scale: 0.98 }}
            transition={{ type: 'spring', stiffness: 360, damping: 28 }}
            className="glass-panel rounded-2xl p-4 sm:p-5 shadow-2xl space-y-4"
            style={{ borderColor: 'var(--border-strong)' }}
          >
            {/* Duplicate Guard Notice */}
            {probe.duplicate_job_id && (
              <div
                className="rounded-xl px-3.5 py-2 text-xs flex items-center justify-between gap-2 border"
                style={{
                  background: 'rgba(245, 158, 11, 0.12)',
                  borderColor: 'rgba(245, 158, 11, 0.35)',
                  color: 'var(--warning)',
                }}
              >
                <span className="flex items-center gap-2">
                  <AlertTriangle className="h-4 w-4 shrink-0" />
                  This link is already in your downloads list.
                </span>
                {onHighlightJob && (
                  <button
                    type="button"
                    onClick={() => onHighlightJob(probe.duplicate_job_id)}
                    className="underline font-semibold cursor-pointer"
                  >
                    Jump to item
                  </button>
                )}
              </div>
            )}

            <div className="flex flex-col md:flex-row gap-5">
              {/* Thumbnail / File Card */}
              <div className="relative w-full md:w-52 h-32 rounded-xl overflow-hidden shrink-0 border border-white/10 flex items-center justify-center bg-black/30">
                {probe.thumbnail ? (
                  <img
                    src={probe.thumbnail}
                    alt={probe.title}
                    className="h-full w-full object-cover"
                  />
                ) : (
                  <div className="flex flex-col items-center gap-2">
                    <div className="h-12 w-12 rounded-2xl prism-gradient-bg flex items-center justify-center text-white shadow-lg">
                      <FileArchive className="h-6 w-6" />
                    </div>
                    <span
                      className="text-xs font-mono-num uppercase tracking-wider"
                      style={{ color: 'var(--text-secondary)' }}
                    >
                      {probe.content_type || 'Direct File'}
                    </span>
                  </div>
                )}

                {probe.duration && !probe.is_playlist && (
                  <span className="absolute bottom-2 right-2 rounded-md bg-black/75 px-2 py-0.5 text-xs font-mono-num text-white backdrop-blur-sm flex items-center gap-1">
                    <Clock className="h-3 w-3" />
                    {formatDuration(probe.duration)}
                  </span>
                )}
                {probe.is_playlist && (
                  <span className="absolute bottom-2 right-2 rounded-md bg-black/75 px-2 py-0.5 text-xs font-semibold text-white backdrop-blur-sm flex items-center gap-1">
                    <ListMusic className="h-3 w-3" />
                    {probe.playlist_entries?.length || probe.playlist_count} items
                  </span>
                )}
              </div>

              {/* Metadata + Options */}
              <div className="flex-1 min-w-0 space-y-3.5">
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-2 mb-1.5">
                      <span
                        className="inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-xs font-semibold"
                        style={{
                          background: 'rgba(139, 92, 246, 0.16)',
                          color: 'var(--accent-2)',
                          border: '1px solid var(--border-strong)',
                        }}
                      >
                        <Sparkles className="h-3 w-3" />
                        {probe.extractor}
                      </span>

                      {previewSize && !probe.is_playlist && (
                        <span
                          className="inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-xs font-mono-num"
                          style={{
                            background: 'var(--bar-track)',
                            color: 'var(--text-secondary)',
                          }}
                        >
                          <HardDrive className="h-3 w-3" />
                          {formatBytes(previewSize)}
                        </span>
                      )}

                      {probe.supports_resume && (
                        <span
                          className="inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-xs"
                          style={{
                            background: 'rgba(16, 185, 129, 0.14)',
                            color: 'var(--success)',
                          }}
                        >
                          <ShieldCheck className="h-3 w-3" />
                          {probe.kind === 'direct' && previewSize >= 524288
                            ? 'Turbo Multi-Thread Ready'
                            : 'Pause/Resume Ready'}
                        </span>
                      )}
                    </div>

                    <input
                      type="text"
                      value={customFilename}
                      onChange={(e) => setCustomFilename(e.target.value)}
                      disabled={probe.is_playlist}
                      className="w-full bg-transparent text-base sm:text-lg font-display font-semibold outline-none border-b border-transparent focus:border-white/25 pb-0.5 transition-colors disabled:opacity-90"
                      style={{ color: 'var(--text-primary)' }}
                      title={probe.is_playlist ? probe.title : 'Click to rename file'}
                    />
                    {probe.uploader && (
                      <p
                        className="text-xs mt-0.5 truncate"
                        style={{ color: 'var(--text-muted)' }}
                      >
                        by {probe.uploader}
                      </p>
                    )}
                  </div>

                  <button
                    type="button"
                    onClick={() => setProbe(null)}
                    className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                    style={{ color: 'var(--text-muted)' }}
                  >
                    <X className="h-4 w-4" />
                  </button>
                </div>

                {/* Mode Switcher Tabs + Clip/Options Toggle */}
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-2">
                    {probe.kind === 'media' && (
                      <button
                        type="button"
                        onClick={() => setMode('video')}
                        className="relative flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold cursor-pointer transition-colors"
                        style={{
                          color:
                            mode === 'video' ? '#fff' : 'var(--text-secondary)',
                        }}
                      >
                        {mode === 'video' && (
                          <motion.span
                            layoutId="compose-mode-pill"
                            className="absolute inset-0 rounded-xl prism-gradient-bg"
                            transition={{
                              type: 'spring',
                              stiffness: 420,
                              damping: 30,
                            }}
                          />
                        )}
                        <Film className="h-3.5 w-3.5 relative z-10" />
                        <span className="relative z-10">Video (MP4)</span>
                      </button>
                    )}

                    {probe.kind === 'direct' && (
                      <button
                        type="button"
                        onClick={() => setMode('direct')}
                        className="relative flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold cursor-pointer transition-colors"
                        style={{
                          color:
                            mode === 'direct' ? '#fff' : 'var(--text-secondary)',
                        }}
                      >
                        {mode === 'direct' && (
                          <motion.span
                            layoutId="compose-mode-pill"
                            className="absolute inset-0 rounded-xl prism-gradient-bg"
                            transition={{
                              type: 'spring',
                              stiffness: 420,
                              damping: 30,
                            }}
                          />
                        )}
                        <FileArchive className="h-3.5 w-3.5 relative z-10" />
                        <span className="relative z-10">Original File</span>
                      </button>
                    )}

                    {probe.can_extract_mp3 && (
                      <button
                        type="button"
                        onClick={() => setMode('audio_mp3')}
                        className="relative flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold cursor-pointer transition-colors"
                        style={{
                          color:
                            mode === 'audio_mp3'
                              ? '#fff'
                              : 'var(--text-secondary)',
                        }}
                      >
                        {mode === 'audio_mp3' && (
                          <motion.span
                            layoutId="compose-mode-pill"
                            className="absolute inset-0 rounded-xl prism-gradient-bg"
                            transition={{
                              type: 'spring',
                              stiffness: 420,
                              damping: 30,
                            }}
                          />
                        )}
                        <Music className="h-3.5 w-3.5 relative z-10" />
                        <span className="relative z-10">Extract MP3</span>
                      </button>
                    )}
                  </div>

                  <button
                    type="button"
                    onClick={() => setShowAdvanced((v) => !v)}
                    className="glass-card rounded-xl px-3 py-1.5 text-xs font-medium flex items-center gap-1.5 cursor-pointer"
                    style={{
                      color: showAdvanced
                        ? 'var(--accent-2)'
                        : 'var(--text-secondary)',
                      borderColor: showAdvanced
                        ? 'var(--accent-2)'
                        : 'var(--border-subtle)',
                    }}
                  >
                    <Scissors className="h-3.5 w-3.5" />
                    <span>Clip, Subs & Turbo</span>
                  </button>
                </div>

                {/* Advanced Options: Trim, Subtitles, Cover Art, Turbo Threads */}
                <AnimatePresence>
                  {showAdvanced && (
                    <motion.div
                      initial={{ opacity: 0, height: 0 }}
                      animate={{ opacity: 1, height: 'auto' }}
                      exit={{ opacity: 0, height: 0 }}
                      className="overflow-hidden"
                    >
                      <div
                        className="rounded-xl p-3 border flex flex-wrap items-center gap-3 text-xs"
                        style={{
                          background: 'var(--bg-input)',
                          borderColor: 'var(--border-subtle)',
                        }}
                      >
                        {!probe.is_playlist && (probe.kind === 'media' || probe.can_extract_mp3) && (
                          <div className="flex items-center gap-1.5">
                            <Scissors
                              className="h-3.5 w-3.5"
                              style={{ color: 'var(--accent-2)' }}
                            />
                            <span style={{ color: 'var(--text-secondary)' }}>
                              Trim:
                            </span>
                            <input
                              type="text"
                              value={trimStart}
                              onChange={(e) => setTrimStart(e.target.value)}
                              placeholder="00:00"
                              className="w-16 rounded-lg px-2 py-1 border font-mono-num outline-none"
                              style={{
                                background: 'var(--bar-track)',
                                borderColor: 'var(--border-subtle)',
                                color: 'var(--text-primary)',
                              }}
                            />
                            <span>→</span>
                            <input
                              type="text"
                              value={trimEnd}
                              onChange={(e) => setTrimEnd(e.target.value)}
                              placeholder="end"
                              className="w-16 rounded-lg px-2 py-1 border font-mono-num outline-none"
                              style={{
                                background: 'var(--bar-track)',
                                borderColor: 'var(--border-subtle)',
                                color: 'var(--text-primary)',
                              }}
                            />
                          </div>
                        )}

                        {probe.kind === 'media' && mode === 'video' && (
                          <button
                            type="button"
                            onClick={() => setDownloadSubtitles((v) => !v)}
                            className="rounded-lg px-2.5 py-1.5 border flex items-center gap-1.5 cursor-pointer"
                            style={{
                              background: downloadSubtitles
                                ? 'rgba(6, 182, 212, 0.16)'
                                : 'var(--bar-track)',
                              borderColor: downloadSubtitles
                                ? 'var(--accent-2)'
                                : 'var(--border-subtle)',
                              color: downloadSubtitles
                                ? 'var(--text-primary)'
                                : 'var(--text-secondary)',
                            }}
                          >
                            <Captions className="h-3.5 w-3.5" />
                            <span>Embed Subtitles</span>
                          </button>
                        )}

                        {probe.kind === 'media' && (
                          <button
                            type="button"
                            onClick={() => setSaveThumbnail((v) => !v)}
                            className="rounded-lg px-2.5 py-1.5 border flex items-center gap-1.5 cursor-pointer"
                            style={{
                              background: saveThumbnail
                                ? 'rgba(139, 92, 246, 0.16)'
                                : 'var(--bar-track)',
                              borderColor: saveThumbnail
                                ? 'var(--accent-1)'
                                : 'var(--border-subtle)',
                              color: saveThumbnail
                                ? 'var(--text-primary)'
                                : 'var(--text-secondary)',
                            }}
                          >
                            <ImageIcon className="h-3.5 w-3.5" />
                            <span>Save Cover Art</span>
                          </button>
                        )}

                        {probe.kind === 'direct' && probe.supports_resume && (
                          <div className="flex items-center gap-1.5">
                            <Zap
                              className="h-3.5 w-3.5"
                              style={{ color: 'var(--warning)' }}
                            />
                            <span style={{ color: 'var(--text-secondary)' }}>
                              Turbo Threads:
                            </span>
                            {[1, 4, 8, 16].map((n) => (
                              <button
                                key={n}
                                type="button"
                                onClick={() => setTurboThreads(n)}
                                className="rounded-md px-2 py-1 border font-mono-num cursor-pointer"
                                style={{
                                  background:
                                    turboThreads === n
                                      ? 'var(--bg-card-hover)'
                                      : 'var(--bar-track)',
                                  borderColor:
                                    turboThreads === n
                                      ? 'var(--accent-2)'
                                      : 'var(--border-subtle)',
                                  color:
                                    turboThreads === n
                                      ? 'var(--text-primary)'
                                      : 'var(--text-secondary)',
                                }}
                              >
                                {n}x
                              </button>
                            ))}
                          </div>
                        )}
                      </div>
                    </motion.div>
                  )}
                </AnimatePresence>

                {/* Playlist / Folder / Streaming Server Picker */}
                {probe.is_playlist && probe.playlist_entries?.length > 0 && (() => {
                  const videoExtRe = /\.(mp4|mkv|webm|mov|avi|m4v|ts|3gp|flv)$/i
                  const playableExtRe = /\.(mp4|mkv|webm|mov|avi|m4v|ts|3gp|flv|mp3|m4a|aac|ogg|opus|flac|wav)$/i
                  const extLower = (probe.extractor || '').toLowerCase()
                  const isStreamServerList = extLower === 'vidbox'
                  const hasFolders = probe.playlist_entries.some((e) => Boolean(e.folder_path))
                  const isFileCollection =
                    !isStreamServerList &&
                    (hasFolders ||
                      probe.kind === 'direct' ||
                      [
                        'gofile', 'mediafire', 'mega', 'pixeldrain', 'hubcloud', 'hubdrive',
                        '4khdhub', 'gdflix', 'filepress', 'vcloud', 'fastdl', 'terabox',
                      ].includes(extLower))
                  const videoOnlyEntries = probe.playlist_entries.filter((e) =>
                    videoExtRe.test(e.title || '')
                  )
                  const showVideosBtn =
                    videoOnlyEntries.length > 0 &&
                    videoOnlyEntries.length < probe.playlist_entries.length
                  const groupedMap = new Map()
                  for (const entry of probe.playlist_entries) {
                    const key = entry.folder_path || 'Files'
                    if (!groupedMap.has(key)) groupedMap.set(key, [])
                    groupedMap.get(key).push(entry)
                  }
                  const groups = Array.from(groupedMap.entries()).sort((a, b) =>
                    (a[0] === 'Files' ? '' : a[0]).localeCompare(b[0] === 'Files' ? '' : b[0])
                  )
                  const headingLabel = isStreamServerList
                    ? 'Streaming Servers'
                    : isFileCollection
                      ? 'Files & Folders'
                      : 'Playlist Tracks'
                  let rowNum = 0

                  return (
                    <div
                      className="rounded-xl border p-3 space-y-2"
                      style={{
                        background: 'var(--bg-input)',
                        borderColor: 'var(--border-subtle)',
                      }}
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                        <span
                          className="font-semibold"
                          style={{ color: 'var(--text-primary)' }}
                        >
                          {headingLabel} ({selectedPlaylistIds.size}/
                          {probe.playlist_entries.length} selected)
                        </span>
                        <div className="flex gap-2.5">
                          <button
                            type="button"
                            onClick={() =>
                              setSelectedPlaylistIds(
                                new Set(probe.playlist_entries.map((e) => e.id))
                              )
                            }
                            className="underline cursor-pointer"
                            style={{ color: 'var(--accent-2)' }}
                          >
                            All
                          </button>
                          {showVideosBtn && (
                            <button
                              type="button"
                              onClick={() =>
                                setSelectedPlaylistIds(
                                  new Set(videoOnlyEntries.map((e) => e.id))
                                )
                              }
                              className="underline cursor-pointer"
                              style={{ color: 'var(--success)' }}
                            >
                              Videos
                            </button>
                          )}
                          <button
                            type="button"
                            onClick={() => setSelectedPlaylistIds(new Set())}
                            className="underline cursor-pointer"
                            style={{ color: 'var(--text-muted)' }}
                          >
                            None
                          </button>
                        </div>
                      </div>

                      <div className="max-h-60 overflow-y-auto space-y-1 pr-1">
                        {groups.map(([folderLabel, entries]) => {
                          const isExpanded = !hasFolders || expandedFolders.has(folderLabel)
                          const allChecked = entries.every((e) => selectedPlaylistIds.has(e.id))
                          return (
                            <div key={folderLabel} className="space-y-0.5">
                              {hasFolders && (
                                <div className="flex items-center gap-1.5 rounded-lg px-2 py-1.5 bg-white/5">
                                  <button
                                    type="button"
                                    onClick={() => {
                                      setSelectedPlaylistIds((prev) => {
                                        const next = new Set(prev)
                                        entries.forEach((e) => {
                                          if (allChecked) next.delete(e.id)
                                          else next.add(e.id)
                                        })
                                        return next
                                      })
                                    }}
                                    className="cursor-pointer shrink-0"
                                  >
                                    {allChecked ? (
                                      <CheckSquare className="h-4 w-4" style={{ color: 'var(--accent-2)' }} />
                                    ) : (
                                      <Square className="h-4 w-4" style={{ color: 'var(--text-muted)' }} />
                                    )}
                                  </button>
                                  <button
                                    type="button"
                                    onClick={() => {
                                      setExpandedFolders((prev) => {
                                        const next = new Set(prev)
                                        if (next.has(folderLabel)) next.delete(folderLabel)
                                        else next.add(folderLabel)
                                        return next
                                      })
                                    }}
                                    className="flex items-center gap-1.5 flex-1 min-w-0 text-left text-xs font-semibold cursor-pointer"
                                    style={{ color: 'var(--text-primary)' }}
                                  >
                                    <Folder className="h-3.5 w-3.5 shrink-0" style={{ color: 'var(--warning)' }} />
                                    <span className="truncate">{folderLabel} ({entries.length})</span>
                                    {isExpanded ? (
                                      <ChevronDown className="h-3.5 w-3.5 shrink-0 ml-auto opacity-70" />
                                    ) : (
                                      <ChevronRight className="h-3.5 w-3.5 shrink-0 ml-auto opacity-70" />
                                    )}
                                  </button>
                                </div>
                              )}
                              {isExpanded &&
                                entries.map((entry) => {
                                  rowNum += 1
                                  const checked = selectedPlaylistIds.has(entry.id)
                                  const canWatch =
                                    Boolean(onStreamInline) &&
                                    (isStreamServerList ||
                                      playableExtRe.test(entry.title || '') ||
                                      !entry.title?.includes('.') ||
                                      (!entry.is_direct && !isFileCollection))
                                  return (
                                    <div
                                      key={entry.id}
                                      className={`flex items-center gap-2 rounded-lg px-2 py-1.5 text-xs hover:bg-white/5 ${hasFolders ? 'ml-4' : ''}`}
                                    >
                                      <button
                                        type="button"
                                        onClick={() => togglePlaylistItem(entry.id)}
                                        className="flex items-center gap-2.5 flex-1 min-w-0 text-left cursor-pointer"
                                      >
                                        {checked ? (
                                          <CheckSquare className="h-4 w-4 shrink-0" style={{ color: 'var(--accent-2)' }} />
                                        ) : (
                                          <Square className="h-4 w-4 shrink-0" style={{ color: 'var(--text-muted)' }} />
                                        )}
                                        {!hasFolders && (
                                          <span className="font-mono-num w-5 shrink-0 opacity-60" style={{ color: 'var(--text-muted)' }}>
                                            {rowNum}.
                                          </span>
                                        )}
                                        <span className="flex-1 truncate" style={{ color: 'var(--text-primary)' }} title={entry.title}>
                                          {entry.title}
                                        </span>
                                        {entry.filesize > 0 && (
                                          <span className="font-mono-num opacity-70 shrink-0" style={{ color: 'var(--text-muted)' }}>
                                            {formatBytes(entry.filesize)}
                                          </span>
                                        )}
                                        {entry.duration && !entry.filesize && (
                                          <span className="font-mono-num opacity-70 shrink-0" style={{ color: 'var(--text-muted)' }}>
                                            {formatDuration(entry.duration)}
                                          </span>
                                        )}
                                      </button>
                                      {canWatch && (
                                        <button
                                          type="button"
                                          disabled={streaming}
                                          onClick={() =>
                                            handleStreamNow({
                                              url: entry.url,
                                              audioOnly: mode === 'audio_mp3',
                                              directTarget:
                                                entry.is_direct || (entry.url || '').includes('.m3u8')
                                                  ? entry.url
                                                  : null,
                                              title: entry.title,
                                              requestHeaders:
                                                entry.request_headers && Object.keys(entry.request_headers).length
                                                  ? entry.request_headers
                                                  : probe.request_headers || {},
                                            })
                                          }
                                          className="p-1.5 rounded-lg hover:bg-white/10 shrink-0 cursor-pointer disabled:opacity-50"
                                          style={{ color: 'var(--accent-1)' }}
                                          title={`Play ${entry.title}`}
                                        >
                                          <Play className="h-3.5 w-3.5" />
                                        </button>
                                      )}
                                    </div>
                                  )
                                })}
                            </div>
                          )
                        })}
                      </div>
                    </div>
                  )
                })()}

                {/* Quality / Bitrate Pills + Download Button */}
                <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pt-1">
                  <div className="flex flex-wrap gap-1.5">
                    {mode === 'video' &&
                      probe.formats?.slice(0, 6).map((fmt) => {
                        const active = fmt.format_id === selectedFormatId
                        return (
                          <motion.button
                            key={fmt.format_id}
                            type="button"
                            whileTap={{ scale: 0.95 }}
                            onClick={() => setSelectedFormatId(fmt.format_id)}
                            className="rounded-lg px-2.5 py-1.5 text-xs font-medium transition-all cursor-pointer border"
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
                            <span>{fmt.label}</span>
                            {fmt.filesize && !probe.is_playlist ? (
                              <span className="ml-1.5 opacity-65 font-mono-num">
                                ({formatBytes(fmt.filesize)})
                              </span>
                            ) : null}
                          </motion.button>
                        )
                      })}

                    {mode === 'audio_mp3' &&
                      MP3_BITRATES.map((br) => {
                        const active = mp3Bitrate === br.value
                        return (
                          <motion.button
                            key={br.value}
                            type="button"
                            whileTap={{ scale: 0.95 }}
                            onClick={() => setMp3Bitrate(br.value)}
                            className="rounded-lg px-3 py-1.5 text-xs font-medium transition-all cursor-pointer border"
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
                            {br.label}
                          </motion.button>
                        )
                      })}

                    {mode === 'direct' && (
                      <span
                        className="text-xs py-1.5"
                        style={{ color: 'var(--text-secondary)' }}
                      >
                        Direct stream ready:{' '}
                        <strong style={{ color: 'var(--text-primary)' }}>
                          {probe.filename}
                        </strong>
                      </span>
                    )}
                  </div>

                  <div className="flex items-center gap-2 shrink-0">
                    {!probe.is_playlist && onStreamInline && (
                      <motion.button
                        type="button"
                        disabled={streaming || starting}
                        whileHover={{ scale: 1.03 }}
                        whileTap={{ scale: 0.96 }}
                        onClick={() =>
                          handleStreamNow({
                            url: probe.source_url || probe.url,
                            audioOnly: mode === 'audio_mp3',
                            directTarget: probe.kind === 'direct' || probe.url.includes('.m3u8') ? probe.url : null,
                            title: customFilename || probe.title,
                            requestHeaders: probe.request_headers || {},
                          })
                        }
                        className="glass-card flex items-center justify-center gap-2 rounded-xl px-4 py-2.5 text-sm font-semibold cursor-pointer disabled:opacity-60 border"
                        style={{ color: 'var(--accent-1)', borderColor: 'var(--border-strong)' }}
                      >
                        {streaming ? (
                          <Loader2 className="h-4 w-4 animate-spin" />
                        ) : (
                          <Play className="h-4 w-4" />
                        )}
                        <span>Stream Inline</span>
                      </motion.button>
                    )}

                    <motion.button
                      type="button"
                      disabled={starting}
                      whileHover={{ scale: 1.03 }}
                      whileTap={{ scale: 0.96 }}
                      onClick={handleQuickStart}
                      className="prism-gradient-bg shrink-0 flex items-center justify-center gap-2 rounded-xl px-5 py-2.5 text-sm font-semibold text-white shadow-xl cursor-pointer disabled:opacity-60"
                      style={{ boxShadow: 'var(--glow-shadow)' }}
                    >
                      {starting ? (
                        <Loader2 className="h-4 w-4 animate-spin" />
                      ) : (
                        <Download className="h-4 w-4" />
                      )}
                      <span>
                        {probe.is_playlist
                          ? (() => {
                              const tot = probe.playlist_entries
                                .filter((e) => selectedPlaylistIds.has(e.id))
                                .reduce((acc, e) => acc + (e.filesize || 0), 0)
                              return tot > 0
                                ? `Download (${selectedPlaylistIds.size} · ${formatBytes(tot)})`
                                : `Download Selected (${selectedPlaylistIds.size})`
                            })()
                          : mode === 'audio_mp3'
                            ? 'Download MP3'
                            : 'Start Download'}
                      </span>
                    </motion.button>
                  </div>
                </div>
              </div>
            </div>
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  )
}

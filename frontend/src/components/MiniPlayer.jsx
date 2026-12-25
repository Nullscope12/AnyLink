import { useEffect, useRef, useState } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import Hls from 'hls.js'
import {
  Play,
  Pause,
  Volume2,
  VolumeX,
  X,
  Music,
  Maximize2,
  Minimize2,
  RotateCcw,
  RotateCw,
  Download,
  Radio,
  Expand,
  Lock,
  Unlock,
} from 'lucide-react'
import { formatDuration } from '../utils/format'

const VIDEO_RE = /\.(mp4|webm|mov|mkv|m4v|ts)$/i
const SPEEDS = [0.75, 1, 1.25, 1.5, 2]
const MX_BLUE = '#14b8ff'

function SlimDurationBar({
  currentTime,
  duration,
  bufferedPct = 0,
  onSeek,
  lightTrack = true,
}) {
  const barRef = useRef(null)
  const [dragging, setDragging] = useState(false)
  const [hoverFrac, setHoverFrac] = useState(null)

  const progressPct =
    duration > 0 ? Math.max(0, Math.min(100, (currentTime / duration) * 100)) : 0

  const fracFromClientX = (clientX) => {
    const rect = barRef.current?.getBoundingClientRect()
    if (!rect || rect.width <= 0) return 0
    return Math.max(0, Math.min(1, (clientX - rect.left) / rect.width))
  }

  const commitSeek = (clientX) => {
    if (!duration) return
    const f = fracFromClientX(clientX)
    onSeek(f * duration)
  }

  return (
    <div
      ref={barRef}
      role="slider"
      aria-label="Seek duration"
      aria-valuemin={0}
      aria-valuemax={duration || 100}
      aria-valuenow={currentTime}
      onPointerDown={(e) => {
        e.stopPropagation()
        if (!duration) return
        e.currentTarget.setPointerCapture?.(e.pointerId)
        setDragging(true)
        setHoverFrac(fracFromClientX(e.clientX))
        commitSeek(e.clientX)
      }}
      onPointerMove={(e) => {
        const f = fracFromClientX(e.clientX)
        setHoverFrac(f)
        if (dragging && duration) {
          onSeek(f * duration)
        }
      }}
      onPointerUp={(e) => {
        if (dragging) {
          commitSeek(e.clientX)
          setDragging(false)
        }
      }}
      onPointerLeave={() => {
        if (!dragging) setHoverFrac(null)
      }}
      className="group relative w-full py-2 flex items-center cursor-pointer select-none touch-none"
    >
      {/* Floating MX time tooltip on hover / drag */}
      {hoverFrac !== null && duration > 0 && (
        <div
          className="pointer-events-none absolute -top-6 -translate-x-1/2 rounded bg-black/85 px-1.5 py-0.5 text-[10px] font-mono-num font-semibold text-white border border-white/15 shadow"
          style={{ left: `${Math.max(4, Math.min(96, hoverFrac * 100))}%` }}
        >
          {formatDuration(hoverFrac * duration) || '0:00'}
        </div>
      )}

      {/* Slim 3px track (widens subtly to 4px on hover/drag) */}
      <div
        className={`relative w-full rounded-full overflow-hidden transition-[height] duration-150 ${
          dragging ? 'h-[4px]' : 'h-[3px] group-hover:h-[4px]'
        }`}
        style={{
          background: lightTrack
            ? 'rgba(255,255,255,0.22)'
            : 'var(--border-subtle)',
        }}
      >
        {bufferedPct > 0 && (
          <div
            className="absolute inset-y-0 left-0 rounded-full bg-white/30"
            style={{ width: `${Math.min(100, bufferedPct)}%` }}
          />
        )}
        <div
          className="absolute inset-y-0 left-0 rounded-full"
          style={{
            width: `${progressPct}%`,
            background: `linear-gradient(90deg, ${MX_BLUE}, #38bdf8)`,
          }}
        />
      </div>

      {/* Crisp small MX thumb dot */}
      <div
        className={`pointer-events-none absolute -translate-x-1/2 rounded-full bg-white shadow transition-transform duration-150 ${
          dragging
            ? 'h-3 w-3 scale-110'
            : 'h-2.5 w-2.5 scale-90 group-hover:scale-110'
        }`}
        style={{
          left: `${progressPct}%`,
          boxShadow: `0 0 8px ${MX_BLUE}`,
        }}
      />
    </div>
  )
}

export default function MiniPlayer({
  job,
  inlineStream,
  onClose,
  onDownloadInline,
}) {
  const mediaRef = useRef(null)
  const containerRef = useRef(null)
  const hlsRef = useRef(null)
  const hideTimerRef = useRef(null)
  const skipBadgeTimerRef = useRef(null)

  const [playing, setPlaying] = useState(false)
  const [currentTime, setCurrentTime] = useState(0)
  const [duration, setDuration] = useState(0)
  const [bufferedPct, setBufferedPct] = useState(0)
  const [muted, setMuted] = useState(false)
  const [volume, setVolume] = useState(0.85)
  const [expanded, setExpanded] = useState(false)
  const [speed, setSpeed] = useState(1)
  const [locked, setLocked] = useState(false)
  const [hudVisible, setHudVisible] = useState(true)
  const [fitMode, setFitMode] = useState('contain') // 'contain' (Fit) | 'cover' (Crop) | 'fill' (Stretch)
  const [skipNotice, setSkipNotice] = useState('')
  const [streamErr, setStreamErr] = useState('')

  const active = Boolean(job || inlineStream)
  const isInline = Boolean(inlineStream)
  const isVideo = inlineStream
    ? Boolean(inlineStream.is_video)
    : job
      ? VIDEO_RE.test(job.filename || '')
      : false
  const isHls = Boolean(inlineStream?.is_hls)
  const streamUrl = inlineStream
    ? inlineStream.stream_url
    : job
      ? `/api/downloads/${job.id}/stream`
      : ''
  const displayTitle = inlineStream
    ? inlineStream.title || inlineStream.filename
    : job
      ? job.title || job.filename
      : ''

  useEffect(() => {
    if (!active) return
    if (isInline && isVideo) {
      setExpanded(true)
    }
    setLocked(false)
    setHudVisible(true)
  }, [inlineStream?.stream_id])

  const pokeHud = () => {
    setHudVisible(true)
    if (hideTimerRef.current) clearTimeout(hideTimerRef.current)
    if (playing && isVideo && !locked) {
      hideTimerRef.current = setTimeout(() => setHudVisible(false), 2800)
    }
  }

  useEffect(() => {
    if (playing && isVideo && !locked) {
      if (hideTimerRef.current) clearTimeout(hideTimerRef.current)
      hideTimerRef.current = setTimeout(() => setHudVisible(false), 2800)
    } else {
      setHudVisible(true)
    }
    return () => {
      if (hideTimerRef.current) clearTimeout(hideTimerRef.current)
    }
  }, [playing, isVideo, locked])

  useEffect(() => {
    setStreamErr('')
    setCurrentTime(0)
    setBufferedPct(0)
    setDuration(inlineStream?.duration || 0)
    setSpeed(1)
    if (hlsRef.current) {
      hlsRef.current.destroy()
      hlsRef.current = null
    }
    const el = mediaRef.current
    if (!active || !el || !streamUrl) return

    el.volume = volume
    el.muted = muted
    el.playbackRate = 1

    const startPlayback = () => {
      el.play()
        .then(() => setPlaying(true))
        .catch(() => setPlaying(false))
    }

    if (isHls && Hls.isSupported()) {
      const hls = new Hls({
        enableWorker: true,
        lowLatencyMode: false,
      })
      hlsRef.current = hls
      hls.loadSource(streamUrl)
      hls.attachMedia(el)
      let netRetries = 0
      let mediaRetries = 0
      hls.on(Hls.Events.MANIFEST_PARSED, startPlayback)
      hls.on(Hls.Events.ERROR, (_evt, data) => {
        if (!data?.fatal) return
        if (data.type === Hls.ErrorTypes.NETWORK_ERROR && netRetries < 2) {
          netRetries += 1
          hls.startLoad()
          return
        }
        if (data.type === Hls.ErrorTypes.MEDIA_ERROR && mediaRetries < 2) {
          mediaRetries += 1
          hls.recoverMediaError()
          return
        }
        setStreamErr('Stream interrupted or unsupported HLS format — try Download instead.')
      })
    } else {
      el.src = streamUrl
      startPlayback()
    }

    return () => {
      if (hlsRef.current) {
        hlsRef.current.destroy()
        hlsRef.current = null
      }
    }
  }, [job?.id, inlineStream?.stream_id, streamUrl, isHls])

  const togglePlay = () => {
    const el = mediaRef.current
    if (!el) return
    if (el.paused) {
      el.play().then(() => setPlaying(true)).catch(() => {})
    } else {
      el.pause()
      setPlaying(false)
    }
  }

  const skipBy = (delta) => {
    const el = mediaRef.current
    if (!el) return
    const next = Math.max(0, Math.min(el.duration || 1e9, (el.currentTime || 0) + delta))
    el.currentTime = next
    setCurrentTime(next)
    setSkipNotice(delta < 0 ? `« ${Math.abs(delta)}s` : `${delta}s »`)
    if (skipBadgeTimerRef.current) clearTimeout(skipBadgeTimerRef.current)
    skipBadgeTimerRef.current = setTimeout(() => setSkipNotice(''), 700)
  }

  const seekToSeconds = (val) => {
    const el = mediaRef.current
    if (!el || !duration) return
    el.currentTime = val
    setCurrentTime(val)
  }

  const cycleSpeed = () => {
    const idx = SPEEDS.indexOf(speed)
    const next = SPEEDS[(idx + 1) % SPEEDS.length]
    setSpeed(next)
    if (mediaRef.current) mediaRef.current.playbackRate = next
  }

  const cycleFitMode = () => {
    const modes = ['contain', 'cover', 'fill']
    const next = modes[(modes.indexOf(fitMode) + 1) % modes.length]
    setFitMode(next)
  }

  const handleFullscreen = () => {
    const target = containerRef.current || mediaRef.current
    if (!target) return
    if (document.fullscreenElement) {
      document.exitFullscreen?.().catch(() => {})
    } else if (target.requestFullscreen) {
      target.requestFullscreen().catch(() => {})
    }
  }

  const updateBuffered = (el) => {
    try {
      if (!el?.duration || !el.buffered?.length) return
      const end = el.buffered.end(el.buffered.length - 1)
      setBufferedPct(Math.max(0, Math.min(100, (end / el.duration) * 100)))
    } catch {
      // ignore range edge error
    }
  }

  const fitClass =
    fitMode === 'cover'
      ? 'object-cover'
      : fitMode === 'fill'
        ? 'object-fill'
        : 'object-contain'

  return (
    <AnimatePresence>
      {active && (
        <motion.div
          initial={{ opacity: 0, y: 40, scale: 0.96 }}
          animate={{ opacity: 1, y: 0, scale: 1 }}
          exit={{ opacity: 0, y: 40, scale: 0.96 }}
          transition={{ type: 'spring', stiffness: 360, damping: 28 }}
          className={`fixed bottom-3 left-1/2 -translate-x-1/2 z-40 w-[calc(100%-1.5rem)] rounded-2xl shadow-2xl overflow-hidden transition-all ${
            isVideo
              ? expanded
                ? 'max-w-4xl bg-black border border-white/15'
                : 'max-w-2xl bg-black border border-white/15'
              : 'max-w-2xl glass-panel p-3.5'
          }`}
          style={{
            boxShadow: '0 24px 70px rgba(0,0,0,0.72)',
          }}
        >
          {isVideo ? (
            <div
              ref={containerRef}
              onMouseMove={pokeHud}
              onClick={() => {
                if (locked) {
                  pokeHud()
                } else {
                  togglePlay()
                  pokeHud()
                }
              }}
              onDoubleClick={(e) => {
                if (locked) return
                const rect = e.currentTarget.getBoundingClientRect()
                const leftHalf = e.clientX - rect.left < rect.width / 2
                skipBy(leftHalf ? -10 : 10)
              }}
              className={`relative w-full bg-black flex justify-center items-center select-none ${
                expanded ? 'h-[62vh]' : 'h-[260px]'
              }`}
            >
              <video
                ref={mediaRef}
                onTimeUpdate={(e) => {
                  setCurrentTime(e.currentTarget.currentTime)
                  updateBuffered(e.currentTarget)
                }}
                onProgress={(e) => updateBuffered(e.currentTarget)}
                onLoadedMetadata={(e) => setDuration(e.currentTarget.duration || 0)}
                onPlay={() => setPlaying(true)}
                onPause={() => setPlaying(false)}
                onEnded={() => setPlaying(false)}
                onError={() =>
                  setStreamErr('Browser could not decode this stream directly — use Download for full playback.')
                }
                className={`w-full h-full ${fitClass} cursor-pointer`}
                playsInline
              />

              {/* Double-click skip feedback badge (MX style) */}
              {skipNotice && (
                <div className="pointer-events-none absolute top-1/2 left-1/2 -translate-x-1/2 -translate-y-1/2 rounded-full bg-black/75 px-4 py-1.5 text-sm font-bold text-white border border-white/15 backdrop-blur-md">
                  {skipNotice}
                </div>
              )}

              {/* Locked Floating Unlock Button */}
              {locked && (
                <button
                  type="button"
                  onClick={(e) => {
                    e.stopPropagation()
                    setLocked(false)
                    setHudVisible(true)
                  }}
                  className="absolute top-3 left-3 z-30 flex items-center gap-1.5 rounded-full bg-black/75 hover:bg-black/90 px-3 py-1.5 text-xs font-semibold text-sky-400 border border-white/20 cursor-pointer"
                  title="Unlock controls"
                >
                  <Unlock className="h-3.5 w-3.5" />
                  <span>Unlock</span>
                </button>
              )}

              {/* MX Top Translucent Overlay Bar */}
              {!locked && (
                <div
                  onClick={(e) => e.stopPropagation()}
                  className={`absolute top-0 inset-x-0 z-20 flex items-center justify-between gap-2 px-3.5 py-2.5 bg-gradient-to-b from-black/85 via-black/45 to-transparent transition-opacity duration-200 ${
                    hudVisible || !playing ? 'opacity-100' : 'opacity-0 pointer-events-none'
                  }`}
                >
                  <div className="min-w-0 flex items-center gap-2">
                    <span className="inline-flex items-center gap-1 rounded bg-sky-500/20 px-1.5 py-0.5 text-[10px] font-bold tracking-wide text-sky-300 border border-sky-400/25 shrink-0">
                      <Radio className="h-2.5 w-2.5" />
                      MX
                    </span>
                    <span className="text-xs sm:text-sm font-semibold text-white truncate">
                      {displayTitle}
                    </span>
                  </div>

                  <div className="flex items-center gap-1 shrink-0">
                    {isInline && onDownloadInline && (
                      <button
                        type="button"
                        onClick={() => onDownloadInline(inlineStream)}
                        className="p-1.5 rounded-lg hover:bg-white/15 text-sky-300 cursor-pointer"
                        title="Save offline"
                      >
                        <Download className="h-4 w-4" />
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={() => setExpanded((v) => !v)}
                      className="p-1.5 rounded-lg hover:bg-white/15 text-white/85 cursor-pointer"
                      title={expanded ? 'Compact' : 'Theater size'}
                    >
                      {expanded ? <Minimize2 className="h-4 w-4" /> : <Maximize2 className="h-4 w-4" />}
                    </button>
                    <button
                      type="button"
                      onClick={handleFullscreen}
                      className="p-1.5 rounded-lg hover:bg-white/15 text-white/85 cursor-pointer"
                      title="Fullscreen"
                    >
                      <Expand className="h-4 w-4" />
                    </button>
                    <button
                      type="button"
                      onClick={onClose}
                      className="p-1.5 rounded-lg hover:bg-white/15 text-white/80 cursor-pointer"
                      title="Close"
                    >
                      <X className="h-4 w-4" />
                    </button>
                  </div>
                </div>
              )}

              {/* MX Center Transport Buttons */}
              {!locked && (
                <div
                  onClick={(e) => e.stopPropagation()}
                  className={`pointer-events-auto absolute inset-0 flex items-center justify-center gap-6 transition-opacity duration-200 ${
                    hudVisible || !playing ? 'opacity-100' : 'opacity-0 pointer-events-none'
                  }`}
                >
                  <button
                    type="button"
                    onClick={() => { skipBy(-10); pokeHud() }}
                    className="p-2.5 rounded-full bg-black/45 hover:bg-black/70 text-white cursor-pointer backdrop-blur-sm"
                    title="Rewind 10s"
                  >
                    <RotateCcw className="h-5 w-5" />
                  </button>
                  <button
                    type="button"
                    onClick={() => { togglePlay(); pokeHud() }}
                    className="h-13 w-13 rounded-full bg-black/60 hover:bg-sky-500 text-white border border-white/25 flex items-center justify-center cursor-pointer transition-colors backdrop-blur-sm shadow-lg"
                    title={playing ? 'Pause' : 'Play'}
                  >
                    {playing ? (
                      <Pause className="h-6 w-6" />
                    ) : (
                      <Play className="h-6 w-6 ml-0.5" />
                    )}
                  </button>
                  <button
                    type="button"
                    onClick={() => { skipBy(10); pokeHud() }}
                    className="p-2.5 rounded-full bg-black/45 hover:bg-black/70 text-white cursor-pointer backdrop-blur-sm"
                    title="Forward 10s"
                  >
                    <RotateCw className="h-5 w-5" />
                  </button>
                </div>
              )}

              {/* Error banner */}
              {streamErr && (
                <div
                  onClick={(e) => e.stopPropagation()}
                  className="absolute top-12 inset-x-4 z-30 rounded-lg px-3 py-1.5 text-xs font-medium bg-rose-950/90 text-rose-200 border border-rose-500/40"
                >
                  {streamErr}
                </div>
              )}

              {/* MX Bottom Translucent Bar with Slim Duration Scrubber */}
              {!locked && (
                <div
                  onClick={(e) => e.stopPropagation()}
                  className={`absolute bottom-0 inset-x-0 z-20 px-3.5 pt-4 pb-2 bg-gradient-to-t from-black/90 via-black/55 to-transparent transition-opacity duration-200 ${
                    hudVisible || !playing ? 'opacity-100' : 'opacity-0 pointer-events-none'
                  }`}
                >
                  <div className="flex items-center gap-2.5">
                    <span className="text-[11px] font-mono-num text-white/90 w-10 shrink-0">
                      {formatDuration(currentTime) || '0:00'}
                    </span>
                    <div className="flex-1 min-w-0">
                      <SlimDurationBar
                        currentTime={currentTime}
                        duration={duration}
                        bufferedPct={bufferedPct}
                        onSeek={seekToSeconds}
                      />
                    </div>
                    <span className="text-[11px] font-mono-num text-white/75 w-10 text-right shrink-0">
                      {formatDuration(duration) || '0:00'}
                    </span>
                  </div>

                  <div className="flex items-center justify-between gap-2 mt-0.5">
                    <div className="flex items-center gap-1.5">
                      <button
                        type="button"
                        onClick={() => setLocked(true)}
                        className="p-1.5 rounded-lg hover:bg-white/15 text-white/85 cursor-pointer"
                        title="Lock screen"
                      >
                        <Lock className="h-3.5 w-3.5" />
                      </button>
                      <button
                        type="button"
                        onClick={togglePlay}
                        className="p-1.5 rounded-lg hover:bg-white/15 text-white cursor-pointer"
                        title={playing ? 'Pause' : 'Play'}
                      >
                        {playing ? <Pause className="h-4 w-4" /> : <Play className="h-4 w-4" />}
                      </button>
                      <button
                        type="button"
                        onClick={() => {
                          const next = !muted
                          setMuted(next)
                          if (mediaRef.current) mediaRef.current.muted = next
                        }}
                        className="p-1.5 rounded-lg hover:bg-white/15 text-white/85 cursor-pointer"
                        title={muted ? 'Unmute' : 'Mute'}
                      >
                        {muted ? <VolumeX className="h-4 w-4" /> : <Volume2 className="h-4 w-4" />}
                      </button>
                      <input
                        type="range"
                        min={0}
                        max={1}
                        step={0.05}
                        value={muted ? 0 : volume}
                        onChange={(e) => {
                          const v = Number(e.target.value)
                          setVolume(v)
                          setMuted(v === 0)
                          if (mediaRef.current) {
                            mediaRef.current.volume = v
                            mediaRef.current.muted = v === 0
                          }
                        }}
                        className="hidden sm:block w-14 h-[3px] accent-sky-400 cursor-pointer"
                      />
                    </div>

                    <div className="flex items-center gap-1.5">
                      <button
                        type="button"
                        onClick={cycleFitMode}
                        className="px-2 py-0.5 rounded text-[11px] font-semibold bg-white/10 hover:bg-white/20 text-white/90 cursor-pointer capitalize"
                        title="Aspect scale (Fit / Crop / Stretch)"
                      >
                        {fitMode === 'contain' ? 'Fit' : fitMode === 'cover' ? 'Crop' : 'Stretch'}
                      </button>
                      <button
                        type="button"
                        onClick={cycleSpeed}
                        className="px-2 py-0.5 rounded text-[11px] font-mono-num font-semibold bg-white/10 hover:bg-white/20 text-sky-300 cursor-pointer"
                        title="Playback speed"
                      >
                        {speed}x
                      </button>
                      <button
                        type="button"
                        onClick={handleFullscreen}
                        className="p-1.5 rounded-lg hover:bg-white/15 text-sky-300 cursor-pointer"
                        title="Fullscreen"
                      >
                        <Expand className="h-4 w-4" />
                      </button>
                    </div>
                  </div>
                </div>
              )}
            </div>
          ) : (
            /* Compact Audio / Music Player with Slim Duration Bar */
            <div>
              <audio
                ref={mediaRef}
                onTimeUpdate={(e) => {
                  setCurrentTime(e.currentTarget.currentTime)
                  updateBuffered(e.currentTarget)
                }}
                onProgress={(e) => updateBuffered(e.currentTarget)}
                onLoadedMetadata={(e) => setDuration(e.currentTarget.duration || 0)}
                onPlay={() => setPlaying(true)}
                onPause={() => setPlaying(false)}
                onEnded={() => setPlaying(false)}
                onError={() => setStreamErr('Audio stream could not be decoded.')}
              />

              {streamErr && (
                <div className="mb-2 rounded-xl px-3 py-1.5 text-xs font-medium bg-rose-500/15 text-rose-300 border border-rose-500/30">
                  {streamErr}
                </div>
              )}

              <div className="flex items-center gap-3">
                <button
                  type="button"
                  onClick={togglePlay}
                  className="h-10 w-10 rounded-full flex items-center justify-center text-white shrink-0 shadow cursor-pointer"
                  style={{ background: MX_BLUE }}
                >
                  {playing ? <Pause className="h-4 w-4" /> : <Play className="h-4 w-4 ml-0.5" />}
                </button>

                <button
                  type="button"
                  onClick={() => skipBy(-10)}
                  className="hidden sm:flex p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                  style={{ color: 'var(--text-secondary)' }}
                  title="Back 10s"
                >
                  <RotateCcw className="h-4 w-4" />
                </button>

                <button
                  type="button"
                  onClick={() => skipBy(10)}
                  className="hidden sm:flex p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                  style={{ color: 'var(--text-secondary)' }}
                  title="Forward 10s"
                >
                  <RotateCw className="h-4 w-4" />
                </button>

                <div className="flex-1 min-w-0">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-1.5 min-w-0">
                      <Music className="h-3.5 w-3.5 shrink-0 text-sky-400" />
                      <span
                        className="text-xs sm:text-sm font-semibold truncate"
                        style={{ color: 'var(--text-primary)' }}
                      >
                        {displayTitle}
                      </span>
                    </div>
                    <span className="text-[11px] font-mono-num shrink-0" style={{ color: 'var(--text-muted)' }}>
                      {formatDuration(currentTime) || '0:00'} / {formatDuration(duration) || '0:00'}
                    </span>
                  </div>

                  <SlimDurationBar
                    currentTime={currentTime}
                    duration={duration}
                    bufferedPct={bufferedPct}
                    onSeek={seekToSeconds}
                    lightTrack={false}
                  />
                </div>

                <button
                  type="button"
                  onClick={cycleSpeed}
                  className="px-2 py-1 rounded-lg text-[11px] font-mono-num font-semibold hover:bg-white/10 border border-white/10 cursor-pointer"
                  style={{ color: 'var(--text-secondary)' }}
                >
                  {speed}x
                </button>

                {isInline && onDownloadInline && (
                  <button
                    type="button"
                    onClick={() => onDownloadInline(inlineStream)}
                    className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer text-sky-400"
                    title="Save offline"
                  >
                    <Download className="h-4 w-4" />
                  </button>
                )}

                <button
                  type="button"
                  onClick={onClose}
                  className="p-1.5 rounded-lg hover:bg-white/10 cursor-pointer"
                  style={{ color: 'var(--text-muted)' }}
                  title="Close player"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
            </div>
          )}
        </motion.div>
      )}
    </AnimatePresence>
  )
}

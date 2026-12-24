import { motion } from 'framer-motion'
import {
  Pause,
  Play,
  X,
  Trash2,
  FolderOpen,
  ExternalLink,
  Music,
  Film,
  FileDown,
  CheckCircle2,
  AlertCircle,
  Gauge,
  Clock,
  HardDrive,
  RotateCcw,
  Zap,
  Scissors,
  Headphones,
} from 'lucide-react'
import { formatBytes, formatSpeed, formatEta } from '../utils/format'

const PLAYABLE_RE = /\.(mp3|m4a|wav|ogg|opus|flac|mp4|webm|mov|mkv)$/i

function StatusBadge({ status, detail }) {
  const map = {
    queued: {
      label: 'Queued',
      color: 'var(--text-secondary)',
      bg: 'var(--bar-track)',
    },
    probing: {
      label: 'Inspecting',
      color: 'var(--accent-2)',
      bg: 'rgba(6, 182, 212, 0.14)',
    },
    downloading: {
      label: 'Downloading',
      color: 'var(--accent-2)',
      bg: 'rgba(6, 182, 212, 0.14)',
    },
    paused: {
      label: 'Paused',
      color: 'var(--warning)',
      bg: 'rgba(245, 158, 11, 0.15)',
    },
    converting: {
      label: detail || 'Converting',
      color: 'var(--accent-1)',
      bg: 'rgba(139, 92, 246, 0.18)',
    },
    completed: {
      label: 'Completed',
      color: 'var(--success)',
      bg: 'rgba(16, 185, 129, 0.15)',
    },
    error: {
      label: 'Error',
      color: 'var(--danger)',
      bg: 'rgba(244, 63, 94, 0.15)',
    },
    cancelled: {
      label: 'Cancelled',
      color: 'var(--text-muted)',
      bg: 'var(--bar-track)',
    },
  }
  const info = map[status] || map.queued

  return (
    <span
      className="inline-flex items-center gap-1.5 rounded-full px-2.5 py-0.5 text-xs font-semibold"
      style={{ color: info.color, background: info.bg }}
    >
      {status === 'downloading' && (
        <span
          className="h-1.5 w-1.5 rounded-full animate-pulse"
          style={{ backgroundColor: info.color }}
        />
      )}
      {status === 'completed' && <CheckCircle2 className="h-3 w-3" />}
      {status === 'error' && <AlertCircle className="h-3 w-3" />}
      {info.label}
    </span>
  )
}

function EqualizerAnim() {
  return (
    <div className="flex items-end gap-[2px] h-4">
      {[0, 0.18, 0.35, 0.12].map((delay, i) => (
        <span
          key={i}
          className="w-[3px] h-full rounded-full eq-bar prism-gradient-bg"
          style={{ animationDelay: `${delay}s` }}
        />
      ))}
    </div>
  )
}

export default function DownloadCard({
  job,
  highlighted,
  onPause,
  onResume,
  onCancel,
  onDelete,
  onOpenFolder,
  onOpenFile,
  onPlayMedia,
}) {
  const isDownloading = job.status === 'downloading'
  const isConverting = job.status === 'converting'
  const isPaused = job.status === 'paused'
  const isCompleted = job.status === 'completed'
  const isError = job.status === 'error'
  const isCancelled = job.status === 'cancelled'
  const isQueued = job.status === 'queued' || job.status === 'probing'

  const pct = Math.min(100, Math.max(0, job.progress || 0))
  const totalLabel = job.total_bytes ? formatBytes(job.total_bytes) : 'Unknown size'
  const downloadedLabel = formatBytes(job.downloaded_bytes || 0)
  const isPlayable = isCompleted && PLAYABLE_RE.test(job.filename || '')

  return (
    <motion.div
      id={`job-card-${job.id}`}
      layout
      initial={{ opacity: 0, y: 16, scale: 0.98 }}
      animate={{
        opacity: 1,
        y: 0,
        scale: 1,
        boxShadow: highlighted ? 'var(--glow-shadow)' : 'none',
      }}
      exit={{ opacity: 0, x: -24, scale: 0.97 }}
      transition={{ type: 'spring', stiffness: 360, damping: 28 }}
      className="glass-card rounded-2xl p-4 sm:p-5 relative overflow-hidden group"
      style={{
        borderColor: highlighted ? 'var(--accent-2)' : undefined,
      }}
    >
      {isDownloading && (
        <div className="absolute top-0 left-0 right-0 h-[2px] prism-gradient-bg opacity-80" />
      )}

      <div className="flex flex-col sm:flex-row sm:items-center gap-4">
        {/* Thumbnail / Format Icon */}
        <div className="relative h-16 w-24 sm:w-28 rounded-xl overflow-hidden shrink-0 border border-white/10 bg-black/25 flex items-center justify-center">
          {job.thumbnail ? (
            <img
              src={job.thumbnail}
              alt={job.title}
              className="h-full w-full object-cover"
            />
          ) : (
            <div className="flex items-center justify-center h-full w-full">
              {job.mode === 'audio_mp3' ? (
                <Music className="h-6 w-6" style={{ color: 'var(--accent-3)' }} />
              ) : job.kind === 'media' ? (
                <Film className="h-6 w-6" style={{ color: 'var(--accent-2)' }} />
              ) : (
                <FileDown className="h-6 w-6" style={{ color: 'var(--accent-1)' }} />
              )}
            </div>
          )}

          {isConverting && (
            <div className="absolute inset-0 bg-black/55 backdrop-blur-[2px] flex items-center justify-center">
              <EqualizerAnim />
            </div>
          )}
          {isCompleted && (
            <motion.div
              initial={{ scale: 0 }}
              animate={{ scale: 1 }}
              className="absolute bottom-1.5 right-1.5 h-5 w-5 rounded-full flex items-center justify-center text-white shadow"
              style={{ background: 'var(--success)' }}
            >
              <CheckCircle2 className="h-3.5 w-3.5" />
            </motion.div>
          )}
        </div>

        {/* Main Info + Progress Bar */}
        <div className="flex-1 min-w-0">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-2">
                <h3
                  className="text-sm sm:text-base font-display font-semibold truncate max-w-md"
                  style={{ color: 'var(--text-primary)' }}
                  title={job.filename || job.title}
                >
                  {job.title || job.filename}
                </h3>
                <span
                  className="rounded-md px-2 py-0.5 text-[11px] font-semibold uppercase tracking-wide"
                  style={{
                    background: 'var(--bar-track)',
                    color: 'var(--text-secondary)',
                  }}
                >
                  {job.quality_label || (job.mode === 'audio_mp3' ? 'MP3' : 'FILE')}
                </span>
                {job.turbo_threads > 1 && (
                  <span
                    className="inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 text-[10px] font-bold"
                    style={{
                      background: 'rgba(245, 158, 11, 0.16)',
                      color: 'var(--warning)',
                    }}
                  >
                    <Zap className="h-2.5 w-2.5" />
                    {job.turbo_threads}x
                  </span>
                )}
                {(job.trim_start || job.trim_end) && (
                  <span
                    className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10px] font-mono-num"
                    style={{
                      background: 'rgba(6, 182, 212, 0.15)',
                      color: 'var(--accent-2)',
                    }}
                  >
                    <Scissors className="h-2.5 w-2.5" />
                    {job.trim_start || '0:00'}–{job.trim_end || 'end'}
                  </span>
                )}
                <span
                  className="text-xs hidden md:inline"
                  style={{ color: 'var(--text-muted)' }}
                >
                  • {job.extractor}
                </span>
              </div>
              {job.filename && job.filename !== job.title && (
                <p
                  className="text-xs truncate mt-0.5 font-mono-num opacity-75"
                  style={{ color: 'var(--text-muted)' }}
                >
                  {job.filename}
                </p>
              )}
            </div>

            <div className="flex items-center gap-2">
              <StatusBadge status={job.status} detail={job.status_detail} />
            </div>
          </div>

          {/* Animated Progress Bar */}
          <div
            className="mt-3 relative h-2.5 w-full rounded-full overflow-hidden"
            style={{ background: 'var(--bar-track)' }}
          >
            {isConverting || (isDownloading && !job.total_bytes) ? (
              <div className="h-full rounded-full prism-gradient-bg progress-indeterminate" />
            ) : (
              <motion.div
                className={`h-full rounded-full relative overflow-hidden ${
                  isDownloading ? 'prism-gradient-bg progress-shimmer' : ''
                }`}
                initial={false}
                animate={{ width: `${pct}%` }}
                transition={{ duration: 0.28, ease: 'easeOut' }}
                style={{
                  background: isCompleted
                    ? 'var(--success)'
                    : isPaused
                      ? 'var(--warning)'
                      : isError || isCancelled
                        ? 'var(--danger)'
                        : undefined,
                }}
              />
            )}
          </div>

          {/* Multi-Thread Segment Bars when Turbo active */}
          {isDownloading && job.segment_progress?.length > 1 && (
            <div className="mt-1.5 grid gap-1" style={{ gridTemplateColumns: `repeat(${job.segment_progress.length}, minmax(0, 1fr))` }}>
              {job.segment_progress.map((segPct, idx) => (
                <div
                  key={idx}
                  className="h-1 rounded-full overflow-hidden"
                  style={{ background: 'var(--bar-track)' }}
                  title={`Stream ${idx + 1}: ${segPct.toFixed(0)}%`}
                >
                  <div
                    className="h-full prism-gradient-bg transition-all duration-200"
                    style={{ width: `${Math.min(100, segPct)}%` }}
                  />
                </div>
              ))}
            </div>
          )}

          {/* Telemetry Row */}
          <div className="mt-2.5 flex flex-wrap items-center justify-between gap-2 text-xs font-mono-num">
            <div
              className="flex flex-wrap items-center gap-x-4 gap-y-1"
              style={{ color: 'var(--text-secondary)' }}
            >
              <span className="inline-flex items-center gap-1.5">
                <HardDrive className="h-3.5 w-3.5 opacity-70" />
                <span>
                  <strong style={{ color: 'var(--text-primary)' }}>
                    {downloadedLabel}
                  </strong>{' '}
                  / {totalLabel}
                </span>
              </span>

              {isDownloading && (
                <>
                  <span
                    className="inline-flex items-center gap-1.5 font-semibold"
                    style={{ color: 'var(--accent-2)' }}
                  >
                    <Gauge className="h-3.5 w-3.5" />
                    {formatSpeed(job.speed_bps)}
                  </span>
                  <span className="inline-flex items-center gap-1">
                    <Clock className="h-3.5 w-3.5 opacity-70" />
                    ETA {formatEta(job.eta_seconds)}
                  </span>
                </>
              )}

              {isPaused && (
                <span style={{ color: 'var(--warning)' }}>
                  {job.status_detail || 'Paused — ready to resume'}
                </span>
              )}

              {isError && job.error && (
                <span
                  className="truncate max-w-sm"
                  style={{ color: 'var(--danger)' }}
                  title={job.error}
                >
                  {job.error}
                </span>
              )}
            </div>

            <span
              className="font-semibold"
              style={{
                color: isCompleted ? 'var(--success)' : 'var(--text-primary)',
              }}
            >
              {pct.toFixed(1)}%
            </span>
          </div>
        </div>

        {/* Action Controls */}
        <div className="flex sm:flex-col md:flex-row items-center gap-1.5 shrink-0 self-end sm:self-center">
          {(isDownloading || isQueued) && (
            <motion.button
              whileHover={{ scale: 1.08 }}
              whileTap={{ scale: 0.92 }}
              onClick={() => onPause(job.id)}
              className="glass-card h-9 w-9 rounded-xl flex items-center justify-center cursor-pointer"
              style={{ color: 'var(--warning)' }}
              title="Pause download"
            >
              <Pause className="h-4 w-4" />
            </motion.button>
          )}

          {(isPaused || isError || isCancelled) && (
            <motion.button
              whileHover={{ scale: 1.08 }}
              whileTap={{ scale: 0.92 }}
              onClick={() => onResume(job.id)}
              className="prism-gradient-bg h-9 px-3 rounded-xl flex items-center gap-1.5 text-xs font-semibold text-white shadow cursor-pointer"
              title="Resume download"
            >
              {isError || isCancelled ? (
                <RotateCcw className="h-3.5 w-3.5" />
              ) : (
                <Play className="h-3.5 w-3.5" />
              )}
              <span>{isError || isCancelled ? 'Retry' : 'Resume'}</span>
            </motion.button>
          )}

          {(isDownloading || isPaused || isQueued || isConverting) && (
            <motion.button
              whileHover={{ scale: 1.08 }}
              whileTap={{ scale: 0.92 }}
              onClick={() => onCancel(job.id)}
              className="glass-card h-9 w-9 rounded-xl flex items-center justify-center cursor-pointer"
              style={{ color: 'var(--danger)' }}
              title="Cancel download"
            >
              <X className="h-4 w-4" />
            </motion.button>
          )}

          {isCompleted && (
            <>
              {isPlayable && onPlayMedia && (
                <motion.button
                  whileHover={{ scale: 1.08 }}
                  whileTap={{ scale: 0.92 }}
                  onClick={() => onPlayMedia(job)}
                  className="prism-gradient-bg h-9 px-3 rounded-xl flex items-center gap-1.5 text-xs font-semibold text-white shadow cursor-pointer"
                  title="Play inside AnyLink Mini Player"
                >
                  <Headphones className="h-3.5 w-3.5" />
                  <span>Play</span>
                </motion.button>
              )}

              <motion.button
                whileHover={{ scale: 1.08 }}
                whileTap={{ scale: 0.92 }}
                onClick={() => onOpenFile(job.id)}
                className="glass-card h-9 w-9 rounded-xl flex items-center justify-center cursor-pointer"
                style={{ color: 'var(--text-primary)' }}
                title="Open in OS default app"
              >
                <ExternalLink className="h-4 w-4" />
              </motion.button>

              <motion.button
                whileHover={{ scale: 1.08 }}
                whileTap={{ scale: 0.92 }}
                onClick={() => onOpenFolder(job.id)}
                className="glass-card h-9 w-9 rounded-xl flex items-center justify-center cursor-pointer"
                style={{ color: 'var(--text-primary)' }}
                title="Show in folder"
              >
                <FolderOpen className="h-4 w-4" />
              </motion.button>
            </>
          )}

          <motion.button
            whileHover={{ scale: 1.08 }}
            whileTap={{ scale: 0.92 }}
            onClick={() => onDelete(job.id)}
            className="glass-card h-9 w-9 rounded-xl flex items-center justify-center cursor-pointer opacity-70 hover:opacity-100"
            style={{ color: 'var(--text-muted)' }}
            title="Remove from list"
          >
            <Trash2 className="h-4 w-4" />
          </motion.button>
        </div>
      </div>
    </motion.div>
  )
}

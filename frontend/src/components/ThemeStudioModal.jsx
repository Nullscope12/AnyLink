import { useState, useEffect } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import { X, Paintbrush, Check } from 'lucide-react'
import { DEFAULT_CUSTOM_THEME } from '../themes'

export default function ThemeStudioModal({
  open,
  initialConfig,
  onClose,
  onApplyCustomTheme,
}) {
  const [cfg, setCfg] = useState({ ...DEFAULT_CUSTOM_THEME, ...initialConfig })

  useEffect(() => {
    if (open) {
      setCfg({ ...DEFAULT_CUSTOM_THEME, ...initialConfig })
    }
  }, [open, initialConfig])

  const handleSave = (e) => {
    e.preventDefault()
    onApplyCustomTheme(cfg)
    onClose()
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
            className="glass-panel w-full max-w-md rounded-2xl p-6 shadow-2xl space-y-5"
          >
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2.5">
                <div
                  className="h-9 w-9 rounded-xl flex items-center justify-center text-white"
                  style={{
                    background: `linear-gradient(135deg, ${cfg.accent1}, ${cfg.accent2}, ${cfg.accent3})`,
                  }}
                >
                  <Paintbrush className="h-4 w-4" />
                </div>
                <div>
                  <h2
                    className="text-lg font-display font-bold"
                    style={{ color: 'var(--text-primary)' }}
                  >
                    Custom Theme Studio
                  </h2>
                  <p className="text-xs" style={{ color: 'var(--text-muted)' }}>
                    Design your own prism palette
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

            {/* Live Gradient Preview */}
            <div
              className="h-16 rounded-2xl border flex items-center justify-center font-display font-bold text-white shadow-lg"
              style={{
                background: `linear-gradient(110deg, ${cfg.accent1}, ${cfg.accent2}, ${cfg.accent3})`,
                borderColor: 'rgba(255,255,255,0.18)',
              }}
            >
              Live Prism Gradient Preview
            </div>

            <div className="grid grid-cols-2 gap-3">
              {[
                { key: 'accent1', label: 'Primary Accent' },
                { key: 'accent2', label: 'Secondary Accent' },
                { key: 'accent3', label: 'Highlight Accent' },
                { key: 'bgBase', label: 'Canvas Color' },
              ].map((item) => (
                <label
                  key={item.key}
                  className="rounded-xl p-3 border flex items-center justify-between cursor-pointer"
                  style={{
                    background: 'var(--bg-input)',
                    borderColor: 'var(--border-subtle)',
                  }}
                >
                  <span
                    className="text-xs font-medium"
                    style={{ color: 'var(--text-secondary)' }}
                  >
                    {item.label}
                  </span>
                  <input
                    type="color"
                    value={cfg[item.key]}
                    onChange={(e) => {
                      const val = e.target.value
                      setCfg((prev) => ({ ...prev, [item.key]: val }))
                    }}
                    className="h-7 w-10 rounded border-0 bg-transparent cursor-pointer"
                  />
                </label>
              ))}
            </div>

            <div className="flex items-center justify-between rounded-xl p-3 border" style={{ background: 'var(--bg-input)', borderColor: 'var(--border-subtle)' }}>
              <span className="text-xs font-semibold" style={{ color: 'var(--text-secondary)' }}>
                Base Surface Mode
              </span>
              <div className="flex gap-2">
                {[
                  { label: 'Dark Glass', isLight: false, bg: '#070913' },
                  { label: 'Light Frost', isLight: true, bg: '#eef2f9' },
                ].map((opt) => (
                  <button
                    key={opt.label}
                    type="button"
                    onClick={() =>
                      setCfg((prev) => ({
                        ...prev,
                        isLight: opt.isLight,
                        bgBase: opt.bg,
                      }))
                    }
                    className="rounded-lg px-3 py-1.5 text-xs font-semibold border cursor-pointer"
                    style={{
                      background:
                        cfg.isLight === opt.isLight
                          ? 'var(--bg-card-hover)'
                          : 'var(--bar-track)',
                      borderColor:
                        cfg.isLight === opt.isLight
                          ? 'var(--accent-2)'
                          : 'var(--border-subtle)',
                      color: 'var(--text-primary)',
                    }}
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
            </div>

            <div className="flex justify-end gap-2">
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
                whileTap={{ scale: 0.96 }}
                className="rounded-xl px-5 py-2 text-sm font-semibold text-white flex items-center gap-2 shadow-lg cursor-pointer"
                style={{
                  background: `linear-gradient(110deg, ${cfg.accent1}, ${cfg.accent2}, ${cfg.accent3})`,
                }}
              >
                <Check className="h-4 w-4" />
                <span>Apply Custom Theme</span>
              </motion.button>
            </div>
          </motion.form>
        </motion.div>
      )}
    </AnimatePresence>
  )
}

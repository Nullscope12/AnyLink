import { useState, useRef, useEffect } from 'react'
import { motion, AnimatePresence } from 'framer-motion'
import { Palette, Check, Sparkles, Paintbrush } from 'lucide-react'
import { THEME_LIST, THEMES, buildCustomTheme } from '../themes'

export default function ThemeSelector({
  activeTheme,
  customThemeConfig,
  onChangeTheme,
  onOpenStudio,
}) {
  const [open, setOpen] = useState(false)
  const containerRef = useRef(null)
  const customObj = buildCustomTheme(customThemeConfig)
  const allThemes = [...THEME_LIST, customObj]
  const current =
    activeTheme === 'custom'
      ? customObj
      : THEMES[activeTheme] || THEMES['obsidian-prism']

  useEffect(() => {
    const onDocClick = (e) => {
      if (containerRef.current && !containerRef.current.contains(e.target)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDocClick)
    return () => document.removeEventListener('mousedown', onDocClick)
  }, [])

  return (
    <div className="relative" ref={containerRef}>
      <motion.button
        whileHover={{ scale: 1.03 }}
        whileTap={{ scale: 0.96 }}
        onClick={() => setOpen((v) => !v)}
        className="glass-card flex items-center gap-2.5 rounded-xl px-3.5 py-2 text-sm font-medium cursor-pointer"
        style={{ color: 'var(--text-primary)' }}
        title="Switch Theme"
      >
        <span className="flex items-center -space-x-1">
          {current.swatches.slice(1).map((color, i) => (
            <span
              key={i}
              className="h-3 w-3 rounded-full ring-1 ring-black/30"
              style={{ backgroundColor: color }}
            />
          ))}
        </span>
        <span className="hidden sm:inline">{current.name}</span>
        <Palette className="h-4 w-4 opacity-75" />
      </motion.button>

      <AnimatePresence>
        {open && (
          <motion.div
            initial={{ opacity: 0, y: 10, scale: 0.95 }}
            animate={{ opacity: 1, y: 0, scale: 1 }}
            exit={{ opacity: 0, y: 8, scale: 0.95 }}
            transition={{ type: 'spring', stiffness: 420, damping: 28 }}
            className="glass-panel absolute right-0 mt-2.5 w-72 rounded-2xl p-2.5 shadow-2xl z-50"
            style={{ boxShadow: '0 24px 48px rgba(0,0,0,0.45)' }}
          >
            <div
              className="flex items-center gap-1.5 px-2.5 py-1.5 text-xs font-semibold uppercase tracking-wider"
              style={{ color: 'var(--text-muted)' }}
            >
              <Sparkles className="h-3.5 w-3.5" />
              Select Theme
            </div>
            <div className="mt-1 space-y-1">
              {allThemes.map((theme) => {
                const isSelected = theme.id === activeTheme
                return (
                  <motion.button
                    key={theme.id}
                    whileHover={{ x: 3 }}
                    whileTap={{ scale: 0.98 }}
                    onClick={() => {
                      onChangeTheme(theme.id)
                      setOpen(false)
                    }}
                    className="w-full flex items-center justify-between rounded-xl px-3 py-2 text-left transition-colors cursor-pointer"
                    style={{
                      background: isSelected ? 'var(--bg-card-hover)' : 'transparent',
                      border: isSelected
                        ? '1px solid var(--border-strong)'
                        : '1px solid transparent',
                    }}
                  >
                    <div className="flex items-center gap-3">
                      <div
                        className="h-8 w-8 rounded-lg flex items-center justify-center shadow-inner relative overflow-hidden border"
                        style={{
                          background: theme.swatches[0],
                          borderColor: 'rgba(255,255,255,0.14)',
                        }}
                      >
                        <div
                          className="h-5 w-5 rounded-full blur-[2px]"
                          style={{
                            background: `linear-gradient(135deg, ${theme.swatches[1]}, ${theme.swatches[2]}, ${theme.swatches[3]})`,
                          }}
                        />
                      </div>
                      <div>
                        <div
                          className="text-sm font-semibold leading-tight"
                          style={{ color: 'var(--text-primary)' }}
                        >
                          {theme.name}
                        </div>
                        <div
                          className="text-xs mt-0.5"
                          style={{ color: 'var(--text-secondary)' }}
                        >
                          {theme.tagline}
                        </div>
                      </div>
                    </div>

                    {isSelected && (
                      <motion.div
                        layoutId="active-theme-check"
                        className="h-6 w-6 rounded-full prism-gradient-bg flex items-center justify-center text-white shadow"
                      >
                        <Check className="h-3.5 w-3.5" />
                      </motion.div>
                    )}
                  </motion.button>
                )
              })}
            </div>

            <div className="mt-2 pt-2 border-t" style={{ borderColor: 'var(--border-subtle)' }}>
              <button
                type="button"
                onClick={() => {
                  setOpen(false)
                  onOpenStudio()
                }}
                className="w-full flex items-center justify-center gap-2 rounded-xl py-2 text-xs font-semibold prism-gradient-bg text-white shadow cursor-pointer"
              >
                <Paintbrush className="h-3.5 w-3.5" />
                <span>Open Theme Studio</span>
              </button>
            </div>
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  )
}

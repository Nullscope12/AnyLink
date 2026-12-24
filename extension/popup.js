const API = 'http://127.0.0.1:8765'
const urlInput = document.getElementById('urlInput')
const statusEl = document.getElementById('status')
const msgEl = document.getElementById('msg')

chrome.tabs.query({ active: true, currentWindow: true }, (tabs) => {
  if (tabs[0]?.url) urlInput.value = tabs[0].url
})

fetch(`${API}/api/health`)
  .then((r) => (r.ok ? 'Engine Online' : 'Offline'))
  .then((txt) => { statusEl.textContent = txt })
  .catch(() => { statusEl.textContent = 'Start AnyLink App' })

async function trigger(mode) {
  const url = urlInput.value.trim()
  if (!url) return
  msgEl.textContent = 'Sending...'
  try {
    const res = await fetch(`${API}/api/downloads`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url, mode }),
    })
    if (res.ok) {
      msgEl.style.color = '#10b981'
      msgEl.textContent = mode === 'audio_mp3' ? 'MP3 queued!' : 'Download started!'
    } else {
      const err = await res.json().catch(() => ({}))
      msgEl.style.color = '#fb7185'
      msgEl.textContent = err.detail || 'Could not queue link'
    }
  } catch {
    msgEl.style.color = '#fbbf24'
    msgEl.textContent = 'AnyLink server is not running'
  }
}

document.getElementById('btnVideo').addEventListener('click', () => trigger('video'))
document.getElementById('btnMp3').addEventListener('click', () => trigger('audio_mp3'))
document.getElementById('btnOpen').addEventListener('click', () => {
  chrome.tabs.create({ url: API })
})

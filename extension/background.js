const ANYLINK_API = 'http://127.0.0.1:8765'

chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.create({
    id: 'anylink-download-video',
    title: 'Download with AnyLink',
    contexts: ['link', 'page', 'video', 'audio'],
  })
  chrome.contextMenus.create({
    id: 'anylink-download-mp3',
    title: 'Extract MP3 with AnyLink',
    contexts: ['link', 'page', 'video', 'audio'],
  })
})

async function sendToAnyLink(url, mode) {
  try {
    const res = await fetch(`${ANYLINK_API}/api/downloads`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url, mode }),
    })
    if (res.ok) {
      chrome.action.setBadgeText({ text: 'OK' })
      chrome.action.setBadgeBackgroundColor({ color: '#10b981' })
    } else {
      chrome.action.setBadgeText({ text: 'ERR' })
      chrome.action.setBadgeBackgroundColor({ color: '#f43f5e' })
    }
  } catch {
    chrome.action.setBadgeText({ text: 'OFF' })
    chrome.action.setBadgeBackgroundColor({ color: '#f59e0b' })
  }
  setTimeout(() => chrome.action.setBadgeText({ text: '' }), 2500)
}

chrome.contextMenus.onClicked.addListener((info, tab) => {
  const targetUrl = info.linkUrl || info.srcUrl || info.pageUrl || tab?.url
  if (!targetUrl) return
  const mode = info.menuItemId === 'anylink-download-mp3' ? 'audio_mp3' : 'video'
  sendToAnyLink(targetUrl, mode)
})

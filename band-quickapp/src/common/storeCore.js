// Pure logic helpers for index sorting, filtering, tag extraction, and note validation.

export const NOTES_DIR = 'internal://files/notes'
export const INDEX_STORAGE_KEY = 'bandnotes_index_v1'
export const PREFS_STORAGE_KEY = 'bandnotes_prefs_v1'
export const STATUS_STORAGE_KEY = 'bandnotes_sync_status_v1'

export function noteFileUri(id) {
  const safeId = String(id || '').replace(/[^a-zA-Z0-9_-]/g, '_')
  return `${NOTES_DIR}/${safeId}.json`
}

export function sortNotes(list) {
  const arr = Array.isArray(list) ? list.slice() : []
  arr.sort((a, b) => {
    const pinDiff = (b.pin ? 1 : 0) - (a.pin ? 1 : 0)
    if (pinDiff !== 0) return pinDiff
    const timeDiff = (b.updatedAt || 0) - (a.updatedAt || 0)
    if (timeDiff !== 0) return timeDiff
    const ta = String(a.title || '')
    const tb = String(b.title || '')
    return ta < tb ? -1 : (ta > tb ? 1 : 0)
  })
  return arr
}

export function extractTags(list) {
  const seen = {}
  const tags = []
  const arr = Array.isArray(list) ? list : []
  for (let i = 0; i < arr.length; i++) {
    const tag = String(arr[i].tag || '').trim()
    if (tag && !seen[tag]) {
      seen[tag] = true
      tags.push(tag)
    }
  }
  tags.sort((a, b) => (a < b ? -1 : (a > b ? 1 : 0)))
  return tags
}

export function filterNotes(list, activeFilter) {
  const sorted = sortNotes(list)
  if (!activeFilter || activeFilter === '__ALL__') {
    return sorted
  }
  if (activeFilter === '__PIN__') {
    return sorted.filter(item => !!item.pin)
  }
  return sorted.filter(item => String(item.tag || '').trim() === activeFilter)
}

export function upsertIndexEntry(list, entry) {
  const arr = Array.isArray(list) ? list.slice() : []
  const normalized = {
    id: String(entry.id || ''),
    title: String(entry.title || 'Không tiêu đề'),
    tag: String(entry.tag || '').trim(),
    pin: entry.pin ? 1 : 0,
    hash: String(entry.hash || ''),
    updatedAt: Number(entry.updatedAt || 0),
    chars: Number(entry.chars || 0),
    bytes: Number(entry.bytes || 0)
  }
  if (!normalized.id) return sortNotes(arr)

  let replaced = false
  for (let i = 0; i < arr.length; i++) {
    if (arr[i].id === normalized.id) {
      arr[i] = normalized
      replaced = true
      break
    }
  }
  if (!replaced) {
    arr.push(normalized)
  }
  return sortNotes(arr)
}

export function removeIndexEntry(list, id) {
  const arr = Array.isArray(list) ? list : []
  return arr.filter(item => item.id !== id)
}

export function computeStorageStats(list) {
  const arr = Array.isArray(list) ? list : []
  let totalBytes = 0
  let totalChars = 0
  let pinnedCount = 0
  for (let i = 0; i < arr.length; i++) {
    totalBytes += Number(arr[i].bytes || 0)
    totalChars += Number(arr[i].chars || 0)
    if (arr[i].pin) pinnedCount++
  }
  return {
    count: arr.length,
    pinnedCount,
    totalBytes,
    totalChars
  }
}

export function buildManifestItems(list) {
  const arr = Array.isArray(list) ? list : []
  return arr.map(item => ({
    id: item.id,
    hash: item.hash || '',
    pin: item.pin ? 1 : 0,
    tag: item.tag || '',
    updatedAt: item.updatedAt || 0
  }))
}

// Normalizes either v2 block documents ({ v: 2, b: [...] }) or legacy v1 ({ p: [...] })
// into flat, LVGL-friendly block objects with precomputed cell widths for Band 9/10/11.
export function normalizeReaderBlocks(doc) {
  if (!doc || typeof doc !== 'object') return []

  if (Array.isArray(doc.b)) {
    const out = []
    for (let i = 0; i < doc.b.length; i++) {
      const raw = doc.b[i]
      if (!raw || typeof raw !== 'object') continue
      const t = String(raw.t || 'p')

      if (t === 'table') {
        const headers = Array.isArray(raw.h) ? raw.h : []
        const rows = Array.isArray(raw.r) ? raw.r : []
        const widths = Array.isArray(raw.w) ? raw.w : []
        let colCount = headers.length
        for (let r = 0; r < rows.length; r++) {
          if (Array.isArray(rows[r]) && rows[r].length > colCount) {
            colCount = rows[r].length
          }
        }
        if (colCount === 0) continue

        const colW = []
        let totalW = 0
        for (let c = 0; c < colCount; c++) {
          const wVal = Number(widths[c])
          const safeW = !isNaN(wVal) && wVal >= 44 ? Math.min(150, wVal) : 72
          colW.push(safeW)
          totalW += safeW
        }

        const hc = []
        for (let c = 0; c < colCount; c++) {
          hc.push({
            txt: String(headers[c] !== undefined ? headers[c] : ''),
            w: colW[c],
            tw: Math.max(32, colW[c] - 8)
          })
        }

        const rc = []
        for (let r = 0; r < rows.length; r++) {
          const srcRow = Array.isArray(rows[r]) ? rows[r] : []
          const cells = []
          for (let c = 0; c < colCount; c++) {
            cells.push({
              txt: String(srcRow[c] !== undefined ? srcRow[c] : ''),
              w: colW[c],
              tw: Math.max(32, colW[c] - 8)
            })
          }
          rc.push({
            alt: r % 2 === 1 ? 1 : 0,
            cells
          })
        }

        out.push({
          t: 'table',
          tw: Math.max(174, totalW),
          wide: totalW > 174 ? 1 : 0,
          hc,
          rc
        })
        continue
      }

      if (t === 'hr') {
        out.push({ t: 'hr' })
        continue
      }

      out.push({
        t,
        x: String(raw.x !== undefined ? raw.x : ''),
        l: String(raw.l !== undefined ? raw.l : ''),
        m: String(raw.m !== undefined ? raw.m : (t === 'li' ? '•' : '')),
        i: Number(raw.i || 0) > 0 ? 1 : 0,
        c: Number(raw.c || 0) ? 1 : 0
      })
    }
    return out
  }

  if (Array.isArray(doc.p)) {
    const out = []
    for (let i = 0; i < doc.p.length; i++) {
      out.push({
        t: 'p',
        x: String(doc.p[i] !== undefined ? doc.p[i] : ''),
        l: '',
        m: '',
        i: 0,
        c: 0
      })
    }
    return out
  }

  return []
}

// Classifies Xiaomi Vela device viewport into:
// - 'pill'   : Smart Band 9/10/11 (192x490, 212x520, aspect >= 1.7)
// - 'rect'   : Redmi Watch / Band Pro (336x480, 390x450, 1.15 <= aspect < 1.7)
// - 'circle' : Xiaomi Watch S1 Pro / S2 / S3 / S4 (466x466, 480x480, screenShape==='circle' or aspect < 1.15)
export function classifyScreenMode(info) {
  if (!info || typeof info !== 'object') return 'pill'
  const shape = String(info.screenShape || '').toLowerCase()
  if (shape === 'circle' || shape === 'round') return 'circle'
  const w = Number(info.windowWidth || info.screenWidth || 0)
  const h = Number(info.windowHeight || info.screenHeight || 0)
  if (w > 0 && h > 0) {
    const aspect = h / w
    if (aspect < 1.15) return 'circle'
    if (aspect < 1.7) return 'rect'
  }
  return 'pill'
}

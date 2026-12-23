import interconnect from '@system.interconnect'
import vibrator from '@system.vibrator'
import { decodeBase64ToUint8Array, utf8BytesToString } from './base64'
import { buildManifestItems, computeStorageStats } from './storeCore'
import {
  loadIndex,
  saveNoteDocument,
  updateNoteMeta,
  deleteNoteDocument,
  clearAllNotes,
  saveSyncStatus
} from './noteStore'

const APP_VERSION = '1.3.0'
const _root = typeof globalThis !== 'undefined' ? globalThis : {}
const _shared = _root.__bandnotesBridgeState || (_root.__bandnotesBridgeState = {
  conn: null,
  uploadSession: null,
  listeners: []
})

function emitChange(eventName, detail) {
  const listeners = _shared.listeners
  for (let i = 0; i < listeners.length; i++) {
    try {
      listeners[i](eventName, detail || {})
    } catch (e) {
      // Ignore individual UI listener error.
    }
  }
}

export function subscribeSyncEvents(listener) {
  if (typeof listener !== 'function') return () => {}
  const listeners = _shared.listeners
  if (listeners.indexOf(listener) === -1) {
    listeners.push(listener)
  }
  return () => {
    const idx = listeners.indexOf(listener)
    if (idx >= 0) listeners.splice(idx, 1)
  }
}

// CRITICAL on Xiaomi Vela OS: conn.send({ data }) MUST receive a plain JS Object (NOT a JSON string)!
function sendReply(obj) {
  if (!_shared.conn) return
  try {
    _shared.conn.send({
      data: obj,
      fail: (err, code) => {
        console.error('[BandNotes] interconnect send fail', code, err)
      }
    })
  } catch (e) {
    console.error('[BandNotes] interconnect send exception', e)
  }
}

function vibrateShort() {
  try {
    vibrator.vibrate({ mode: 'short' })
  } catch (e) {
    // Ignore vibrator errors on simulator.
  }
}

function handleMessage(rawData) {
  let msg = rawData
  if (typeof rawData === 'string') {
    try {
      msg = JSON.parse(rawData)
    } catch (e) {
      return
    }
  }
  if (!msg || typeof msg !== 'object' || !msg.cmd) return

  const cmd = msg.cmd

  if (cmd === 'ping') {
    loadIndex().then(index => {
      const stats = computeStorageStats(index)
      saveSyncStatus({ connected: true, lastEvent: 'Đã kết nối điện thoại' })
      sendReply({
        cmd: 'pong',
        version: APP_VERSION,
        count: stats.count,
        totalBytes: stats.totalBytes
      })
      emitChange('status', { connected: true })
    })
    return
  }

  if (cmd === 'manifest_req') {
    loadIndex().then(index => {
      saveSyncStatus({ connected: true, lastEvent: 'Đang đối chiếu...' })
      sendReply({
        cmd: 'manifest_res',
        version: APP_VERSION,
        items: buildManifestItems(index)
      })
      emitChange('status', { connected: true })
    })
    return
  }

  if (cmd === 'doc_start') {
    const totalChunks = Math.max(0, Number(msg.totalChunks || 0))
    _shared.uploadSession = {
      id: String(msg.id || ''),
      title: String(msg.title || 'Không tiêu đề'),
      tag: String(msg.tag || '').trim(),
      pin: msg.pin ? 1 : 0,
      hash: String(msg.hash || ''),
      updatedAt: Number(msg.updatedAt || 0),
      chars: Number(msg.chars || 0),
      totalBytes: Number(msg.totalBytes || 0),
      totalChunks,
      received: 0,
      chunks: new Array(totalChunks)
    }
    saveSyncStatus({ connected: true, lastEvent: `Đang nhận: ${_shared.uploadSession.title}` })
    sendReply({ cmd: 'doc_ready', id: _shared.uploadSession.id })
    emitChange('progress', { title: _shared.uploadSession.title, received: 0, total: totalChunks })
    return
  }

  if (cmd === 'doc_chunk') {
    const uploadSession = _shared.uploadSession
    if (!uploadSession || uploadSession.id !== String(msg.id || '')) return
    const idx = Number(msg.index)
    if (idx >= 0 && idx < uploadSession.totalChunks) {
      if (uploadSession.chunks[idx] === undefined) {
        uploadSession.received++
      }
      uploadSession.chunks[idx] = String(msg.data || '')
      sendReply({ cmd: 'chunk_ack', id: uploadSession.id, index: idx })
      emitChange('progress', {
        title: uploadSession.title,
        received: uploadSession.received,
        total: uploadSession.totalChunks
      })
    }
    return
  }

  if (cmd === 'doc_commit') {
    if (!_shared.uploadSession || _shared.uploadSession.id !== String(msg.id || '')) {
      sendReply({ cmd: 'doc_error', id: String(msg.id || ''), reason: 'no_session' })
      return
    }
    const session = _shared.uploadSession
    _shared.uploadSession = null

    for (let i = 0; i < session.totalChunks; i++) {
      if (typeof session.chunks[i] !== 'string') {
        sendReply({ cmd: 'doc_error', id: session.id, reason: `missing_chunk_${i}` })
        return
      }
    }

    try {
      const b64 = session.chunks.join('')
      const rawBytes = b64.length > 0 ? decodeBase64ToUint8Array(b64) : null
      const jsonStr = rawBytes ? utf8BytesToString(rawBytes) : '{"p":[]}'
      const body = JSON.parse(jsonStr)
      const itemCount = Array.isArray(body.b)
        ? body.b.length
        : (Array.isArray(body.p) ? body.p.length : 0)

      saveNoteDocument({
        id: session.id,
        title: session.title,
        tag: session.tag,
        pin: session.pin,
        hash: session.hash,
        updatedAt: session.updatedAt,
        chars: session.chars,
        bytes: session.totalBytes || (rawBytes ? rawBytes.byteLength : 0)
      }, body, rawBytes).then(() => {
        const now = Math.floor(Date.now() / 1000)
        saveSyncStatus({ connected: true, lastSyncAt: now, lastEvent: `Đã lưu: ${session.title}` })
        sendReply({ cmd: 'doc_done', id: session.id, count: itemCount })
        emitChange('notes_updated', { id: session.id })
      }).catch(err => {
        sendReply({ cmd: 'doc_error', id: session.id, reason: String(err.message || 'write_failed') })
      })
    } catch (e) {
      sendReply({ cmd: 'doc_error', id: session.id, reason: 'decode_failed' })
    }
    return
  }

  if (cmd === 'doc_meta') {
    const id = String(msg.id || '')
    if (!id) return
    updateNoteMeta({
      id,
      title: msg.title,
      tag: msg.tag,
      pin: msg.pin,
      hash: msg.hash,
      updatedAt: msg.updatedAt
    }).then(() => {
      const now = Math.floor(Date.now() / 1000)
      saveSyncStatus({ connected: true, lastSyncAt: now, lastEvent: 'Đã cập nhật nhãn/ghim' })
      sendReply({ cmd: 'meta_done', id })
      emitChange('notes_updated', { id })
    })
    return
  }

  if (cmd === 'doc_delete') {
    const id = String(msg.id || '')
    if (!id) return
    deleteNoteDocument(id).then(() => {
      const now = Math.floor(Date.now() / 1000)
      saveSyncStatus({ connected: true, lastSyncAt: now, lastEvent: 'Đã xóa ghi chú' })
      sendReply({ cmd: 'delete_done', id })
      emitChange('notes_updated', { id })
    })
    return
  }

  if (cmd === 'sync_complete') {
    const now = Math.floor(Date.now() / 1000)
    const count = Number(msg.syncedCount || 0)
    saveSyncStatus({ connected: true, lastSyncAt: now, lastEvent: `Đồng bộ xong (${count} thay đổi)` })
    if (count > 0) vibrateShort()
    sendReply({ cmd: 'sync_ack' })
    emitChange('sync_complete', { count })
    return
  }

  if (cmd === 'clear_all') {
    clearAllNotes().then(() => {
      const now = Math.floor(Date.now() / 1000)
      saveSyncStatus({ connected: true, lastSyncAt: now, lastEvent: 'Đã xóa toàn bộ' })
      sendReply({ cmd: 'clear_done' })
      emitChange('notes_updated', { cleared: true })
    })
  }
}

export function initInterconnect() {
  try {
    if (!_shared.conn) {
      _shared.conn = interconnect.instance()
    }
    const conn = _shared.conn
    conn.getReadyState({
      success: data => {
        const isOpen = !!(data && data.status === 1)
        saveSyncStatus({ connected: isOpen })
        emitChange('status', { connected: isOpen })
      }
    })
    conn.onopen = () => {
      saveSyncStatus({ connected: true, lastEvent: 'Đã kết nối điện thoại' })
      emitChange('status', { connected: true })
    }
    conn.onclose = () => {
      _shared.uploadSession = null
      saveSyncStatus({ connected: false, lastEvent: 'Đã ngắt kết nối' })
      emitChange('status', { connected: false })
    }
    conn.onerror = () => {
      _shared.uploadSession = null
      saveSyncStatus({ connected: false, lastEvent: 'Lỗi kết nối BLE' })
      emitChange('status', { connected: false })
    }
    conn.onmessage = evt => {
      handleMessage(evt && evt.data !== undefined ? evt.data : evt)
    }
  } catch (e) {
    // Allow graceful fallback if simulator lacks interconnect.
  }
  return _shared.conn
}

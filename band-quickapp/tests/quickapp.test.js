import test from 'node:test'
import assert from 'node:assert/strict'
import {
  decodeBase64ToUint8Array,
  decodeBase64ToUtf8
} from '../src/common/base64.js'
import {
  sortNotes,
  extractTags,
  filterNotes,
  upsertIndexEntry,
  removeIndexEntry,
  computeStorageStats,
  buildManifestItems,
  normalizeReaderBlocks,
  classifyScreenMode
} from '../src/common/storeCore.js'

test('decodeBase64ToUtf8 handles Vietnamese text and emojis accurately', () => {
  const sample = JSON.stringify({
    id: 'n_1',
    p: [
      'Xin chào Xiaomi Smart Band 11! Đây là văn bản tiếng Việt có dấu đầy đủ: ăâđêôơư ĂÂĐÊÔƠƯ.',
      'Ghi chú nhanh ★ • ☐ ☑ 🚀'
    ]
  })
  const b64 = Buffer.from(sample, 'utf8').toString('base64')
  const decoded = decodeBase64ToUtf8(b64)
  assert.equal(decoded, sample)
})

test('decodeBase64ToUint8Array handles padding variants', () => {
  for (const text of ['', 'a', 'ab', 'abc', 'abcd', 'Tiếng Việt']) {
    const expected = Buffer.from(text, 'utf8')
    const actual = decodeBase64ToUint8Array(expected.toString('base64'))
    assert.deepEqual(Buffer.from(actual), expected)
  }
})

test('storeCore sorts pinned notes first, then by updatedAt descending', () => {
  const list = [
    { id: '1', title: 'Old normal', tag: 'Work', pin: 0, updatedAt: 100 },
    { id: '2', title: 'New normal', tag: 'Life', pin: 0, updatedAt: 500 },
    { id: '3', title: 'Old pinned', tag: 'Work', pin: 1, updatedAt: 50 },
    { id: '4', title: 'New pinned', tag: '', pin: 1, updatedAt: 300 }
  ]
  const sorted = sortNotes(list)
  assert.deepEqual(sorted.map(x => x.id), ['4', '3', '2', '1'])
})

test('storeCore extracts unique sorted tags and filters correctly', () => {
  const list = [
    { id: '1', title: 'A', tag: 'Học tập', pin: 1, updatedAt: 20, bytes: 120, chars: 80 },
    { id: '2', title: 'B', tag: 'Công việc', pin: 0, updatedAt: 30, bytes: 200, chars: 150 },
    { id: '3', title: 'C', tag: 'Học tập', pin: 0, updatedAt: 10, bytes: 90, chars: 60 }
  ]
  assert.deepEqual(extractTags(list), ['Công việc', 'Học tập'])
  assert.deepEqual(filterNotes(list, '__PIN__').map(x => x.id), ['1'])
  assert.deepEqual(filterNotes(list, 'Học tập').map(x => x.id), ['1', '3'])

  const stats = computeStorageStats(list)
  assert.deepEqual(stats, { count: 3, pinnedCount: 1, totalBytes: 410, totalChars: 290 })
  assert.equal(buildManifestItems(list).length, 3)

  const updated = upsertIndexEntry(list, { id: '2', title: 'B2', tag: 'Cá nhân', pin: 1, updatedAt: 40 })
  assert.equal(updated[0].id, '2')
  const removed = removeIndexEntry(updated, '1')
  assert.equal(removed.length, 2)
})

test('normalizeReaderBlocks handles v2 Markdown blocks, tables, and legacy v1 paragraphs', () => {
  const v2 = {
    v: 2,
    id: 'n_bio',
    b: [
      { t: 'h1', x: 'Ôn tập Sinh 12' },
      { t: 'todo', c: 1, x: 'Học xong chương 1' },
      { t: 'table', h: ['Giao tử', '1/4 AB', '1/4 Ab'], r: [['1/2 aB', '1/8 AaBB', '1/8 AaBb']], w: [80, 72, 72] },
      { t: 'hr' }
    ]
  }
  const blocks = normalizeReaderBlocks(v2)
  assert.equal(blocks.length, 4)
  assert.equal(blocks[0].t, 'h1')
  assert.equal(blocks[1].c, 1)
  assert.equal(blocks[2].t, 'table')
  assert.equal(blocks[2].tw, 224)
  assert.equal(blocks[2].wide, 1)
  assert.equal(blocks[2].hc.length, 3)
  assert.equal(blocks[2].hc[0].tw, 72)
  assert.equal(blocks[2].rc[0].cells[1].txt, '1/8 AaBB')
  assert.equal(blocks[3].t, 'hr')

  // Legacy v1 fallback
  const v1Blocks = normalizeReaderBlocks({ id: 'n_old', p: ['Đoạn cũ 1', 'Đoạn cũ 2'] })
  assert.equal(v1Blocks.length, 2)
  assert.equal(v1Blocks[0].t, 'p')
  assert.equal(v1Blocks[0].x, 'Đoạn cũ 1')
})

test('classifyScreenMode distinguishes pill bands, rectangular watches, and circular watches', () => {
  assert.equal(classifyScreenMode({ windowWidth: 192, windowHeight: 490, screenShape: 'rect' }), 'pill')
  assert.equal(classifyScreenMode({ windowWidth: 212, windowHeight: 520, screenShape: 'rect' }), 'pill')
  assert.equal(classifyScreenMode({ windowWidth: 336, windowHeight: 480, screenShape: 'rect' }), 'rect')
  assert.equal(classifyScreenMode({ windowWidth: 466, windowHeight: 466, screenShape: 'circle' }), 'circle')
  assert.equal(classifyScreenMode({ windowWidth: 480, windowHeight: 480 }), 'circle')
  assert.equal(classifyScreenMode(null), 'pill')
})

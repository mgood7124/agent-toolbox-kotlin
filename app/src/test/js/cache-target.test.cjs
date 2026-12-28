// node --test app/src/test/js/cache-target.test.cjs
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')

for (const page of ['chat.html', 'chat_desktop.html']) {
  test(`${page} checks the integer budget before rounding`, () => {
    const html = fs.readFileSync(path.join(__dirname, '../../main/assets', page), 'utf8')
    const fn = html.match(/    function refreshAvgCache\(\) \{[\s\S]*?\n    \}/)
    assert.ok(fn)
    const panelAvgCache = {}, avgCacheNote = { style: {} }, tokenCacheStat = {}
    const context = vm.createContext({ panelAvgCache, avgCacheNote, tokenCacheStat })
    vm.runInContext(fn[0], context)
    for (const [prompt, hit, label, met] of [
      [10000, 9899, '98.99%', false],
      [100000, 98999, '<99.00%', false],
      [10000, 9900, '99.00%', true],
      [10000, 10000, '100.00%', true],
      [1000, 0, '0.00%', false],
      [0, 0, '—', false],
      [1000, -1, '—', false],
      [1000, 1001, '—', false],
    ]) {
      Object.assign(tokenCacheStat, { prompt, hit })
      context.refreshAvgCache()
      assert.equal(panelAvgCache.textContent, label)
      assert.equal(avgCacheNote.textContent.includes('已达 99%'), met)
      if (label === '—') assert.equal(avgCacheNote.style.display, 'none')
    }
  })
}

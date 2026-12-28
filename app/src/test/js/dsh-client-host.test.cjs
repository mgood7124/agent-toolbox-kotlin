// node --test app/src/test/js/dsh-client-host.test.cjs
// 不需要 Android 或 npm 依赖。运行实际垫片和前端，网络与时钟由测试控制。
const test = require('node:test')
const assert = require('node:assert/strict')
const vm = require('node:vm')
const fs = require('node:fs')
const path = require('node:path')
const source = file => fs.readFileSync(path.join(__dirname, '../../main/assets', file), 'utf8')
const flush = () => new Promise(resolve => setImmediate(resolve))

class Element extends EventTarget {
  constructor(tag, text) {
    super()
    this.tag = tag
    this.nodeValue = text
    this.childNodes = []
    this.style = {}
    this.attrs = {}
    this.parentNode = null
  }
  get children() { return this.childNodes.filter(n => n.tag !== '#text') }
  get textContent() { return this.nodeValue ?? this.childNodes.map(n => n.textContent).join('') }
  set textContent(text) { this.nodeValue = text }
  setAttribute(k, v) { this.attrs[k] = String(v) }
  removeAttribute(k) { delete this.attrs[k] }
  remove() { this.parentNode?.removeChild(this) }
  append(node) { this.appendChild(node) }
  appendChild(node) { return this.insertBefore(node, null) }
  insertBefore(node, ref) {
    node.remove()
    const pos = ref ? this.childNodes.indexOf(ref) : this.childNodes.length
    assert.ok(pos >= 0)
    this.childNodes.splice(pos, 0, node)
    node.parentNode = this
    return node
  }
  removeChild(node) {
    assert.equal(node.parentNode, this)
    this.childNodes.splice(this.childNodes.indexOf(node), 1)
    node.parentNode = null
  }
  find(predicate) {
    if (predicate(this)) return this
    for (const node of this.childNodes) {
      const hit = node.find(predicate)
      if (hit) return hit
    }
  }
}

function page() {
  const host = new Element('section')
  const timers = new Map()
  const events = new EventTarget()
  const addTimer = (fn, ms) => { const id = {}; timers.set(id, { fn, ms }); return id }
  const removeTimer = id => timers.delete(id)
  const w = vm.createContext({
    console, location: { hash: '' },
    localStorage: { getItem: k => k.endsWith(':open') ? 'true' : null, setItem() {} },
    document: {
      head: new Element('head'), createElement: t => new Element(t),
      createTextNode: s => new Element('#text', s),
      querySelector: s => s === '[data-dsh-slot="shell.overlay"]' ? host : null,
    },
    addEventListener: events.addEventListener.bind(events),
    removeEventListener: events.removeEventListener.bind(events),
    setInterval: addTimer, clearInterval: removeTimer,
    setTimeout: addTimer, clearTimeout: removeTimer,
  })
  w.window = w
  vm.runInContext(source('dsh/dsh_client_host.js'), w)
  const hub = w.DshUiHost
  hub.declareSlot('shell.overlay')
  return { w, host, hub, timers, at: ms => [...timers.values()].filter(t => t.ms === ms) }
}

test('parent updates preserve keyed state and DOM, dependency cleanup and unregister run once', async () => {
  const { hub, host } = page()
  const R = hub.React, h = R.createElement
  let setText, setOrder
  const trace = []
  class Wrapper extends R.Component { render() { return this.props.children } }
  function Child({ id, dep }) {
    const [text, update] = R.useState(id)
    if (id === 'a') setText = update
    R.useEffect(() => {
      trace.push('+' + id + dep)
      return () => trace.push('-' + id + dep)
    }, [dep])
    return h('b', null, text)
  }
  function Parent() {
    const [order, update] = R.useState(['a', 'b'])
    setOrder = update
    return h(Wrapper, null, order.map(id => h(Child, { key: id, id, dep: order[0] })))
  }
  const unregister = hub.slots.register({ name: 'shell.overlay' }, () => h(Parent))
  const first = host.find(n => n.tag === 'b')
  assert.equal(host.textContent, 'ab')
  setText('typed')
  setText(v => v + '!')
  await flush()
  hub.refresh()
  assert.deepEqual(trace, ['+aa', '+ba'])
  setOrder(['b', 'a'])
  await flush()
  assert.equal(host.textContent, 'btyped!')
  assert.equal(host.find(n => n.tag === 'b' && n.textContent === 'typed!'), first)
  setText('pending')
  unregister()
  unregister()
  await flush()
  assert.deepEqual(trace, ['+aa', '+ba', '-ba', '+bb', '-aa', '+ab', '-bb', '-ab'])
  assert.equal(host.childNodes.length, 0)
  assert.equal(hub.errors().length, 0)
})

test('late declarations retain ownership and cannot revive an unloaded plugin', () => {
  const { w, hub } = page()
  w.__ModuleLoader__.load({ id: 'probe', factory: () => ({
    apply({ slots }) {
      for (const name of ['late', 'later']) {
        slots.inject(name, () => slots.register({ name, id: 'entry' }, () => null))
      }
    },
  }) })
  assert.equal(hub.bootClient('probe').ok, true)
  hub.declareSlot('late')
  assert.equal(hub.slotItems()[0].pluginId, 'probe')
  assert.equal(hub.unload('probe'), 1)
  hub.declareSlot('later')
  assert.equal(hub.slotItems().length, 0)
})

test('plugin refresh and 25s ticks do not duplicate intervals or version checks', async () => {
  const { w, host, hub, at } = page()
  const calls = []
  w.fetch = async (_, init) => {
    const { op } = JSON.parse(init.body)
    calls.push(op)
    const reply = { ok: true, current: 'fixture', sections: {}, engagements: [], items: [] }
    return { json: async () => reply }
  }
  vm.runInContext(source('plugins/dsh-purge/lib/redteam/client.js'), w)
  assert.equal(hub.bootClient('dsh-purge', 'dsh-purge-community').ok, true)
  await flush()
  const count = op => calls.filter(x => x === op).length
  const bar = host.find(n => n.attrs['data-dsh-component'] === 'VersionBar')
  assert.ok(bar)
  assert.ok(host.find(n => n.attrs['data-dsh-component'] === 'RtBoundary')?.children.length)
  for (let i = 0; i < 50; ++i) hub.refresh()
  for (let i = 0; i < 10; ++i) {
    assert.equal(at(25000).length, 1)
    at(25000)[0].fn()
    await flush()
  }
  assert.equal(count('bootstrap'), 1)
  assert.equal(count('version'), 1)
  assert.equal(count('consoleDigest'), 11)
  assert.equal(count('updateCheck'), 0)
  assert.equal(host.find(n => n.attrs['data-dsh-component'] === 'VersionBar'), bar)
  bar.find(n => n.tag === 'button').dispatchEvent(new Event('click'))
  await flush()
  assert.equal(count('updateCheck'), 1)
  hub.setDisabled(['dsh-purge|shell.overlay|redteam-console'])
  assert.equal(at(25000).length, 0)
  assert.equal(host.children.length, 0)
  hub.setDisabled([])
  await flush()
  assert.equal(at(25000).length, 1)
  assert.equal(count('updateCheck'), 1)
  hub.unload('dsh-purge')
  assert.equal(at(25000).length, 0)
  assert.equal(host.children.length, 0)
  assert.equal(hub.errors().length, 0)
})

test('async replies stay on their page, settle out of order and expire without replay', async () => {
  const { w, hub, at, timers } = page()
  const ids = []
  w.fetch = async url => 'native:' + url
  w.DshWebBridge = { dshWebPostAsync(url, body, id) { ids.push(id); return url !== '/busy' } }
  hub.installFetchBridge({ dshWebPost() { assert.fail('sync fallback') } })
  const a = w.fetch('/one'), b = w.fetch('/two')
  const reply = (id, text) => w.__dshWebPostResolve(id, JSON.stringify({ status: 200, body: text }))
  reply('another-page-1', 'wrong')
  reply(ids[1], '2')
  reply(ids[0], '1')
  assert.equal(await (await b).json(), 2)
  assert.equal(await (await a).text(), '1')
  const native = w.fetch('/other')
  w.__dshWebPostResolve(ids[2], '{"code":"no_route"}')
  assert.equal(await native, 'native:/other')
  await assert.rejects(w.fetch('/busy'), /队列已满/)
  const late = w.fetch('/late')
  assert.equal(at(30000).length, 1)
  at(30000)[0].fn()
  await assert.rejects(late, /超时/)
  reply(ids[4], 'late')
  assert.equal(ids.length, 5)
  assert.equal(timers.size, 0)
})

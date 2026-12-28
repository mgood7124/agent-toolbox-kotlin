package com.mcp.browser

/**
 * 对齐 browser-use 的注入脚本集合（WebView 侧）。
 *
 * 约定（别改）：每个脚本都是 IIFE，返回 JSON.stringify 的字符串；
 * 只返回可 JSON 序列化的值（DOM 节点、函数一律转成字符串描述）。
 */
internal object BrowserAlignScripts {

    /** Kotlin 字符串 -> JS 字符串字面量。 */
    private fun jsStr(s: String): String {
        val sb = StringBuilder()
        sb.append(0x22.toChar())
        for (c in s) {
            when (c) {
                0x5c.toChar() -> sb.append(0x5c.toChar()).append(0x5c.toChar())
                0x22.toChar() -> sb.append(0x5c.toChar()).append(0x22.toChar())
                0x0a.toChar() -> sb.append(0x5c.toChar()).append(0x6e.toChar())
                0x0d.toChar() -> sb.append(0x5c.toChar()).append(0x72.toChar())
                0x3c.toChar() -> sb.append(0x5c.toChar()).append("u003c")
                else -> sb.append(c)
            }
        }
        sb.append(0x22.toChar())
        return sb.toString()
    }


    /**
     * 无障碍树重建（对齐 Accessibility.getFullAXTree 的**用途**）。
     *
     * 从常见 ARIA 角色里挑元素，取可达名字（aria-label -> placeholder -> 文本），
     * 算出视口中心坐标。只收有名字的元素——匿名节点对 agent 没有定位价值。
     */
    fun axTree(role: String, max: Int): String = """
(function(){
  var ROLE = ${jsStr(role)};
  var MAX = $max;
  var ROLES = {button: 'button', link: 'a[href]',
    textbox: 'input:not([type=hidden]),textarea,[contenteditable=true]',
    checkbox: 'input[type=checkbox]', radio: 'input[type=radio]',
    combobox: 'select,input[list]', heading: 'h1,h2,h3,h4,h5,h6', img: 'img[alt]'};
  function roleOf(el){
    var r = (el.getAttribute && el.getAttribute('role')) || '';
    if (r) return r;
    var tag = el.tagName ? el.tagName.toLowerCase() : '';
    if (tag === 'a') return 'link';
    if (tag === 'button') return 'button';
    if (tag === 'select') return 'combobox';
    if (tag === 'textarea') return 'textbox';
    if (tag === 'img') return 'img';
    if (/^h[1-6]$/.test(tag)) return 'heading';
    if (tag === 'input') {
      var t = (el.type || 'text').toLowerCase();
      if (t === 'checkbox') return 'checkbox';
      if (t === 'radio') return 'radio';
      if (t === 'submit' || t === 'button') return 'button';
      if (t === 'hidden') return '';
      return 'textbox';
    }
    if (el.isContentEditable) return 'textbox';
    return '';
  }
  function nameOf(el){
    var n = el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('alt') || el.getAttribute('title'));
    if (n && n.trim()) return n.trim();
    var ph = el.getAttribute && el.getAttribute('placeholder');
    if (ph && ph.trim()) return ph.trim();
    return (el.innerText || el.value || '').replace(/\\s+/g, ' ').trim().slice(0, 120);
  }
  function visible(el){
    var r = el.getBoundingClientRect();
    if (r.width < 1 || r.height < 1) return false;
    var st = window.getComputedStyle(el);
    if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
    return r.bottom > -200 && r.top < (window.innerHeight + 200);
  }
  var sel = ROLE ? (ROLES[ROLE] || ('[role=' + ROLE + ']')) : Object.keys(ROLES).map(function(k){return ROLES[k]}).join(',');
  var out = [], seen = 0, nodes = document.querySelectorAll(sel);
  for (var i = 0; i < nodes.length && out.length < MAX; i++){
    var el = nodes[i];
    var role = roleOf(el);
    if (!role) continue;
    if (ROLE && role !== ROLE) continue;
    var nm = nameOf(el);
    if (!nm) continue;
    seen++;
    if (!visible(el)) continue;
    var b = el.getBoundingClientRect();
    out.push({role: role, name: nm, x: Math.round(b.left + b.width/2), y: Math.round(b.top + b.height/2),
      w: Math.round(b.width), h: Math.round(b.height)});
  }
  return JSON.stringify({total_matched: seen, returned: out.length, items: out,
    viewport: {w: window.innerWidth, h: window.innerHeight}});
})()
""".trimIndent()

    /**
     * 按坐标点击（对齐 click_at_xy）。
     *
     * 按真实指针顺序发事件：pointerover -> pointerdown -> mousedown -> pointerup -> mouseup -> click。
     * 少发 mousedown 会让一部分按钮（监听 mousedown 才激活的）没反应。
     */
    fun clickAt(x: Int, y: Int): String = """
(function(){
  var x = $x, y = $y;
  var el = document.elementFromPoint(x, y);
  if (!el) return JSON.stringify({error: '该坐标没有元素（可能已滚出视口）', x: x, y: y});
  var o = {bubbles: true, cancelable: true, clientX: x, clientY: y, view: window, button: 0, buttons: 1};
  function fire(t, type, opts){
    try { t.dispatchEvent(new (type.indexOf('pointer') === 0 ? PointerEvent : MouseEvent)(type, opts)); }
    catch(e){ try { t.dispatchEvent(new MouseEvent(type, opts)); } catch(e2){} }
  }
  fire(el, 'pointerover', o); fire(el, 'pointermove', o);
  fire(el, 'pointerdown', o); fire(el, 'mousedown', o);
  var o2 = {bubbles: true, cancelable: true, clientX: x, clientY: y, view: window, button: 0, buttons: 0};
  fire(el, 'pointerup', o2); fire(el, 'mouseup', o2); fire(el, 'click', o2);
  var tag = (el.tagName || '').toLowerCase();
  var label = (el.innerText || el.value || el.getAttribute('aria-label') || '').replace(/\\s+/g,' ').trim().slice(0, 80);
  return JSON.stringify({clicked: {tag: tag, label: label, x: x, y: y}});
})()
""".trimIndent()

    /**
     * 填输入框（对齐 fill_input）。
     *
     * 用原型上的原生 value setter：React 在实例上装了 getter/setter，直接 el.value = x 会绕过它，
     * onChange 不触发，提交时读到旧值（最常见的「填了但没生效」）。写完补发 input + change。
     */
    fun fillInput(selector: String, text: String, clearFirst: Boolean): String = """
(function(){
  var sel = ${jsStr(selector)};
  var txt = ${jsStr(text)};
  var clear = $clearFirst;
  var el = document.querySelector(sel);
  if (!el) return JSON.stringify({error: '找不到元素: ' + sel,
    candidates: Array.from(document.querySelectorAll('input,textarea,[contenteditable=true]')).slice(0,10)
      .map(function(e){ return (e.id ? '#' + e.id : e.tagName.toLowerCase()) + (e.name ? '[name=' + e.name + ']' : ''); })});
  el.focus();
  try { el.scrollIntoView({block: 'center'}); } catch(e){}
  var proto = (el instanceof HTMLTextAreaElement) ? HTMLTextAreaElement.prototype
            : (el instanceof HTMLInputElement) ? HTMLInputElement.prototype : null;
  var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
  if (desc && desc.set) { desc.set.call(el, clear ? txt : (el.value || '') + txt); }
  else if (el.isContentEditable) { el.textContent = clear ? txt : (el.textContent || '') + txt; }
  else { el.value = clear ? txt : (el.value || '') + txt; }
  el.dispatchEvent(new Event('input', {bubbles: true}));
  el.dispatchEvent(new Event('change', {bubbles: true}));
  var got = String((el.isContentEditable ? el.textContent : el.value) || '');
  return JSON.stringify({filled: {selector: sel, value: got, matches: got === txt}});
})()
""".trimIndent()

    /** 链接清单：标题 + 绝对 href + 是否外链。 */
    fun linkList(filter: String, max: Int, externalOnly: Boolean): String = """
(function(){
  var f = ${jsStr(filter)}.toLowerCase();
  var MAX = $max;
  var ext = $externalOnly;
  var host = location.hostname;
  var out = [], total = 0, seen = {};
  var nodes = document.querySelectorAll('a[href]');
  for (var i = 0; i < nodes.length && out.length < MAX; i++){
    var a = nodes[i];
    var href = a.href || '';
    if (!href || href.indexOf('javascript:') === 0 || href === '#') continue;
    var txt = (a.innerText || a.textContent || '').replace(/\\s+/g,' ').trim().slice(0, 120);
    if (!txt) txt = (a.getAttribute('aria-label') || a.title || '').trim().slice(0, 120);
    total++;
    var isExt = false;
    try { isExt = new URL(href).hostname !== host; } catch(e){}
    if (ext && !isExt) continue;
    if (f && txt.toLowerCase().indexOf(f) < 0 && href.toLowerCase().indexOf(f) < 0) continue;
    if (seen[href]) continue;
    seen[href] = 1;
    var r = a.getBoundingClientRect();
    out.push({text: txt, href: href, external: isExt, visible: r.width > 0 && r.height > 0});
  }
  return JSON.stringify({total: total, returned: out.length, items: out});
})()
""".trimIndent()

    /** iframe 列表：src / 尺寸 / 是否同源。 */
    fun frameList(): String = """
(function(){
  var out = [];
  var nodes = document.querySelectorAll('iframe,frame');
  for (var i = 0; i < nodes.length; i++){
    var f = nodes[i];
    var same = false;
    try { same = !!(f.contentDocument && f.contentDocument.body); } catch(e){ same = false; }
    var r = f.getBoundingClientRect();
    out.push({index: i, src: (f.src || '').slice(0, 300), id: f.id || '', name: f.name || '',
      w: Math.round(r.width), h: Math.round(r.height), same_origin: same});
  }
  return JSON.stringify({count: out.length, frames: out,
    hint: out.length === 0 ? '本页没有 iframe' : '同源 iframe 可切进去操作；跨源只能按坐标点'});
})()
""".trimIndent()

    /** 切进指定 iframe：返回 DOM 是否可达 + 内部元素概况。 */
    fun frameTarget(target: String): String = """
(function(){
  var t = ${jsStr(target)};
  var nodes = Array.from(document.querySelectorAll('iframe,frame'));
  var hit = nodes.find(function(f){ return (f.id && f.id === t) || (f.name && f.name === t)
      || (f.src || '').indexOf(t) >= 0 || (f.getAttribute('class') || '').indexOf(t) >= 0; });
  if (!hit) return JSON.stringify({error: '找不到 iframe: ' + t,
    available: nodes.map(function(f,i){ return {index: i, id: f.id, src: (f.src||'').slice(0,120)}; })});
  var doc = null;
  try { doc = hit.contentDocument; } catch(e){ doc = null; }
  if (!doc || !doc.body) return JSON.stringify({error: '跨源 iframe：DOM 不可访问（同源策略）',
    src: (hit.src || '').slice(0, 200),
    workaround: '跨源 iframe 只能按坐标操作：用 browser_state 拿尺寸，再 browser_click_at'});
  var r = hit.getBoundingClientRect();
  return JSON.stringify({ok: true, iframe: {src: (hit.src||'').slice(0,200), w: Math.round(r.width), h: Math.round(r.height)},
    interactive_inside: doc.querySelectorAll('a,button,input,textarea,select').length,
    note: '后续 evaluate 仍在父文档上下文；操作内部元素请用 (function(){var f=document.querySelector(...);return f.contentDocument...})() 访问'});
})()
""".trimIndent()
}

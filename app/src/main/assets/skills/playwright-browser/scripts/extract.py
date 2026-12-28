#!/usr/bin/env python3
# skill:playwright-browser / script:extract
# 参数顺序: url selector format max_chars
import sys, json

def emit(obj): print(json.dumps(obj, ensure_ascii=False))
def get(i, d=None): return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d
def launch(pw):
    return pw.chromium.launch(headless=True, args=['--single-process','--no-zygote','--no-sandbox','--disable-dev-shm-usage'])

# 页内 JS：把 root 转成 Markdown（简化版）
MD_JS = r'''
(root) => {
  if (!root) return '';
  const lines = [];
  function esc(s){ return (s||'').replace(/\s+/g,' ').trim(); }
  function walk(node){
    if (!node) return;
    const tag = (node.tagName||'').toLowerCase();
    if (['script','style','noscript','svg','iframe'].includes(tag)) return;
    if (node.nodeType === 3){
      const t = esc(node.textContent);
      if (t) lines.push(t);
      return;
    }
    if (tag === 'h1') lines.push('\n# ' + esc(node.textContent) + '\n');
    else if (tag === 'h2') lines.push('\n## ' + esc(node.textContent) + '\n');
    else if (tag === 'h3') lines.push('\n### ' + esc(node.textContent) + '\n');
    else if (tag === 'h4' || tag === 'h5' || tag === 'h6') lines.push('\n#### ' + esc(node.textContent) + '\n');
    else if (tag === 'li'){ lines.push('- ' + esc(node.textContent)); return; }
    else if (tag === 'a'){
      const href = node.getAttribute('href') || '';
      const txt = esc(node.textContent) || href;
      lines.push('[' + txt + '](' + href + ')');
      return;
    }
    else if (tag === 'p' || tag === 'div' || tag === 'section' || tag === 'article'){
      for (const c of node.childNodes) walk(c);
      lines.push('');
      return;
    }
    else if (tag === 'br'){ lines.push(''); return; }
    else if (tag === 'pre'){ lines.push('\n```\n' + (node.innerText||'') + '\n```\n'); return; }
    else if (tag === 'img'){ lines.push('![' + (node.alt||'') + '](' + (node.src||'') + ')'); return; }
    for (const c of node.childNodes) walk(c);
  }
  walk(root);
  return lines.join('\n').replace(/\n{3,}/g,'\n\n').trim();
}
'''

def main():
    url = get(1)
    if not url: emit({'error':'缺少必填参数 url'}); return
    selector = get(2)
    fmt = (get(3, 'markdown') or 'markdown').lower()
    max_chars = int(get(4, '12000'))
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start(); browser = None
    try:
        browser = launch(pw)
        page = browser.new_page()
        page.goto(url, wait_until='load', timeout=30000)
        if selector:
            el = page.query_selector(selector)
            if not el: emit({'error':'未找到元素: ' + selector}); return
            root = el
            md = page.evaluate('(sel) => { const r = document.querySelector(sel); return (' + MD_JS + ')(r); }', selector)
            txt = page.evaluate('(sel) => { const r = document.querySelector(sel); return r ? r.innerText : ""; }', selector)
            html = page.evaluate('(sel) => { const r = document.querySelector(sel); return r ? r.innerHTML : ""; }', selector)
        else:
            md = page.evaluate('() => (' + MD_JS + ')(document.querySelector("article") || document.querySelector("main") || document.body)')
            txt = page.evaluate('() => { const r = document.querySelector("article") || document.querySelector("main") || document.body; return r ? r.innerText : ""; }')
            html = page.evaluate('() => { const r = document.querySelector("article") || document.querySelector("main") || document.body; return r ? r.innerHTML : ""; }')
        if fmt == 'text': content = txt or ''
        elif fmt == 'html': content = html or ''
        else: content = md or ''
        truncated = len(content) > max_chars
        emit({'ok': True, 'title': page.title(), 'url': page.url, 'format': fmt,
              'content': content[:max_chars], 'truncated': truncated, 'total_chars': len(content)})
    except Exception as e:
        emit({'error': repr(e)})
    finally:
        try:
            if browser: browser.close()
        except Exception: pass
        try: pw.stop()
        except Exception: pass

if __name__ == '__main__': main()

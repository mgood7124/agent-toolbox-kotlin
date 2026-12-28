#!/usr/bin/env python3
# skill:browser-use / script:search
# 网页搜索（对齐 search()）：真实浏览器打开搜索引擎并抓结果
# 参数顺序: query engine max_results
import sys, os, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, run_cli, run_json, ensure_chromium, CHROME, CLI, VENV_PY, PORT

from urllib.parse import quote
ENGINES = {
    'bing': 'https://www.bing.com/search?q={q}&setlang=zh-Hans',
    'duckduckgo': 'https://duckduckgo.com/?q={q}',
    'google': 'https://www.google.com/search?q={q}',
    'baidu': 'https://www.baidu.com/s?wd={q}',
}

JS = """(function(){
  const host = location.hostname;
  const out = [];
  const push = (t,u,s) => { if (t && u) out.push({title:t.trim().slice(0,200), url:u, snippet:(s||'').trim().slice(0,300)}); };
  if (host.indexOf('bing') >= 0) {
    document.querySelectorAll('li.b_algo').forEach(li => {
      const a = li.querySelector('h2 a'); if (!a) return;
      const cap = li.querySelector('.b_caption');
      push(a.textContent, a.href, cap ? cap.textContent : li.textContent);
    });
  } else if (host.indexOf('duckduckgo') >= 0) {
    document.querySelectorAll('article[data-testid=result]').forEach(r => {
      const a = r.querySelector('a[data-testid=result-title-a]'); if (!a) return;
      const sn = r.querySelector('[data-result=snippet]');
      push(a.textContent, a.href, sn ? sn.textContent : '');
    });
  } else if (host.indexOf('google') >= 0) {
    document.querySelectorAll('a h3').forEach(h => {
      const a = h.closest('a'); if (!a) return;
      const box = h.closest('div.g') || h.closest('div.MjjYud') || h.parentElement;
      push(h.textContent, a.href, box ? box.textContent : '');
    });
  } else {
    document.querySelectorAll('h3').forEach(h => {
      const a = h.closest('a'); if (!a) return;
      push(h.textContent, a.href, h.parentElement ? h.parentElement.textContent : '');
    });
  }
  return JSON.stringify({engine_host: host, count: out.length, results: out});
})()"""

def main():
    q = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1] else ''
    if not q:
        emit({'error': '缺少必填参数 query'})
        return
    engine = (sys.argv[2] if len(sys.argv) > 2 and sys.argv[2] else 'bing').lower()
    n = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3] != '' else 8
    tmpl = ENGINES.get(engine)
    if not tmpl:
        emit({'error': '不支持的 engine: %s（支持 %s）' % (engine, ', '.join(ENGINES))})
        return
    url = tmpl.format(q=quote(q))
    code = chr(10).join(['new_tab(%s)' % json.dumps(url), 'wait_for_load()',
                         'print(js(%s))' % json.dumps(JS)])
    ok, out, err = run_cli(code, timeout=180)
    if not ok:
        emit({'error': err.strip()[-2000:] or '搜索失败'})
        return
    try:
        data = json.loads(out.strip().splitlines()[-1])
    except Exception:
        emit({'ok': False, 'error': '搜索结果解析失败', 'raw': out.strip()[-2000:]})
        return
    data['results'] = data.get('results', [])[:n]
    data['count'] = len(data['results'])
    data['query'] = q
    data['ok'] = True
    emit(data)

if __name__ == "__main__":
    main()

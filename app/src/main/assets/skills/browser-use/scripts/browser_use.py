#!/usr/bin/env python3
# skill:browser-use / script:browser_use
# 【眼球入口】在 App 内嵌浏览器（9433）里打开 browser-use 的实时镜像：每 1.5 秒取一帧真实 Chromium 截图并刷新
# 参数顺序: port target_url title
import sys, os, json

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)) if '__file__' in globals() else '/data/user/0/com.mcp/files/skills/browser-use/scripts')
from _common import emit, ensure_chromium, run_cli, env, cdp_ready, PORT
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from socketserver import ThreadingMixIn
import threading, subprocess, time, base64, urllib.parse

MIRROR_PORT = int(os.environ.get('BU_MIRROR_PORT', '9433'))
LOG = '/tmp/bu-mirror.log'

def get(i, d=None):
    return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d

def port_open(port):
    import socket
    s = socket.socket()
    s.settimeout(0.5)
    try:
        s.connect(('127.0.0.1', port))
        return True
    except Exception:
        return False
    finally:
        s.close()

def mirror_alive():
    try:
        import urllib.request
        urllib.request.urlopen('http://127.0.0.1:%d/__alive' % MIRROR_PORT, timeout=1).read()
        return True
    except Exception:
        return False

HTML = '''<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>__(TITLE)__</title>
<style>
 html,body{margin:0;height:100%;background:#000;color:#ccc;font:12px/1.3 system-ui,sans-serif;overflow:hidden}
 #bar{position:fixed;top:0;left:0;right:0;z-index:20;display:flex;flex-direction:column;gap:1px;
      padding:4px 8px;background:rgba(20,20,20,.92);border-bottom:1px solid #2a2a2a;backdrop-filter:blur(4px)}
 #bar .row{display:flex;gap:6px;align-items:center;min-height:14px}
 #bar .sub{color:#888;font-size:10px}
 #bar .sub span{white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:100%}
 #ttop{position:fixed;right:12px;bottom:66px;z-index:35;width:38px;height:38px;border-radius:50%;
       background:rgba(30,30,30,.88);color:#7ee787;display:flex;align-items:center;justify-content:center;
       font-size:17px;border:1px solid #333;user-select:none}
 #bar.hide{transform:translateY(-100%)}
 #wrap{position:fixed;inset:0;overflow:hidden;touch-action:none}
 #shot{width:100%;height:100%;object-fit:contain;display:block;image-rendering:auto}
 #hit{position:absolute;inset:0}
 #flash{position:absolute;width:34px;height:34px;margin:-17px 0 0 -17px;border-radius:50%;
        border:2px solid #3fb950;opacity:0;pointer-events:none;transition:opacity .35s}
 #toast{position:fixed;left:50%;bottom:14px;transform:translateX(-50%);z-index:30;
        background:rgba(0,0,0,.8);color:#7ee787;padding:4px 10px;border-radius:12px;font-size:11px;opacity:0;transition:opacity .25s}
 .dot{width:6px;height:6px;border-radius:50%;background:#555}
 #tbtn{position:fixed;right:12px;bottom:16px;z-index:35;width:38px;height:38px;border-radius:50%;
       background:rgba(30,30,30,.88);color:#7ee787;display:flex;align-items:center;justify-content:center;
       font-size:17px;border:1px solid #333;user-select:none}
 #tbar{position:fixed;left:0;right:0;bottom:0;z-index:36;display:none;gap:6px;padding:8px;
       background:rgba(18,18,18,.96);border-top:1px solid #2a2a2a}
 #tbar.show{display:flex}
 #tbar input{flex:1;min-width:0;background:#111;color:#eee;border:1px solid #333;border-radius:6px;padding:6px 8px;font-size:13px}
 #tbar button{background:#222;color:#7ee787;border:1px solid #333;border-radius:6px;padding:0 10px;font-size:13px}
 .dot.on{background:#3fb950;box-shadow:0 0 6px #3fb950}
</style></head><body>
<div id="bar">
  <div class="row"><span class="dot" id="d"></span><b style="color:#7ee787">browser-use</b>
    <span style="flex:1"></span><span id="fps"></span></div>
  <div class="row sub"><span id="meta">connecting…</span></div>
  <div class="row sub"><span id="act"></span></div>
</div>
<div id="wrap"><img id="shot" alt=""><div id="hit"></div><div id="flash"></div></div>
<div id="tbtn">⌨</div>
<div id="ttop">⤒</div>
<div id="tbar"><input id="tinput" placeholder="输入文字后点发送…" autocomplete="off"><button id="tsend">发送</button><button id="tenter">⏎</button><button id="tback">⌫</button></div>
<div id="toast"></div>
<script>
var nat = {w:780, h:437};          // 真实视口尺寸（由 /meta 下发）
var bar = document.getElementById('bar');
var shot = document.getElementById('shot');
var hit = document.getElementById('hit');
var flash = document.getElementById('flash');
var lastTouch = 0;

function toast(msg){
  var t = document.getElementById('toast');
  t.textContent = msg; t.style.opacity = 1;
  clearTimeout(window.__tt);
  window.__tt = setTimeout(function(){ t.style.opacity = 0; }, 1400);
}

// ---- 帧刷新 ----
var n = 0, t0 = Date.now(), stop = false;
function tick(){
  if (stop) return;
  var img = new Image();
  img.onload = function(){
    shot.src = img.src;
    document.getElementById('d').className = 'dot on';
    n++;
    document.getElementById('fps').textContent = n + '帧/' + Math.round((Date.now()-t0)/1000) + 's';
    setTimeout(tick, 250);              // 上一帧落地后再取下一帧，绝不堆积
  };
  img.onerror = function(){
    document.getElementById('d').className = 'dot';
    document.getElementById('fps').textContent = '等待首帧…';
    setTimeout(tick, 800);
  };
  img.src = '/frame.png?t=' + Date.now() + Math.random();
}
tick();
window.addEventListener('error', function(e){ toast('页面错误：' + e.message); });

// ---- 元信息 ----
function refreshMeta(){
  fetch('/meta').then(function(r){ return r.json(); }).then(function(d){
    if (d.w && d.h){ nat.w = d.w; nat.h = d.h; }
    document.getElementById('meta').textContent = (d.title||'') + ' · ' + (d.url||'');
    document.title = 'browser-use · ' + (d.title||'');
  }).catch(function(){});
  fetch('/state').then(function(r){ return r.json(); }).then(function(d){
    document.getElementById('act').textContent = d.action || '';
  }).catch(function(){});
}
refreshMeta(); setInterval(refreshMeta, 2500);

// ---- 触控：单点=点击，长按=长按(0.6s)，拖动>8px=拖拽，双指=捏合 ----
var nat = {w:780, h:437};
var bar = document.getElementById('bar');
var shot = document.getElementById('shot');
var hit = document.getElementById('hit');
var flash = document.getElementById('flash');
var pointers = {};
var gesture = null;          // {mode:'tap'|'drag'|'pinch', ...}
var lastFrameAt = 0;

function toast(msg){
  var t = document.getElementById('toast');
  t.textContent = msg; t.style.opacity = 1;
  clearTimeout(window.__tt);
  window.__tt = setTimeout(function(){ t.style.opacity = 0; }, 1200);
}

// ---- 帧 ----（上一帧落地后再取，绝不堆积）
var n = 0, t0 = Date.now();
function tick(){
  var img = new Image();
  img.onload = function(){
    shot.src = img.src;
    lastFrameAt = Date.now();
    var d = document.getElementById('d');
    d.className = 'dot on';
    n++;
    document.getElementById('fps').textContent = n + 'f/' + Math.round((Date.now()-t0)/1000) + 's';
    fetch('/frame-meta').then(function(r){return r.json();}).then(function(m){
      if (m && m.suspicious) document.getElementById('fps').textContent += ' · 空白区';
    }).catch(function(){});
    setTimeout(tick, 120);
  };
  img.onerror = function(){
    document.getElementById('d').className = 'dot';
    document.getElementById('fps').textContent = '等待首帧…';
    setTimeout(tick, 700);
  };
  img.src = '/frame.png?t=' + Date.now() + Math.random();
}
tick();

// ---- 元信息 ----
function refreshMeta(){
  fetch('/meta').then(function(r){ return r.json(); }).then(function(d){
    if (d.w && d.h){ nat.w = d.w; nat.h = d.h; }
    document.getElementById('meta').textContent = (d.title||'') + ' · ' + (d.url||'');
    document.title = 'browser-use · ' + (d.title||'');
  }).catch(function(){});
  fetch('/state').then(function(r){ return r.json(); }).then(function(d){
    document.getElementById('act').textContent = d.action || '';
  }).catch(function(){});
}
refreshMeta(); setInterval(refreshMeta, 2000);

// ---- 坐标换算：屏幕 → 真实视口（contain 黑边不影响）----
function mapPoint(cx, cy){
  var r = hit.getBoundingClientRect();
  var ratio = Math.min(r.width / nat.w, r.height / nat.h);
  var imgW = nat.w * ratio, imgH = nat.h * ratio;
  var offX = r.left + (r.width - imgW) / 2;
  var offY = r.top + (r.height - imgH) / 2;
  var x = (cx - offX) / ratio;
  var y = (cy - offY) / ratio;
  return { x: Math.max(0, Math.min(nat.w - 1, x)), y: Math.max(0, Math.min(nat.h - 1, y)) };
}
function ping(x, y){
  try {
    var r = hit.getBoundingClientRect();
    var ratio = Math.min(r.width / nat.w, r.height / nat.h);
    var imgW = nat.w * ratio, imgH = nat.h * ratio;
    var offX = r.left + (r.width - imgW) / 2;
    var offY = r.top + (r.height - imgH) / 2;
    flash.style.left = (offX + x * ratio) + 'px';
    flash.style.top  = (offY + y * ratio) + 'px';
    flash.style.opacity = 1;
    setTimeout(function(){ flash.style.opacity = 0; }, 180);
  } catch(e){}
}
function post(fields){
  var body = new URLSearchParams();
  for (var k in fields){ if (fields[k] !== undefined && fields[k] !== null) body.set(k, fields[k]); }
  fetch('/input', { method: 'POST', body: body }).catch(function(){ toast('回传失败'); });
}

hit.addEventListener('pointerdown', function(e){
  hit.setPointerCapture(e.pointerId);
  pointers[e.pointerId] = { x: e.clientX, y: e.clientY };
  var ids = Object.keys(pointers);
  if (ids.length === 1){
    var p = mapPoint(e.clientX, e.clientY);
    gesture = { mode:'tap', x:p.x, y:p.y, t:Date.now() };
    window.__longpress = setTimeout(function(){
      if (gesture && gesture.mode === 'tap'){
        post({action:'touchStart', x:gesture.x, y:gesture.y});
        setTimeout(function(){ post({action:'touchEnd', x:gesture.x, y:gesture.y}); }, 620);
        gesture.mode = 'lp';
        toast('长按');
      }
    }, 550);
  } else if (ids.length === 2){
    var a = pointers[ids[0]], b = pointers[ids[1]];
    var c = mapPoint((a.x+b.x)/2, (a.y+b.y)/2);
    gesture = { mode:'pinch', x:c.x, y:c.y, d0:Math.hypot(a.x-b.x, a.y-b.y) };
    clearTimeout(window.__longpress);
  }
}, {passive:true});

hit.addEventListener('pointermove', function(e){
  if (!pointers[e.pointerId]) return;
  pointers[e.pointerId] = { x: e.clientX, y: e.clientY };
  if (gesture && gesture.mode === 'tap'){
    var p = mapPoint(e.clientX, e.clientY);
    if (Math.hypot(p.x - gesture.x, p.y - gesture.y) > 6){
      clearTimeout(window.__longpress);
      gesture.mode = 'drag';
      gesture.x2 = p.x; gesture.y2 = p.y;
      toast('拖拽中');
    }
  } else if (gesture && gesture.mode === 'drag'){
    var q = mapPoint(e.clientX, e.clientY);
    gesture.x2 = q.x; gesture.y2 = q.y;
  }
}, {passive:true});

hit.addEventListener('pointerup', function(e){
  var had = pointers[e.pointerId];
  delete pointers[e.pointerId];
  if (!gesture) return;
  if (gesture.mode === 'tap' && had){
    clearTimeout(window.__longpress);
    if (Date.now() - gesture.t < 120) { gesture = null; return; }   // 手滑/误触，不点
    ping(gesture.x, gesture.y);
    post({ action:'click', x:gesture.x, y:gesture.y });
    gesture = null;
  } else if (gesture.mode === 'drag'){
    post({ action:'drag', x:gesture.x, y:gesture.y, x2:gesture.x2, y2:gesture.y2 });
    gesture = null;
  } else if (gesture.mode === 'pinch' && Object.keys(pointers).length < 2){
    var a = pointers[Object.keys(pointers)[0]];
    post({ action:'pinch', x:gesture.x, y:gesture.y, scale: 2 });
    gesture = null;
  }
}, {passive:true});

hit.addEventListener('pointercancel', function(e){
  delete pointers[e.pointerId];
  gesture = null;
}, {passive:true});

// 滚轮 / 双指竖向滑动：当作滚动（不进入捏合）
hit.addEventListener('wheel', function(e){
  e.preventDefault();
  post({ action:'scroll', x:0, y: Math.round(e.deltaY) });
}, {passive:false});

// ---- 文本输入条 ----
var tbar = document.getElementById('tbar');
document.getElementById('tbtn').onclick = function(){
  tbar.classList.toggle('show');
  if (tbar.classList.contains('show')) document.getElementById('tinput').focus();
};
document.getElementById('tsend').onclick = function(){
  var v = document.getElementById('tinput').value;
  if (!v) return;
  post({ action:'text', x:0, y:0, text:v });
  document.getElementById('tinput').value = '';
  toast('已输入');
};
document.getElementById('tenter').onclick = function(){
  post({ action:'key', x:0, y:0, key:'Enter' });
  toast('回车');
};
document.getElementById('tback').onclick = function(){
  post({ action:'key', x:0, y:0, key:'Backspace' });
};

document.getElementById('ttop').onclick = function(){
  post({ action:'js', x:0, y:0, text:'window.scrollTo(0,0)' });
  toast('回到顶部');
};
window.addEventListener('error', function(e){ toast('错误：' + e.message); });
</script></body></html>'''

PAGE_SID = {'sid': None}

def _sid_code(jscode):
    head = chr(10).join([
        "t = current_tab()",
        "tid = (t.get('targetId') or t.get('target_id')) if isinstance(t, dict) else None",
        "r = cdp('Target.attachToTarget', targetId=tid, flatten=True)",
        "PAGE_SID = r['sessionId']",
    ])
    return head + chr(10) + jscode

def note_action(text):
    try:
        open('/tmp/bu-last-action', 'w', encoding='utf-8').write(str(text)[:120])
    except Exception:
        pass

def grab_png():
    # 用 CDP Page.captureScreenshot 直接抓**当前 attach 的标签**。
    # 不用 capture_screenshot()：那个可能切到别的标签，每次还要新建 CLI 进程。
    tail = chr(10).join([
        "import base64, json as _j",
        "g = cdp('Page.getLayoutMetrics', sessionId=PAGE_SID)",
        "v = g.get('cssVisualViewport') or g.get('visualViewport') or {}",
        "w = int(v.get('clientWidth') or 780)",
        "h = int(v.get('clientHeight') or 437)",
        "clip = {'x': 0, 'y': 0, 'width': w, 'height': h, 'scale': 1}",
        "res = cdp('Page.captureScreenshot', format='png', clip=clip,",
        "          captureBeyondViewport=False, fromSurface=True, sessionId=PAGE_SID)",
        "b = base64.b64decode(res['data'])",
        "susp = len(b) < 8000",
        "if susp:",
        "    res2 = cdp('Page.captureScreenshot', format='png', clip=clip, sessionId=PAGE_SID)",
        "    b2 = base64.b64decode(res2['data'])",
        "    if len(b2) > len(b):",
        "        b = b2",
        "open('/tmp/bu-frame.png','wb').write(b)",
        "print(_j.dumps({'bytes': len(b), 'w': w, 'h': h, 'suspicious': susp}))",
    ])
    ok, out, err = run_cli(_sid_code(tail), timeout=60)
    if not ok:
        return None, err.strip()[-500:], False
    p = '/tmp/bu-frame.png'
    if not os.path.exists(p):
        return None, 'screenshot not produced: ' + (out.strip()[-200:] or '(empty)'), False
    import re as _re
    m = _re.search(r'\{.*\}', out.strip().splitlines()[-1] if out.strip() else '')
    susp = bool(m and '"suspicious": true' in m.group(0))
    return open(p, 'rb').read(), None, susp

def page_meta():
    ok, out, err = run_cli("import json;i=page_info();print(json.dumps({'title': i.get('title'), 'url': i.get('url'), 'w': i.get('w'), 'h': i.get('h')}, ensure_ascii=False))", timeout=60)
    if not ok:
        return {'title': '(unavailable)', 'url': '', 'w': 780, 'h': 437}
    try:
        return json.loads(out.strip().splitlines()[-1])
    except Exception:
        return {'title': out.strip()[:80], 'url': '', 'w': 780, 'h': 437}

FRAME_INTERVAL = float(os.environ.get('BU_FRAME_INTERVAL', '0.45'))
FRAME = {'data': None, 'ts': 0.0, 'err': 'starting', 'busy': False, 'susp': False}
FRAME_LOCK = threading.Lock()

INPUT_Q = []
INPUT_LOCK = threading.Lock()

def input_worker():
    while True:
        with INPUT_LOCK:
            item = INPUT_Q.pop(0) if INPUT_Q else None
        if item is None:
            time.sleep(0.02)
            continue
        action, x, y, extra = item
        try:
            apply_input(action, x, y, extra)
        except Exception as e:
            with FRAME_LOCK:
                FRAME['err'] = 'input: ' + repr(e)[:160]

def grab_loop():
    """后台常驻抓帧：每 1.2 秒截图一次写入内存缓存。
    为什么要缓存：/frame.png 每请求都起一个 browser-use CLI 进程（数秒），
    前端 900ms 一刷就会请求堆积，结果一帧都出不来。缓存后请求是毫秒级。"""
    while True:
        try:
            with FRAME_LOCK:
                if not FRAME['busy']:
                    FRAME['busy'] = True
                else:
                    time.sleep(0.2)
                    continue
            data, err, susp = grab_png()
            with FRAME_LOCK:
                if data:
                    FRAME['data'] = data
                    FRAME['ts'] = time.time()
                    FRAME['susp'] = susp
                    FRAME['err'] = ''
                else:
                    FRAME['err'] = err or 'grab failed'
                FRAME['busy'] = False
        except Exception as e:
            with FRAME_LOCK:
                FRAME['err'] = repr(e)[:200]
                FRAME['busy'] = False
        time.sleep(FRAME_INTERVAL)

def apply_input(action, x, y, extra=None):
    """把镜像页的手势翻译成真实 CDP 输入事件（isTrusted，穿透 iframe/shadow）。
    touch* 走 Input.dispatchTouchEvent（真触摸）；其余走 dispatchMouseEvent / Input.insertText。"""
    extra = extra or {}
    P = repr(float(x)) + ', ' + repr(float(y))
    if action == 'click':
        code = ("import json;" + "\n"
                "x, y = " + P + "\n"
                "cdp('Input.dispatchMouseEvent', type='mousePressed', x=x, y=y, button='left', clickCount=1)\n"
                "cdp('Input.dispatchMouseEvent', type='mouseReleased', x=x, y=y, button='left', clickCount=1)\n"
                "print(json.dumps({'clicked': [x, y]}))")
    elif action in ('touchStart', 'touchEnd'):
        typ = 'touchStart' if action == 'touchStart' else 'touchEnd'
        code = ("import json;" + "\n"
                "x, y = " + P + "\n"
                "cdp('Input.dispatchTouchEvent', type='" + typ + "', touchPoints="
                "([{'x': x, 'y': y, 'id': 1, 'radiusX': 6, 'radiusY': 6, 'force': 1}] if '" + typ + "' == 'touchStart' else []))\n"
                "print(json.dumps({'touch': '" + typ + "', 'at': [x, y]}))")
    elif action == 'drag':
        x2 = float(extra.get('x2', x)); y2 = float(extra.get('y2', y))
        code = ("import json;" + "\n"
                "x, y, x2, y2 = " + P + ", " + repr(x2) + ", " + repr(y2) + "\n"
                "steps = 12\n"
                "cdp('Input.dispatchTouchEvent', type='touchStart', touchPoints=[{'x': x, 'y': y, 'id': 1}])\n"
                "for i in range(1, steps + 1):\n"
                "    cdp('Input.dispatchTouchEvent', type='touchMove', touchPoints=[{'x': x + (x2-x)*i/steps, 'y': y + (y2-y)*i/steps, 'id': 1}])\n"
                "cdp('Input.dispatchTouchEvent', type='touchEnd', touchPoints=[])\n"
                "print(json.dumps({'dragged': [x, y, x2, y2]}))")
    elif action == 'pinch':
        scale = float(extra.get('scale', 2))
        code = ("import json;" + "\n"
                "x, y = " + P + "\n"
                "s = " + repr(scale) + "\n"
                "d = 40.0\n"
                "cdp('Input.dispatchTouchEvent', type='touchStart', touchPoints=[{'x': x-d, 'y': y, 'id': 1}, {'x': x+d, 'y': y, 'id': 2}])\n"
                "for i in range(1, 13):\n"
                "    dd = d * (1 + (s-1) * i / 12)\n"
                "    cdp('Input.dispatchTouchEvent', type='touchMove', touchPoints=[{'x': x-dd, 'y': y, 'id': 1}, {'x': x+dd, 'y': y, 'id': 2}])\n"
                "cdp('Input.dispatchTouchEvent', type='touchEnd', touchPoints=[])\n"
                "print(json.dumps({'pinch': s}))")
    elif action == 'scroll':
        code = ("import json;" + "\n"
                "dy = " + repr(float(y)) + "\n"
                "cdp('Input.dispatchMouseEvent', type='mouseWheel', x=1, y=1, deltaX=0, deltaY=dy)\n"
                "print(json.dumps({'scrolled': dy}))")
    elif action == 'text':
        t = str(extra.get('text', ''))
        code = ("import json;" + "\n"
                "cdp('Input.insertText', text=" + repr(t) + ")\n"
                "print(json.dumps({'inserted': len(" + repr(t) + ")}))")
    elif action == 'js':
        expr = str(extra.get('text', ''))
        code = ("import json;" + "\n"
                "r = js(" + repr(expr) + ")\n"
                "print(json.dumps({'js': str(r)[:200]}, ensure_ascii=False))")
    elif action == 'key':
        k = str(extra.get('key', 'Enter'))
        code = ("import json;" + "\n"
                "press_key(" + repr(k) + ")\n"
                "print(json.dumps({'key': " + repr(k) + "}))")
    else:
        return False, 'unsupported action: ' + str(action)
    ok, out, err = run_cli(code, timeout=45)
    if not ok:
        return False, (err.strip() or 'run failed')[-400:]
    if action == 'drag':
        note_action('drag %d,%d -> %d,%d' % (int(x), int(y), int(float(extra.get('x2', x))), int(float(extra.get('y2', y)))))
    elif action == 'pinch':
        note_action('pinch x%.2f' % float(extra.get('scale', 2)))
    elif action == 'text':
        note_action('type %s' % str(extra.get('text', ''))[:40])
    elif action == 'key':
        note_action('key %s' % str(extra.get('key', '')))
    else:
        note_action('%s @ %d,%d' % (action, int(x), int(y)))
    return True, (out.strip().splitlines() or ['ok'])[-1]

class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype):
        if isinstance(body, str):
            body = body.encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        try:
            self.wfile.write(body)
        except Exception:
            pass

    def do_POST(self):
        path = urlparse_path(self.path)
        if path != '/input':
            self._send(404, 'not found', 'text/plain'); return
        try:
            n = int(self.headers.get('Content-Length') or 0)
            raw = self.rfile.read(n).decode('utf-8', 'replace') if n else ''
            q = urllib.parse.parse_qs(raw)
            action = (q.get('action') or [''])[0]
            x = float((q.get('x') or ['0'])[0] or 0)
            y = float((q.get('y') or ['0'])[0] or 0)
            extra = {}
            for k in ('x2', 'y2', 'scale', 'text', 'key'):
                if q.get(k):
                    extra[k] = q[k][0]
        except Exception as e:
            self._send(400, json.dumps({'error': repr(e)}), 'application/json'); return
        if not action:
            self._send(400, json.dumps({'error': 'missing action'}), 'application/json'); return
        with INPUT_LOCK:
            if len(INPUT_Q) > 20:            # 防止手势洪水把队列打爆，只保留最近的
                del INPUT_Q[0:len(INPUT_Q) - 20]
            INPUT_Q.append((action, x, y, extra))
        self._send(200, json.dumps({'ok': True, 'queued': len(INPUT_Q)}, ensure_ascii=False), 'application/json')

    def do_GET(self):
        path = urlparse_path(self.path)
        if path == '/__alive':
            self._send(200, 'ok', 'text/plain'); return
        if path == '/' or path == '/index.html':
            self._send(200, HTML.replace('__(TITLE)__', TITLE), 'text/html; charset=utf-8'); return
        if path == '/state':
            act = ''
            try:
                act = open('/tmp/bu-last-action', encoding='utf-8').read().strip()[:160]
            except Exception:
                act = ''
            self._send(200, json.dumps({'action': act}, ensure_ascii=False), 'application/json'); return
        if path == '/meta':
            self._send(200, json.dumps(page_meta(), ensure_ascii=False), 'application/json'); return
        if path == '/frame.png':
            with FRAME_LOCK:
                data = FRAME['data']
                err = FRAME['err']
                age = time.time() - FRAME['ts'] if FRAME['ts'] else -1
            if data is None:
                self._send(503, 'frame not ready: ' + str(err), 'text/plain; charset=utf-8'); return
            self.send_response(200)
            self.send_header('Content-Type', 'image/png')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            self.send_header('X-Frame-Age', '%.1f' % age)
            self.end_headers()
            try:
                self.wfile.write(data)
            except Exception:
                pass
            return
        if path == '/frame-meta':
            with FRAME_LOCK:
                d = {'has_frame': FRAME['data'] is not None,
                     'age': round(time.time() - FRAME['ts'], 1) if FRAME['ts'] else None,
                     'err': FRAME['err'],
                     'suspicious': FRAME.get('susp', False)}
            self._send(200, json.dumps(d, ensure_ascii=False), 'application/json'); return
        self._send(404, 'not found', 'text/plain')

def urlparse_path(p):
    return urllib.parse.urlparse(p).path

global TITLE

def main():
    global TITLE
    global_port = int(get(1, str(MIRROR_PORT)) or MIRROR_PORT)
    target = get(2, '')
    TITLE = get(3, 'browser-use live')

    err = ensure_chromium()
    if err:
        emit({'ok': False, 'error': err}); return
    if target:
        nav = 'goto_url(%s)' % json.dumps(target) if True else ''
        run_cli(nav + chr(10) + 'wait_for_load()' + chr(10), timeout=120)

    if not mirror_alive():
        logf = open(LOG, 'ab')
        subprocess.Popen([sys.executable, os.path.abspath(__file__), str(global_port), '', TITLE],
                         stdin=subprocess.DEVNULL, stdout=logf, stderr=logf,
                         start_new_session=True,
                         env=dict(os.environ, BU_MIRROR_ROLE='server', BU_MIRROR_PORT=str(global_port)))
        deadline = time.time() + 20
        while time.time() < deadline:
            if mirror_alive():
                break
            time.sleep(0.3)
    if not mirror_alive():
        emit({'ok': False, 'error': '镜像服务未能启动（见 ' + LOG + '）'}); return

    svg = ("data:image/svg+xml;utf8," + urllib.parse.quote(
        '<svg xmlns="http://www.w3.org/2000/svg" width="780" height="120">'
        '<rect width="100%" height="100%" fill="#101010"/>'
        '<text x="40" y="60" fill="#3fb950" font-size="20" font-family="monospace">browser-use live</text>'
        '<text x="40" y="92" fill="#666" font-size="14" font-family="monospace">waiting for frames…</text></svg>'))
    emit({'ok': True,
          'embed_url': 'http://127.0.0.1:%d/' % global_port,
          'inline_preview': svg,
          'note': 'App 内嵌浏览器打开 embed_url 即为 browser-use 的实时画面（1 秒一帧）。inline_preview 只是占位图，真实画面要打开 embed_url。'})

if __name__ == '__main__':
    global TITLE
    TITLE = os.environ.get('BU_MIRROR_TITLE', 'browser-use live')
    if os.environ.get('BU_MIRROR_ROLE') == 'server':
        # 抓帧线程先起：它自己会 ensure_chromium，与 HTTP 服务并行
        threading.Thread(target=grab_loop, daemon=True).start()
        threading.Thread(target=input_worker, daemon=True).start()
        ThreadingHTTPServer.allow_reuse_address = True
        srv = ThreadingHTTPServer(('127.0.0.1', int(os.environ.get('BU_MIRROR_PORT', str(MIRROR_PORT)))), Handler)
        print('mirror listening on', srv.server_address, flush=True)
        srv.serve_forever()
    else:
        main()

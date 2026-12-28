#!/usr/bin/env python3
# skill:playwright-browser / script:screenshot
# 参数顺序: url output selector full_page width height
import sys, json, os, time

def emit(obj): print(json.dumps(obj, ensure_ascii=False))
def get(i, d=None): return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d
def to_bool(v, d=False):
    if v is None: return d
    return str(v).strip().lower() in ('1','true','yes','y','on')
def launch(pw):
    return pw.chromium.launch(headless=True, args=['--single-process','--no-zygote','--no-sandbox','--disable-dev-shm-usage'])

def default_out(ext):
    ts = time.strftime('%Y%m%d_%H%M%S')
    for d in ['/sdcard/Download', '/sdcard', '/tmp']:
        if os.path.isdir(d) and os.access(d, os.W_OK):
            return os.path.join(d, 'pw_shot_' + ts + '.' + ext)
    return '/tmp/pw_shot_' + ts + '.' + ext

def main():
    url = get(1)
    if not url: emit({'error':'缺少必填参数 url'}); return
    output = get(2) or default_out('png')
    selector = get(3)
    full_page = to_bool(get(4), True)
    width = int(get(5, '1280'))
    height = int(get(6, '720'))
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start(); browser = None
    try:
        browser = launch(pw)
        page = browser.new_page(viewport={'width': width, 'height': height})
        page.goto(url, wait_until='load', timeout=30000)
        if selector:
            el = page.query_selector(selector)
            if not el: emit({'error':'未找到元素: ' + selector}); return
            el.screenshot(path=output)
        else:
            page.screenshot(path=output, full_page=full_page)
        sz = os.path.getsize(output) if os.path.exists(output) else 0
        emit({'ok': True, 'path': output, 'bytes': sz, 'full_page': full_page if not selector else False})
    except Exception as e:
        emit({'error': repr(e)})
    finally:
        try:
            if browser: browser.close()
        except Exception: pass
        try: pw.stop()
        except Exception: pass

if __name__ == '__main__': main()

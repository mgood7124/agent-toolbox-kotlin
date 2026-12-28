#!/usr/bin/env python3
# skill:playwright-browser / script:eval
# 参数顺序: url js timeout_ms
import sys, json

def emit(obj): print(json.dumps(obj, ensure_ascii=False))
def get(i, d=None): return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d
def launch(pw):
    return pw.chromium.launch(headless=True, args=['--single-process','--no-zygote','--no-sandbox','--disable-dev-shm-usage'])

def main():
    url = get(1)
    js = get(2)
    if not url: emit({'error':'缺少必填参数 url'}); return
    if not js: emit({'error':'缺少必填参数 js'}); return
    timeout_ms = int(get(3, '30000'))
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start(); browser = None
    try:
        browser = launch(pw)
        page = browser.new_page()
        page.goto(url, wait_until='load', timeout=timeout_ms)
        res = page.evaluate(js)
        emit({'ok': True, 'result': res})
    except Exception as e:
        emit({'error': repr(e)})
    finally:
        try:
            if browser: browser.close()
        except Exception: pass
        try: pw.stop()
        except Exception: pass

if __name__ == '__main__': main()

#!/usr/bin/env python3
# skill:playwright-browser / script:open
# 打开 URL，返回标题/最终URL，可选返回 body 纯文本
# 参数顺序: url wait_until timeout_ms text max_chars
import sys, json, os, tempfile

def emit(obj):
    print(json.dumps(obj, ensure_ascii=False))

def get(i, default=None):
    return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else default

def to_bool(v, default=False):
    if v is None: return default
    return str(v).strip().lower() in ('1','true','yes','y','on')

def launch(pw):
    # PRoot 环境必须单进程，否则 new_page 卡死
    return pw.chromium.launch(
        headless=True,
        args=['--single-process','--no-zygote','--no-sandbox','--disable-dev-shm-usage'],
    )

def main():
    url = get(1)
    if not url:
        emit({'error': '缺少必填参数 url'}); return
    wait_until = get(2, 'load')
    timeout_ms = int(get(3, '30000'))
    want_text = to_bool(get(4), False)
    max_chars = int(get(5, '8000'))
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start()
    browser = None
    try:
        browser = launch(pw)
        page = browser.new_page()
        resp = page.goto(url, wait_until=wait_until, timeout=timeout_ms)
        status = resp.status if resp else None
        out = {
            'ok': True,
            'title': page.title(),
            'url': page.url,
            'status': status,
        }
        if want_text:
            txt = page.evaluate('document.body ? document.body.innerText : ""')
            if txt is None: txt = ''
            out['text'] = txt[:max_chars]
            out['text_truncated'] = len(txt) > max_chars
        emit(out)
    except Exception as e:
        emit({'error': repr(e)})
    finally:
        try:
            if browser: browser.close()
        except Exception: pass
        try: pw.stop()
        except Exception: pass

if __name__ == '__main__':
    main()

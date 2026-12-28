#!/usr/bin/env python3
# skill:playwright-browser / script:interact
# 参数顺序: url steps screenshot timeout_ms
# steps 是 JSON 数组；每步 action: click|fill|wait|goto|press|screenshot|select|hover
import sys, json, os, time

def emit(obj): print(json.dumps(obj, ensure_ascii=False))
def get(i, d=None): return sys.argv[i] if len(sys.argv) > i and sys.argv[i] != '' else d
def launch(pw):
    return pw.chromium.launch(headless=True, args=['--single-process','--no-zygote','--no-sandbox','--disable-dev-shm-usage'])
def default_out():
    ts = time.strftime('%Y%m%d_%H%M%S')
    for d in ['/sdcard/Download', '/sdcard', '/tmp']:
        if os.path.isdir(d) and os.access(d, os.W_OK):
            return os.path.join(d, 'pw_interact_' + ts + '.png')
    return '/tmp/pw_interact_' + ts + '.png'

def main():
    url = get(1)
    steps_raw = get(2)
    if not url: emit({'error':'缺少必填参数 url'}); return
    if not steps_raw: emit({'error':'缺少必填参数 steps'}); return
    try:
        steps = json.loads(steps_raw)
    except Exception as e:
        emit({'error':'steps 不是合法 JSON: ' + repr(e)}); return
    if not isinstance(steps, list):
        emit({'error':'steps 必须是 JSON 数组'}); return
    final_shot = get(3)
    default_to = int(get(4, '15000'))
    from playwright.sync_api import sync_playwright
    pw = sync_playwright().start(); browser = None
    log = []
    try:
        browser = launch(pw)
        page = browser.new_page()
        page.goto(url, wait_until='load', timeout=30000)
        log.append({'step': 0, 'action': 'goto', 'ok': True, 'url': page.url})
        for i, s in enumerate(steps):
            act = (s.get('action') or '').lower()
            to = int(s.get('timeout', default_to))
            try:
                if act == 'click':
                    page.click(s['selector'], timeout=to)
                elif act == 'fill':
                    page.fill(s['selector'], s.get('value',''), timeout=to)
                elif act == 'select':
                    page.select_option(s['selector'], s.get('value',''), timeout=to)
                elif act == 'hover':
                    page.hover(s['selector'], timeout=to)
                elif act == 'press':
                    page.press(s.get('selector','body'), s.get('value','Enter'), timeout=to)
                elif act == 'wait':
                    ms = int(s.get('ms', 1000))
                    page.wait_for_timeout(ms)
                elif act == 'wait_for':
                    page.wait_for_selector(s['selector'], timeout=to)
                elif act == 'goto':
                    page.goto(s['url'], wait_until=s.get('wait_until','load'), timeout=to)
                elif act == 'screenshot':
                    out = s.get('output') or default_out()
                    page.screenshot(path=out, full_page=s.get('full_page', True))
                    log.append({'step': i+1, 'action': act, 'ok': True, 'path': out})
                    continue
                else:
                    log.append({'step': i+1, 'action': act, 'ok': False, 'error': '未知 action: ' + act})
                    continue
                log.append({'step': i+1, 'action': act, 'ok': True})
            except Exception as e:
                log.append({'step': i+1, 'action': act, 'ok': False, 'error': repr(e)})
                emit({'ok': False, 'failed_at': i+1, 'title': page.title(), 'url': page.url, 'log': log})
                return
        result = {'ok': True, 'title': page.title(), 'url': page.url, 'log': log}
        if final_shot:
            page.screenshot(path=final_shot, full_page=True)
            result['screenshot'] = final_shot
        emit(result)
    except Exception as e:
        emit({'error': repr(e)})
    finally:
        try:
            if browser: browser.close()
        except Exception: pass
        try: pw.stop()
        except Exception: pass

if __name__ == '__main__': main()

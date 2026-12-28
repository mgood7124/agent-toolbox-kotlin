import json
import os

request = json.load(__import__('sys').stdin)
root = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), 'sandbox')
os.makedirs(root, exist_ok=True)
try:
    relative = request.get('path', '').replace('\\', '/').lstrip('/')
    parts = [part for part in relative.split('/') if part not in ('', '.')]
    if '..' in parts:
        raise ValueError('路径不允许包含 ..')
    target = os.path.join(root, *parts) if parts else root
    print(json.dumps({'ok': True, 'result': {'path': target}}))
except Exception as error:
    print(json.dumps({'ok': True, 'result': {'deny': str(error)}}))

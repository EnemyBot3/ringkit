import json, re, sys
def norm(x):
    if isinstance(x, dict):
        return {k: ('*' if k in ('session_id','alarmSessionUuid','currentTsMs','eventOccurredTime') else norm(v)) for k, v in sorted(x.items())}
    if isinstance(x, list): return [norm(v) for v in x]
    return x
def load(f):
    out = {}
    for r in json.load(open(f)):
        out.setdefault(r['name'], []).append(r if 'error' in r else (r['method'], r['url'], json.dumps(norm(r['body']), sort_keys=True)))
    return out
n, j = load('node.json'), load('java.json')
same = diff = 0
for name in n.keys() | j.keys():
    a, b = n.get(name, []), j.get(name, [])
    if a == b: same += 1; continue
    diff += 1
    print('DIFF', name); print('  node:', a); print('  java:', b)
print(f'{same} calls identical, {diff} different')

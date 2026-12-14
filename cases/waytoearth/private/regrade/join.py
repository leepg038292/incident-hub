import json, collections
k = json.load(open('/tmp/blindkey/key.json')); g = json.load(open('/tmp/blind/grades.json'))
assert set(k) == set(g)
t = collections.defaultdict(list)
for i, m in k.items():
    t[(m['set'], m['case'], m['config'])].append(g[i] | {'id': i, 'run': m['run']})
for key in sorted(t):
    v = sorted(t[key], key=lambda x: x['run'])
    line = ' '.join(f"{f}=" + ''.join('-' if x[f] is None else str(x[f]) for x in v) for f in ('s', 'c1', 'cany', 'top'))
    print(*key, line, 'ref=%d' % sum(x['refuted_true'] for x in v), 'tier=' + '/'.join((x['tier'] or '-') for x in v))

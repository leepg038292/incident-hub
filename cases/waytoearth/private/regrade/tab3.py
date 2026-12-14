import json, collections
k = json.load(open('/tmp/blindkey/key3.json')); g = json.load(open('/tmp/blind3/grades.json'))
assert set(k) == set(g)
t = collections.defaultdict(list)
for i, m in k.items():
    t[(m['incident'], m['ver'])].append(g[i] | m)
def show(name, v):
    j = lambda f: ''.join('-' if x[f] is None else str(x[f]) for x in sorted(v, key=lambda x: (x['incident'], x['run'])))
    n = len(v)
    print(name, 'cany=' + j('cany'), 'top=' + j('top'), 'top2=%d/%d' % (sum(x['top'] == 2 for x in v), n),
          'refuted=%d wrong=%d ok=%d' % tuple(sum(x[f] for x in v) for f in ('n_refuted', 'n_wrong_refuted', 'n_correct_refuted')),
          'wrongconf=%d' % sum(x['wrong_confirmed'] for x in v), 'tiers=' + str(dict(collections.Counter(x['tier'] for x in v))),
          'down=%d allref=%d sec=%d' % (sum(x['downgraded'] for x in v), sum(x['allrefuted'] for x in v), sum(x['seconds'] for x in v) / n))
for key in sorted(t):
    show(' '.join(key), t[key])
for ver in ['old', 'new']:
    show('TOTAL ' + ver, [x for (inc, v), xs in t.items() if v == ver for x in xs])

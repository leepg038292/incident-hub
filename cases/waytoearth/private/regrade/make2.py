import json, random, re
src = '/mnt/user-data/uploads/eval/model/'
truth = {'lock': '앱이 아닌 다른 DB 세션이 crew_statistics 행을 잠근 채 놓지 않아, 앱의 처리가 그 잠금을 기다리며 커넥션을 붙잡아 풀(3개)이 고갈된다.',
         'blocked_a': '요청 처리 경로의 synchronized 블록 안에서 4초씩 기다려 요청 스레드가 줄을 선다.'}
items = []
for m in ['haiku', 'sonnet', 'opus']:
    for case, inc in [('lock', 'lock'), ('blocked', 'blocked_a')]:
        for r in json.load(open(f'{src}{m}-{case}/results.json')):
            items.append(dict(model=m, incident=inc, run=r['run'], summary=r.get('summary') or '', causes=r.get('causes') or '',
                              analysis=re.sub(r'\n?모델 호출 \d+번', '', r.get('analysis') or ''), seconds=r['seconds'], stats=r['stats']))
random.seed(1717)
random.shuffle(items)
key, by = {}, {}
for n, it in enumerate(items, 1):
    i = f'M{n:02d}'
    key[i] = {k: it[k] for k in ('model', 'incident', 'run', 'seconds', 'stats')}
    by.setdefault(it['incident'], []).append(f"### {i}\n[요약]\n{it['summary']}\n[원인 후보]\n{it['causes']}\n[가설 검증]\n{it['analysis'] or '(없음)'}\n")
json.dump(key, open('/tmp/blindkey/key2.json', 'w'), ensure_ascii=False)
for inc, texts in by.items():
    open(f'/tmp/blind2/in/{inc}.md', 'w').write(f"# 장애 {inc}\n실제 원인: {truth[inc]}\n\n" + '\n'.join(texts))
print(len(items))

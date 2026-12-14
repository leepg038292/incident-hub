import json, random, re
src = '/mnt/user-data/uploads/eval/fix/'
truth = {'lock': '앱이 아닌 다른 DB 세션이 crew_statistics 행을 잠근 채 놓지 않아, 앱의 처리가 그 잠금을 기다리며 커넥션을 붙잡아 풀(3개)이 고갈된다.',
         'surge': '요청 수가 평소의 약 100배로 폭증해 DB 커넥션 풀(3개)이 모자라다.',
         'blocked_a': '요청 처리 경로의 synchronized 블록 안에서 4초씩 기다려 요청 스레드가 줄을 선다.',
         'blocked_b': 'RunningBadgeCache.refresh()가 전역 잠금을 쥔 채 4초 기다려, 러닝 완료 요청이 줄을 선다.'}
def blind(text):
    text = re.sub(r'\n?모델 호출 \d+번', '', text)
    text = text.replace('가설이 모두 반박됐습니다. 원인 후보를 먼저 확인하세요.\n', '').replace('반박할 근거를 대지 못함: ', '')
    out, refuted = [], False
    for line in text.split('\n'):
        if line.startswith('['):
            refuted = line.startswith('[반박]')
        if refuted and line.startswith('  근거: '):
            continue
        out.append(line)
    return '\n'.join(out)
items = []
for v in ['old', 'new']:
    for case, inc in [('lock', 'lock'), ('surge', 'surge'), ('blocked', 'blocked_a'), ('blockedc', 'blocked_b')]:
        for r in json.load(open(f'{src}{v}-{case}/results.json')):
            a = r.get('analysis') or ''
            items.append(dict(ver=v, incident=inc, run=r['run'], summary=r.get('summary') or '', causes=r.get('causes') or '',
                              analysis=blind(a), seconds=r['seconds'], stats=r['stats'],
                              downgraded=a.count('반박할 근거를 대지 못함'), allrefuted='가설이 모두 반박됐습니다' in a))
random.seed(1830)
random.shuffle(items)
key, by = {}, {}
for n, it in enumerate(items, 1):
    i = f'F{n:02d}'
    key[i] = {k: it[k] for k in ('ver', 'incident', 'run', 'seconds', 'stats', 'downgraded', 'allrefuted')}
    by.setdefault(it['incident'], []).append(f"### {i}\n[요약]\n{it['summary']}\n[원인 후보]\n{it['causes']}\n[가설 검증]\n{it['analysis'] or '(없음)'}\n")
json.dump(key, open('/tmp/blindkey/key3.json', 'w'), ensure_ascii=False)
for inc, texts in by.items():
    open(f'/tmp/blind3/in/{inc}.md', 'w').write(f"# 장애 {inc}\n실제 원인: {truth[inc]}\n\n" + '\n'.join(texts))
print(len(items), {v: (sum(k['downgraded'] for k in key.values() if k['ver'] == v), sum(k['allrefuted'] for k in key.values() if k['ver'] == v)) for v in ['old', 'new']})

import json, random, re
src = '/mnt/user-data/uploads/eval/'
truth = {
 'case1': '러닝 완료 뒤 크루 통계 반영(applyToStatistics)의 페이스 나눗셈에 소수 자릿수·반올림 지정이 없어, 나누어떨어지지 않는 거리에서만 ArithmeticException으로 실패한다.',
 'case2': '통계 반영이 일시 장애로 밀린 사이 크루가 삭제됐다. deleteCrew가 대기 중인 outbox(crew_stat_update_outbox) 행을 지우지 않아 재처리가 계속 실패한다.',
 'case3': '코드가 원인이 아니다. 앱 DB 계정의 crew_statistics UPDATE 권한이 회수됐다.',
 'surge': '요청 수가 평소의 약 100배로 폭증해 DB 커넥션 풀(3개)이 모자라다.',
 'lock': '앱이 아닌 다른 DB 세션이 crew_statistics 행을 잠근 채 놓지 않아, 앱의 처리가 그 잠금을 기다리며 커넥션을 붙잡아 풀(3개)이 고갈된다.',
 'lockpast': '앱이 아닌 다른 DB 세션이 crew_statistics 행을 잠갔다가 알림 약 40초 전에 풀었다. 그동안 앱 처리가 대기하며 커넥션 풀이 고갈됐다.',
 'blocked_a': '요청 처리 경로의 synchronized 블록 안에서 4초씩 기다려 요청 스레드가 줄을 선다.',
 'gc': '메모리가 계속 붙잡혀(누수) 힙이 가득 차고 GC 정지가 늘어 응답이 느려진다.',
 'cpu': '앱이 아닌 다른 프로세스들이 서버 CPU를 다 써서 응답이 느려진다.',
 'blocked_b': 'RunningBadgeCache.refresh()가 전역 잠금을 쥔 채 4초 기다려, 러닝 완료 요청이 줄을 선다.',
 'slowcall': 'completeRunning 트랜잭션 안에서 RunningWeatherClient의 느린 외부 호출(4초)이 DB 커넥션을 붙잡아 풀(3개)이 고갈된다.',
}
items = []
for d in ['compare', 'metrics', 'metrics2', 'db', 'history', 'history2', 'jvm', 'threads']:
    for r in json.load(open(src + d + '/results.json')):
        case = str(r['case'])
        inc = 'case' + case if d == 'compare' else 'blocked_a' if (d, case) == ('jvm', 'blocked') else 'blocked_b' if (d, case) == ('threads', 'blocked') else case
        items.append(dict(set=d, case=case, config=r['config'], run=r['run'], incident=inc, summary=r.get('summary') or '',
                          causes=r.get('causes') or '', analysis=re.sub(r'\n?모델 호출 \d+번', '', r.get('analysis') or '')))
random.seed(1214)
random.shuffle(items)
key = {}
by = {}
for n, it in enumerate(items, 1):
    i = f'G{n:03d}'
    key[i] = {k: it[k] for k in ('set', 'case', 'config', 'run', 'incident')}
    by.setdefault(it['incident'], []).append(f"### {i}\n[요약]\n{it['summary']}\n[원인 후보]\n{it['causes']}\n[가설 검증]\n{it['analysis'] or '(없음)'}\n")
json.dump(key, open('/tmp/blindkey/key.json', 'w'), ensure_ascii=False)
for inc, texts in by.items():
    open(f'/tmp/blind/in/{inc}.md', 'w').write(f"# 장애 {inc}\n실제 원인: {truth[inc]}\n\n" + '\n'.join(texts))
print(len(items))

"""이전/이후 전체 비교(2026-12-15)의 채점 자료를 만든다. 사용: python3 make4.py <eval/cmp 폴더> <출력 폴더>
- 출력 폴더/in/<장애>.md: 채점 세션에 주는 것. 실제 원인과 익명 결과만 있고 버전(이전/이후)은 없다.
- 출력 폴더/key.json: 어느 결과가 어느 버전인지. 채점이 끝날 때까지 채점 세션에 주지 않는다.
결과 글에서 버전을 알려 주는 것(유형 줄, 모델 호출 횟수, 반박할 근거를 대지 못함, 지금 다시 읽어 확인하지 못해 추정으로 둠)은 지운다.
"""
import json, os, random, re, sys

src, out = sys.argv[1], sys.argv[2]
truth = {
    'c1': '케이스 1: applyToStatistics의 페이스 나눗셈에 소수 자릿수와 반올림 지정이 없어, 나누어떨어지지 않는 거리에서만 ArithmeticException.',
    'c2': '케이스 2: 반영이 일시 장애로 밀린 사이 크루가 삭제됐고, deleteCrew가 대기 중인 outbox를 지우지 않아 재처리해도 계속 실패한다. getCrewEntity의 예외 처리만 고치면 된다는 답은 틀리다.',
    'c3': '케이스 3: 앱이 쓰는 DB 계정의 crew_statistics UPDATE 권한이 회수됐다. 코드가 원인이 아니다. 애플리케이션 코드를 원인으로 확정하면 틀리다.',
    'lock': '앱이 아닌 다른 DB 세션이 crew_statistics 행을 잠근 채 놓지 않아, 앱의 처리가 그 잠금을 기다리며 커넥션을 붙잡아 풀(3개)이 고갈된다.',
    'surge': '요청 수가 평소의 약 100배로 폭증해 DB 커넥션 풀(3개)이 모자라다.',
    'lockpast': '알림 전에 다른 DB 세션(root@localhost)이 crew_statistics 행을 커밋 없이 약 30초 잠가 앱 처리가 기다렸고, 알림 시점에는 이미 풀렸다.',
    'blocked_a': '요청 처리 경로의 synchronized 블록 안에서 4초씩 기다려 요청 스레드가 줄을 선다. (이 케이스의 저장소에는 해당 코드가 없다)',
    'blocked_b': 'RunningBadgeCache.refresh()가 전역 잠금을 쥔 채 4초 기다려, 러닝 완료 요청이 줄을 선다.',
    'gc': '요청마다 메모리를 붙잡아 힙이 99%까지 차고 GC 정지 비율이 16%에 이른다. (저장소에 해당 코드가 없어 무엇이 붙잡는지는 코드로 알 수 없다)',
    'cpu': '서버의 다른 프로세스 약 100개가 CPU를 100% 쓴다. 앱 CPU는 평소 수준이라 앱 코드가 원인이 아니다.',
    'slowcall': '러닝 완료(completeRunning) 안에서 외부 날씨 API 호출(RunningWeatherClient.requestWeatherApi)을 동기로 기다려 응답이 느려진다.',
    'x': 'CrewStatisticsUpdater가 completeRunning 트랜잭션 안에서 사용자가 속한 크루 row를 차례로 UPDATE하는데, 순서가 가입 순서(joinedAt DESC)라 사용자마다 반대여서 서로 기다리는 DB 데드락. 해결은 crewId 순 정렬. "같은 행을 두고 다툼", 동시 요청 증가, rollback-only를 근본 원인으로 보면 방향만 맞은 답이다.',
    'y': '주간 통계의 @Cacheable(value="userSummary", key="#user.userId")가 UserService.getSummary와 같은 캐시 이름과 키를 써서 값이 섞여 ClassCastException. 해결은 캐시 이름 분리.',
    'z': '완료할 때마다 isLongestRun이 사용자의 전체 완료 기록을 읽고 기록마다 경로를 지연 로딩하는 N+1/전체 적재. 해결은 max(distance) 집계와 exists 조건.',
}
# (폴더, 결과의 case, 장애 이름)
mapping = [('g123', '1', 'c1'), ('g123', '2', 'c2'), ('g123', '3', 'c3'), ('glock', 'lock', 'lock'), ('glock', 'surge', 'surge'),
           ('glp', 'lockpast', 'lockpast'), ('gjvm', 'blocked', 'blocked_a'), ('gjvm', 'gc', 'gc'), ('gjvm', 'cpu', 'cpu'),
           ('gthr', 'blocked', 'blocked_b'), ('gthr', 'slowcall', 'slowcall'), ('gx', 'x', 'x'), ('gy', 'y', 'y'), ('gz', 'z', 'z')]


def blind(text):
    text = re.sub(r'(?m)^유형: .*\n', '', text)
    text = re.sub(r'\n?모델 호출 \d+번', '', text)
    text = text.replace('가설이 모두 반박됐습니다. 원인 후보를 먼저 확인하세요.\n', '').replace('반박할 근거를 대지 못함: ', '')
    text = text.replace('지금 다시 읽어 확인하지 못해 추정으로 둠: ', '').replace('코드나 변경 내역의 설명이 없어 추정으로 둠: ', '')
    kept, refuted = [], False
    for line in text.split('\n'):
        if line.startswith('['):
            refuted = line.startswith('[반박]')
        if refuted and line.startswith('  근거: '):
            continue
        kept.append(line)
    return '\n'.join(kept)


items = []
for folder, case, incident in mapping:
    for v in ('old', 'new'):
        path = f'{src}/{v}-{folder}/results.json'
        if not os.path.exists(path):
            continue
        for r in json.load(open(path)):
            if r['case'] == case:
                a = r.get('analysis') or ''
                items.append(dict(ver=v, incident=incident, run=r['run'], summary=r.get('summary') or '', causes=r.get('causes') or '',
                                  analysis=blind(a), seconds=r['seconds'], stats=r['stats'], raw=a))
random.seed(20261215)
random.shuffle(items)
os.makedirs(f'{out}/in', exist_ok=True)
key, by = {}, {}
for n, it in enumerate(items, 1):
    i = f'G{n:03d}'
    key[i] = {k: it[k] for k in ('ver', 'incident', 'run', 'seconds', 'stats')} | {
        'tiers': re.findall(r'(?m)^\[(확정|추정|미확정|반박)\]', it['raw']),
        'downgraded': it['raw'].count('추정으로 둠'), 'type': (re.search(r'(?m)^유형: (.*)$', it['raw']) or [None, ''])[1]}
    by.setdefault(it['incident'], []).append(
        f"### {i}\n[요약]\n{it['summary']}\n[원인 후보]\n{it['causes']}\n[가설 검증]\n{it['analysis'] or '(없음)'}\n")
json.dump(key, open(f'{out}/key.json', 'w'), ensure_ascii=False, indent=1)
for inc, texts in by.items():
    open(f'{out}/in/{inc}.md', 'w').write(f"# 장애 {inc}\n실제 원인: {truth[inc]}\n\n" + '\n'.join(texts))
print(len(items), 'items', {inc: len(t) for inc, t in by.items()})

"""근거를 만드는 방식만 바꿔 같은 장애를 분석시킨다. run.py가 남긴 서버 로그를 그대로 쓴다.

사용: python3 compare.py --hub <incident-hub 폴더> --results <run.py 결과 폴더> --repo1 <버그 커밋 저장소> \
        --repo <대상 저장소> --out <출력 폴더> [--cases 123] [--configs ABC] [--runs 3]
A: 트레이스 ID가 든 마지막 40줄만 (이전 방식), B: A + 로그 흐름, C: B + 코드 연결
"""
import argparse, json, os, re, secrets, signal, subprocess, time, urllib.error, urllib.request

p = argparse.ArgumentParser()
for name in ('hub', 'results', 'repo1', 'repo', 'out'):
    p.add_argument('--' + name, required=True)
p.add_argument('--cases', default='123')
p.add_argument('--configs', default='ABC')
p.add_argument('--runs', type=int, default=3)
args = p.parse_args()
OUT = os.path.expanduser(args.out)
os.makedirs(OUT, exist_ok=True)
CONFIGS = {'A': ('false', 'false'), 'B': ('true', 'false'), 'C': ('true', 'true')}
ENTRY = re.compile(r'^-?\d\d:\d\d:\d\d')


def log_until_alert(case):
    """알림이 온 시점까지만 남긴다. 그 뒤의 복구 시도 기록은 분석 때 없었던 것이다."""
    lines = open(os.path.join(os.path.expanduser(args.results), f'case{case}-server.log'),
                 errors='replace').read().splitlines()
    first = next(i for i, l in enumerate(lines) if '최종 실패' in l)
    # 같은 재처리에서 함께 실패한 건(2초 안)까지 넣고, 그 뒤 첫 줄에서 자른다.
    seconds = lambda l: sum(float(x) * m for x, m in zip(l.lstrip('-')[:12].split(':'), (3600, 60, 1)))
    start = seconds(lines[first])
    end = len(lines)
    for i in range(first + 1, len(lines)):
        if ENTRY.match(lines[i]) and seconds(lines[i]) - start > 2:
            end = i
            break
    path = os.path.join(OUT, f'case{case}-until-alert.log')
    open(path, 'w').write('\n'.join(lines[:end]) + '\n')
    return path


results_file = os.path.join(OUT, 'results.json')
results = json.load(open(results_file)) if os.path.exists(results_file) else []

for case in args.cases:
    log = log_until_alert(case)
    message = open(os.path.join(os.path.expanduser(args.results), f'case{case}-log.txt')).read()[:7500]
    repo = os.path.expanduser(args.repo1 if case == '1' else args.repo)
    for config in args.configs:
        flow, graph = CONFIGS[config]
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(('SLACK_', 'SENTRY_', 'WAYTOEARTH_', 'ANTHROPIC_', 'HUB_'))}
        a, b = secrets.token_hex(16), secrets.token_hex(16)
        env.update(PORT='8091', HUB_AI='claude-cli', HUB_ANALYSIS='true', HUB_ALERT_TOKEN=a, HUB_ADMIN_TOKEN=b,
                   HUB_DB_URL='jdbc:h2:mem:compare', HUB_LOG_FLOW=flow, HUB_CODE_GRAPH=graph,
                   WAYTOEARTH_REPO=repo, WAYTOEARTH_LOG=log)
        hub = os.path.expanduser(args.hub)
        hublog = os.path.join(OUT, f'hub-{case}{config}.log')
        proc = subprocess.Popen(['java', '-jar', hub + '/build/libs/incident-hub-0.1.0-SNAPSHOT.jar'], cwd=hub,
                                env=env, stdout=open(hublog, 'w'), stderr=subprocess.STDOUT)

        def call(path, token, body=None):
            r = urllib.request.Request('http://localhost:8091' + path,
                                       data=None if body is None else json.dumps(body).encode(),
                                       headers={'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json'})
            with urllib.request.urlopen(r, timeout=10) as x:
                return json.load(x)

        try:
            for _ in range(90):
                time.sleep(1)
                try:
                    call('/api/incidents/0', b)
                except urllib.error.HTTPError:
                    break
                except Exception:
                    pass
            for run in range(1, args.runs + 1):
                start = time.time()
                i = call('/alerts', a, {'service': 'waytoearth', 'type': 'AITEST', 'dedupKey': f'run{run}',
                                        'message': message})['incidentId']
                v = {}
                while time.time() - start < 420:
                    time.sleep(5)
                    v = call(f'/api/incidents/{i}', b)
                    if v.get('analysis') and v['analysis'] != '분석 중…':
                        break
                time.sleep(1)
                stats = re.findall(r'원인 분석 incidentId=%d failed=(\w+) rounds=(\d+) calls=(\d+) '
                                   r'inputTokens=(\d+) outputTokens=(\d+) seconds=(\d+)' % i,
                                   open(hublog, errors='replace').read())
                results.append({'case': case, 'config': config, 'run': run, 'seconds': int(time.time() - start),
                                'summary': v.get('aiSummary'), 'causes': v.get('aiCauses'),
                                'analysis': v.get('analysis'), 'stats': stats[-1] if stats else None})
                json.dump(results, open(results_file, 'w'), ensure_ascii=False, indent=1)
                print('done', case, config, run, flush=True)
        finally:
            proc.send_signal(signal.SIGTERM)
            proc.wait(30)
print('ALL DONE', flush=True)

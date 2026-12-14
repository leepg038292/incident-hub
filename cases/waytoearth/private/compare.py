"""근거를 만드는 방식만 바꿔 같은 장애를 분석시킨다. run.py가 남긴 서버 로그를 그대로 쓴다.

사용: python3 compare.py --hub <incident-hub 폴더> --results <run.py 결과 폴더> --repo1 <버그 커밋 저장소> \
        --repo <대상 저장소> --out <출력 폴더> [--cases 123] [--configs ABC] [--runs 3]
A: 트레이스 ID가 든 마지막 40줄만 (이전 방식), B: A + 로그 흐름, C: B + 코드 연결, M: C + 지표, D: M + DB 상태, J: D + JVM 지표(CPU, 힙, GC, 스레드), T: J + 스레드 덤프
지표 사고(surge, lock)는 record.py가 저장한 폴더를 --results로 주고 --cases surge,lock --configs MD.
저장해 둔 Prometheus 값은 이 스크립트가 흉내 서버로 다시 내준다.
"""
import argparse, gzip, http.server, json, os, re, secrets, signal, subprocess, threading, time
import urllib.error, urllib.parse, urllib.request

p = argparse.ArgumentParser()
for name in ('hub', 'results', 'repo1', 'repo', 'out'):
    p.add_argument('--' + name, required=True)
p.add_argument('--cases', default='123')
p.add_argument('--configs', default='ABC')
p.add_argument('--runs', type=int, default=3)
args = p.parse_args()
for name in ('hub', 'results', 'repo1', 'repo', 'out'):  # 허브는 다른 폴더에서 실행되므로 절대 경로로 넘긴다
    setattr(args, name, os.path.abspath(os.path.expanduser(getattr(args, name))))
OUT = args.out
os.makedirs(OUT, exist_ok=True)
CONFIGS = {'A': ('false', 'false'), 'B': ('true', 'false'), 'C': ('true', 'true'), 'M': ('true', 'true'), 'D': ('true', 'true'), 'J': ('true', 'true'), 'T': ('true', 'true')}
JVM_QUERIES = ('appCpu', 'hostCpu', 'heap', 'gcPause', 'threads', 'blocked')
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


def recorded(name):
    path = os.path.join(os.path.expanduser(args.results), name)
    if os.path.exists(path):
        return open(path, errors='replace').read()
    return gzip.open(path + '.gz', 'rt', errors='replace').read()


def shifted(text, alert_at):
    """녹화한 로그의 시각을 지금 알림이 온 것처럼 옮긴다. 안 옮기면 지표의 시각과 어긋난다.
    녹화한 곳과 분석하는 곳의 시간대가 같아야 한다(둘 다 KST)."""
    sod = lambda t: t.tm_hour * 3600 + t.tm_min * 60 + t.tm_sec
    delta = sod(time.localtime()) - sod(time.localtime(alert_at))

    def move(m):
        t = (int(m[2]) * 3600 + int(m[3]) * 60 + int(m[4]) + delta) % 86400
        return f'{m[1]}{t // 3600:02d}:{t // 60 % 60:02d}:{t % 60:02d}'

    return re.sub(r'(?m)^(-?)(\d\d):(\d\d):(\d\d)', move, text)


def shifted_state(text, alert_at):
    """DB 상태 글의 시각은 줄 가운데에 있다. 로그·지표와 같은 만큼 옮기지 않으면 에러와 잠금의 앞뒤가 뒤바뀐다."""
    sod = lambda t: t.tm_hour * 3600 + t.tm_min * 60 + t.tm_sec
    delta = sod(time.localtime()) - sod(time.localtime(alert_at))

    def move(m):
        t = (int(m[1]) * 3600 + int(m[2]) * 60 + int(m[3]) + delta) % 86400
        return f'{t // 3600:02d}:{t // 60 % 60:02d}:{t % 60:02d}'

    return re.sub(r'(?<!\d)(\d\d):(\d\d):(\d\d)(?!\d)', move, text)


class Replay(http.server.BaseHTTPRequestHandler):
    """저장한 query_range 결과를 요청한 끝 시각에 맞춰 옮겨 내준다."""
    record = None

    def do_GET(self):
        q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        start, end = float(q['start'][0]), float(q['end'][0])
        move = end - self.record['alertAt']
        series = [{'metric': one['metric'],
                   'values': [[t + move, v] for t, v in one['values'] if start <= t + move <= end]}
                  for one in self.record['series'].get(q['query'][0], [])]
        body = json.dumps({'status': 'success', 'data': {'resultType': 'matrix', 'result': series}}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


replay = http.server.ThreadingHTTPServer(('127.0.0.1', 8092), Replay)
threading.Thread(target=replay.serve_forever, daemon=True).start()

results_file = os.path.join(OUT, 'results.json')
results = json.load(open(results_file)) if os.path.exists(results_file) else []

for case in (list(args.cases) if args.cases.isdigit() else args.cases.split(',')):
    record = None
    if case.isdigit():
        log = log_until_alert(case)
        message = recorded(f'case{case}-log.txt')[:7500]
    else:
        record = Replay.record = json.loads(recorded(f'{case}-metrics.json'))
        raw_log, raw_message = recorded(f'{case}-until-alert.log'), recorded(f'{case}-log.txt')[:7500]
        log, message = os.path.join(OUT, f'{case}-shifted.log'), raw_message
    repo = os.path.expanduser(args.repo1 if case == '1' else args.repo)
    for config in args.configs:
        flow, graph = CONFIGS[config]
        env = {k: v for k, v in os.environ.items()
               if not k.startswith(('SLACK_', 'SENTRY_', 'WAYTOEARTH_', 'ANTHROPIC_', 'HUB_'))}
        a, b = secrets.token_hex(16), secrets.token_hex(16)
        env.update(PORT='8091', HUB_AI='claude-cli', HUB_ANALYSIS='true', HUB_ALERT_TOKEN=a, HUB_ADMIN_TOKEN=b,
                   HUB_DB_URL='jdbc:h2:mem:compare', HUB_AI_MODEL=os.environ.get('EVAL_MODEL', 'haiku'), HUB_LOG_FLOW=flow, HUB_CODE_GRAPH=graph,
                   WAYTOEARTH_REPO=repo, WAYTOEARTH_LOG=log)
        if config in 'MDJT':
            env['WAYTOEARTH_PROMETHEUS'] = 'http://127.0.0.1:8092'
        if config in 'DJT':  # 녹화할 때 찍어 둔 DB 상태를 그대로 준다.
            state = os.path.join(os.path.expanduser(args.results), f'{case}-db.txt')
            if not os.path.exists(state):
                raise SystemExit(f'{state} 없음')
            state_copy = os.path.join(OUT, f'{case}-db-shifted.txt')
            env['WAYTOEARTH_DB_URL'] = 'file:' + state_copy
        if config == 'T':
            dump = os.path.join(os.path.expanduser(args.results), f'{case}-threads.txt')
            if not os.path.exists(dump):
                raise SystemExit(f'{dump} 없음')
            env['WAYTOEARTH_THREADDUMP'] = 'file:' + dump
        hub = os.path.expanduser(args.hub)
        hublog = os.path.join(OUT, f'hub-{case}{config}.log')
        without = [] if config in 'JT' else [f'--hub.services.waytoearth.connectors.prometheus.queries.{k}.expr=' for k in JVM_QUERIES]
        proc = subprocess.Popen(['java', '-jar', hub + '/build/libs/incident-hub-0.1.0-SNAPSHOT.jar', *without, '--hub.ai.timeout=180s'], cwd=hub,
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
                if record:
                    open(log, 'w').write(shifted(raw_log, record['alertAt']))
                    message = shifted(raw_message, record['alertAt'])
                    if config in 'DJT':
                        open(state_copy, 'w').write(shifted_state(open(state).read(), record['alertAt']))
                i = call('/alerts', a, {'service': 'waytoearth', 'type': 'AITEST', 'dedupKey': f'run{run}',
                                        'message': message})['incidentId']
                v = {}
                while time.time() - start < 1200:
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

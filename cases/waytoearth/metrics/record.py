"""지표가 필요한 장애 두 개를 재현하고 로그, 증상, Prometheus 값을 저장한다. 테스트용 DB에서만 실행한다.

증상은 둘 다 "DB 연결을 못 얻음"이고 원인은 다르다. surge: 요청 급증. lock: 다른 DB 세션의 행 잠금.
DB 상태는 PROCESS 권한만 가진 hub_ro 계정으로 읽는다(미리 만들어 둔다).
lockpast: 잠금이 알림 40초 전에 풀린 경우.
cpu: 다른 프로그램이 CPU를 다 씀. gc: 메모리 누수. blocked: synchronized 하나에 요청이 줄을 섬.
slowcall: DB 트랜잭션 안에서 느린 외부 호출(dump-faults-repo.patch와 켜고 끄는 코드를 넣은 복사본).
gc와 blocked는 --wte에 장애 코드를 넣은 복사본(FAULT_FILE을 읽는 Fault 클래스)을 준다.
사용: python3 record.py <surge|lock|lockpast> --wte <웨이투어스 폴더> --env env.sh --socket db.sock --out <폴더>
"""
import argparse, base64, hashlib, hmac, json, os, re, signal, subprocess, threading, time, uuid
import urllib.parse, urllib.request

p = argparse.ArgumentParser()
p.add_argument('case', choices=['surge', 'lock', 'lockpast', 'cpu', 'gc', 'blocked', 'slowcall'])
p.add_argument('--hogs', type=int, default=200, help='cpu 장애에서 띄우는 바쁜 프로세스 수')
p.add_argument('--baseline', type=int, default=360, help='평소 트래픽을 보내는 초. 7분 미만이면 평소 값이 모자란다')
for name in ('wte', 'env', 'socket', 'out'):
    p.add_argument('--' + name, required=True)
args = p.parse_args()
OUT = os.path.abspath(args.out)
os.makedirs(OUT, exist_ok=True)
BASE, PROM = 'http://127.0.0.1:8080', 'http://127.0.0.1:9091'
HUB_JAR = os.path.join(os.path.dirname(__file__), '../../../build/libs/incident-hub-0.1.0-SNAPSHOT.jar')
HUB_YML = os.path.join(os.path.dirname(__file__), '../../../src/main/resources/application.yml')

raw = subprocess.run(['bash', '-c', f'set -a; . {args.env}; env -0'], capture_output=True, check=True).stdout.decode()
ENV = dict(kv.split('=', 1) for kv in raw.split('\0') if '=' in kv)
# 연결이 3개뿐인 서버. 기다리는 시간도 짧게 둔다.
ENV.update(SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE='3', SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE='3',
           SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT='1500')


def sql(q):
    r = subprocess.run(['mariadb', '-S', args.socket, 'wte', '-N', '-e', q], capture_output=True, text=True)
    if r.returncode:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def jwt(uid):
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b'=').decode()
    head = b64(json.dumps({'alg': 'HS512'}).encode())
    body = b64(json.dumps({'sub': str(uid), 'role': 'USER', 'exp': int(time.time()) + 3600}).encode())
    sig = hmac.new(ENV['JWT_SECRET'].encode(), f'{head}.{body}'.encode(), hashlib.sha512).digest()
    return f'{head}.{body}.{b64(sig)}'


def call(path, token, body):
    r = urllib.request.Request(BASE + path, method='POST', data=json.dumps(body).encode(),
                               headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token})
    with urllib.request.urlopen(r, timeout=20) as x:
        x.read()


POINTS = [0]  # 평소 트래픽의 경로 길이. gc 장애에서만 늘린다.


def run_once(user, points=None):
    points = POINTS[0] if points is None else points
    route = [{'latitude': 37.5 + i * 1e-5, 'longitude': 127.0, 'sequence': i} for i in range(points)]
    try:
        token, session = jwt(user), str(uuid.uuid4())
        call('/v1/running/start', token, {'sessionId': session, 'runningType': 'SINGLE'})
        call('/v1/running/complete', token, {'sessionId': session, 'distanceMeters': 1000, 'durationSeconds': 300,
                                             'averagePaceSeconds': 300, 'calories': 100, 'routePoints': route})
    except Exception:
        pass  # 장애 중의 실패는 예상한 것


def traffic(users, interval, stop):
    n = 0
    while not stop.is_set():
        threading.Thread(target=run_once, args=(users[n % len(users)],), daemon=True).start()
        n += 1
        stop.wait(interval)


def hammer(users, stop):
    def loop(user):
        while not stop.is_set():
            run_once(user, 800)  # 경로가 긴 기록이 한꺼번에 올라오는 상황
    for i in range(150):
        threading.Thread(target=loop, args=(users[i % len(users)],), daemon=True).start()


def new_user():
    kakao = uuid.uuid4().int % 1_000_000_000
    n = 'NOW(6),NOW(6)'
    sql("insert into users(created_at,updated_at,is_onboarding_completed,is_pace_coach_enabled,kakao_id,role) "
        f"values({n},0,0,{kakao},'USER')")
    user = int(sql(f'select user_id from users where kakao_id={kakao}'))
    sql("insert into crews(created_at,updated_at,current_members,max_members,name,owner_id,version) "
        f"values({n},1,10,'case-{kakao}',{user},0)")
    crew = sql(f"select id from crews where name='case-{kakao}'")
    sql("insert into crew_members(created_at,updated_at,joined_at,role,crew_id,user_id) "
        f"values({n},NOW(6),'OWNER',{crew},{user})")
    return user


open(os.path.join(OUT, 'prom.yml'), 'w').write(
    'global: {scrape_interval: 5s}\nscrape_configs:\n  - job_name: wte\n    metrics_path: /actuator/prometheus\n'
    "    static_configs: [{targets: ['127.0.0.1:8080']}]\n")
fault_file = os.path.join(OUT, 'fault')
if os.path.exists(fault_file):
    os.remove(fault_file)
ENV['FAULT_FILE'] = fault_file
hogs = []
log_path = os.path.join(OUT, f'{args.case}-server.log')
server = subprocess.Popen(['java', '-Xmx700m', '-jar', 'build/libs/waytoearth-backend-0.0.1-SNAPSHOT.jar'],
                          cwd=args.wte, env=ENV, stdout=open(log_path, 'w'), stderr=subprocess.STDOUT)
prom = None
stop = threading.Event()
try:
    for _ in range(90):
        time.sleep(2)
        if 'Started Waytoearth' in open(log_path, errors='replace').read():
            break
    else:
        raise SystemExit('서버가 시작되지 않음')
    # 케이스마다 빈 저장소로 시작해 앞 케이스의 값이 '평소'에 섞이지 않게 한다.
    prom = subprocess.Popen(['prometheus', f'--config.file={OUT}/prom.yml',
                             f'--storage.tsdb.path={OUT}/tsdb-{args.case}-{int(time.time())}',
                             '--web.listen-address=127.0.0.1:9091'],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    sql('delete from crew_stat_update_outbox')
    users = [new_user() for _ in range(20)]
    threading.Thread(target=traffic, args=(users, 2.0, stop), daemon=True).start()
    print('baseline', flush=True)
    time.sleep(args.baseline)
    before = os.path.getsize(log_path)
    # hub처럼 5초마다 잠금 대기를 기록한다. PROCESS 권한만 가진 계정을 쓴다.
    watcher = subprocess.Popen(
        ['java', '-Dstdout.encoding=UTF-8', '-cp', HUB_JAR, '-Dloader.main=io.incidenthub.analysis.DbState',
         'org.springframework.boot.loader.launch.PropertiesLauncher',
         ENV['DB_URL'].rsplit('/', 1)[0] + '/', 'hub_ro', 'hub_ro', 'watch'],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    print('incident', flush=True)
    if args.case == 'surge':
        hammer(users, stop)
    elif args.case == 'cpu':
        hogs = [subprocess.Popen(['sh', '-c', 'while :; do :; done']) for _ in range(args.hogs)]
    elif args.case in ('gc', 'blocked', 'slowcall'):
        open(fault_file, 'w').write(args.case)
        if args.case == 'gc':
            POINTS[0] = 1500  # 요청 수는 그대로, 요청마다 메모리를 많이 쓰게 한다.
    else:
        # 트랜잭션을 열고 행을 잠근 뒤 커밋하지 않고 방치한 접속
        blocker = subprocess.Popen(['mariadb', '-n', '-S', args.socket, 'wte'], stdin=subprocess.PIPE,
                                   stdout=subprocess.DEVNULL)
        blocker.stdin.write(b'begin;\nselect * from crew_statistics for update;\n')
        blocker.stdin.flush()
    if args.case == 'lockpast':
        time.sleep(35)
        blocker.communicate(b'rollback;\n')
        print('lock released', flush=True)
        time.sleep(40)
    else:
        time.sleep(75)
    alert_at = int(time.time())
    state = watcher.communicate(timeout=60)[0].decode('utf-8')
    open(os.path.join(OUT, f'{args.case}-db.txt'), 'w', encoding='utf-8').write(state)
    threads = subprocess.run(
        ['java', '-Dstdout.encoding=UTF-8', '-cp', HUB_JAR, '-Dloader.main=io.incidenthub.analysis.ThreadDumps',
         'org.springframework.boot.loader.launch.PropertiesLauncher', BASE + '/actuator/threaddump', 'com.waytoearth'],
        capture_output=True, encoding='utf-8', check=True).stdout
    open(os.path.join(OUT, f'{args.case}-threads.txt'), 'w', encoding='utf-8').write(threads)
    print(threads, flush=True)
    print(state, flush=True)
    text = open(log_path, errors='replace').read()
    open(os.path.join(OUT, f'{args.case}-until-alert.log'), 'w').write(text[:before] + text[before:][:600_000])
    lines = text[before:].splitlines()
    first = next((i for i, l in enumerate(lines) if 'ERROR' in l and 'Connection is not available' in l), None)
    if first is None:  # 연결 에러까지 안 간 장애는 처음 난 에러나 지연 알림으로 받는다.
        first = next((i for i, l in enumerate(lines) if ' ERROR ' in l or '-ERROR ' in l), None)
    if first is None:
        lines, first = [time.strftime('%H:%M:%S') + ' 알림: API 응답이 느려짐'], 0
        print('에러 로그 없음. 지연 알림으로 저장', flush=True)
    block = [lines[first]]
    for l in lines[first + 1:]:
        if len(block) >= 12 or re.match(r'^-?\d\d:\d\d:\d\d', l):
            break
        if not l.startswith('\tat ') or 'waytoearth' in l:
            block.append(l[:400])
    open(os.path.join(OUT, f'{args.case}-log.txt'), 'w').write('\n'.join(block) + '\n')
    series = {}
    for expr in re.findall(r"expr: '([^']+)'", open(HUB_YML).read()):
        query = urllib.parse.urlencode({'query': expr, 'start': alert_at - 1800, 'end': alert_at, 'step': 15})
        with urllib.request.urlopen(f'{PROM}/api/v1/query_range?{query}', timeout=10) as x:
            series[expr] = json.load(x)['data']['result']
    json.dump({'alertAt': alert_at, 'series': series}, open(os.path.join(OUT, f'{args.case}-metrics.json'), 'w'))
    print('saved', len(series), 'queries; symptom:', block[0][:200], flush=True)
finally:
    stop.set()
    for hog in hogs:
        hog.kill()
    for proc in (server, prom):
        if proc:
            proc.send_signal(signal.SIGTERM)
            proc.wait(60)

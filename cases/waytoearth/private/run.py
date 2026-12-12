"""웨이투어스 장애 케이스 재현. 분석 도구에는 이 폴더(private)를 읽히지 않는다.

사용: python3 run.py <1|2|3|all> --wte <웨이투어스 작업 폴더> --env <wte.env가 있는 폴더>
로컬 Docker DB(wte-incident-db)를 직접 고치므로 운영 환경에서는 실행하지 않는다.
"""
import argparse, base64, hashlib, hmac, json, os, signal, subprocess, sys, time, uuid
import urllib.error, urllib.parse, urllib.request
from datetime import datetime, timedelta, timezone

p = argparse.ArgumentParser()
p.add_argument('case', choices=['1', '2', '3', 'all'])
p.add_argument('--wte', required=True)
p.add_argument('--env', required=True)
args = p.parse_args()
WTE, RUN = os.path.expanduser(args.wte), os.path.expanduser(args.env)
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(RUN, 'results')
os.makedirs(OUT, exist_ok=True)
DB, BASE = 'wte-incident-db', 'http://localhost:8080'
KST = timezone(timedelta(hours=9))


def load_env():
    raw = subprocess.run(['bash', '-c', 'set -a; . ./wte.env; env -0'], cwd=RUN,
                         capture_output=True, check=True).stdout.decode()
    return dict(kv.split('=', 1) for kv in raw.split('\0') if '=' in kv)


ENV = load_env()


def sql(q):
    r = subprocess.run(['docker', 'exec', DB, 'mariadb', '-uwte', '-pwte-local', 'wte', '-N', '-e', q],
                       capture_output=True, text=True)
    if r.returncode:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def root_sql(q):
    subprocess.run(['docker', 'exec', '-i', DB, 'sh', '-c', 'mariadb -uroot -p"$MARIADB_ROOT_PASSWORD"'],
                   input=q, text=True, check=True)


def jwt(uid, role):
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b'=').decode()
    head = b64(json.dumps({'alg': 'HS512'}).encode())
    body = b64(json.dumps({'sub': str(uid), 'role': role, 'exp': int(time.time()) + 3600}).encode())
    sig = hmac.new(ENV['JWT_SECRET'].encode(), f'{head}.{body}'.encode(), hashlib.sha512).digest()
    return f'{head}.{body}.{b64(sig)}'


def call(method, path, token, body=None):
    r = urllib.request.Request(BASE + path, method=method,
                               data=None if body is None else json.dumps(body).encode(),
                               headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + token})
    with urllib.request.urlopen(r, timeout=20) as x:
        text = x.read().decode()
    return json.loads(text) if text.startswith('{') else text


# ---- 서버 ----

def server_pid():
    r = subprocess.run(['lsof', '-nP', '-t', '-iTCP:8080', '-sTCP:LISTEN'], capture_output=True, text=True)
    return [int(x) for x in r.stdout.split()]


def stop_server():
    """wte.pid에 적힌 서버만 끈다. 다른 프로세스가 8080을 쓰면 중단한다."""
    pids = server_pid()
    if not pids:
        return
    mine = int(open(os.path.join(RUN, 'wte.pid')).read().strip())
    if pids != [mine]:
        raise SystemExit(f'8080을 다른 프로세스({pids})가 쓰고 있어 중단합니다.')
    os.kill(mine, signal.SIGTERM)
    for _ in range(60):
        if not server_pid():
            return
        time.sleep(1)
    raise SystemExit('서버가 꺼지지 않습니다.')


def start_server(log, sentry):
    env = dict(ENV)
    if not sentry:
        env['SENTRY_DSN'] = ''
    jar = 'build/libs/waytoearth-backend-0.0.1-SNAPSHOT.jar'
    proc = subprocess.Popen(['java', '-jar', jar], cwd=WTE, env=env, stdout=open(log, 'w'),
                            stderr=subprocess.STDOUT, start_new_session=True)
    open(os.path.join(RUN, 'wte.pid'), 'w').write(str(proc.pid))
    for _ in range(120):
        time.sleep(2)
        if proc.poll() is not None:
            raise SystemExit(f'서버가 시작 중에 종료됨: {log}')
        try:
            urllib.request.urlopen(BASE + '/v1/admin/ops/incidents/affected', timeout=3)
            return
        except urllib.error.HTTPError:
            return  # 401/403이면 떠 있는 것
        except Exception:
            pass
    raise SystemExit('서버 시작 시간 초과')


def build():
    subprocess.run(['bash', './gradlew', 'bootJar', '-q'], cwd=WTE, env=ENV, check=True)


# ---- 데이터 ----

def new_crew():
    """케이스마다 새 사용자와 크루를 만든다. 이전 케이스의 영향을 받지 않는다."""
    kakao = int(time.time() * 1000) % 1_000_000_000
    n = 'NOW(6),NOW(6)'
    sql("insert into users(created_at,updated_at,is_onboarding_completed,is_pace_coach_enabled,kakao_id,role) "
        f"values({n},0,0,{kakao},'USER')")
    user = int(sql(f'select user_id from users where kakao_id={kakao}'))
    # version을 비우면 Spring Data가 새 객체로 보고 삭제를 건너뛴다.
    sql("insert into crews(created_at,updated_at,current_members,max_members,name,owner_id,version) "
        f"values({n},1,10,'case-{kakao}',{user},0)")
    crew = int(sql(f"select id from crews where name='case-{kakao}'"))
    sql("insert into crew_members(created_at,updated_at,joined_at,role,crew_id,user_id) "
        f"values({n},NOW(6),'OWNER',{crew},{user})")
    return user, crew


def run_once(user, meters, seconds):
    token, session = jwt(user, 'USER'), str(uuid.uuid4())
    call('POST', '/v1/running/start', token, {'sessionId': session, 'runningType': 'SINGLE'})
    call('POST', '/v1/running/complete', token,
         {'sessionId': session, 'distanceMeters': meters, 'durationSeconds': seconds,
          'averagePaceSeconds': round(seconds * 1000 / meters), 'calories': 100, 'routePoints': []})


def wait_done(minutes=6):
    end = time.time() + minutes * 60
    while time.time() < end:
        if sql("select count(*) from crew_stat_update_outbox where status='PENDING'") == '0':
            return
        time.sleep(5)
    raise SystemExit('PENDING이 남아 있습니다.')


def window():
    now = datetime.now(KST)
    return {'from': (now - timedelta(minutes=30)).isoformat(timespec='seconds'),
            'to': (now + timedelta(minutes=1)).isoformat(timespec='seconds')}


def affected():
    q = urllib.parse.urlencode({'type': 'LOST', **window()})
    return call('GET', '/v1/admin/ops/incidents/affected?' + q, jwt(admin, 'ADMIN'))


def failed_rows():
    out = sql("select id,crew_id,distance_km from crew_stat_update_outbox where status='FAILED' order by id")
    return [line.split('\t') for line in out.splitlines()]


def save_symptom(case, log):
    """분석 도구에 줄 증상: 최종 실패 로그 첫 건과 스택 일부."""
    lines = open(log, errors='replace').read().splitlines()
    i = next((i for i, l in enumerate(lines) if '최종 실패' in l), None)
    if i is None:
        raise SystemExit('최종 실패 로그가 없습니다.')
    block = [lines[i]]
    for l in lines[i + 1:]:
        if len(block) >= 80 or (l[:2].isdigit() and l[2:3] == ':'):
            break
        keep = 'waytoearth' in l or l.startswith('Caused by') or not l.startswith('\tat ')
        if keep:
            block.append(l[:400])
    open(os.path.join(OUT, f'case{case}-log.txt'), 'w').write('\n'.join(block) + '\n')


# ---- 케이스 ----

def case1():
    patch = os.path.join(HERE, 'case1-bug.patch')
    stop_server()
    subprocess.run(['git', 'apply', patch], cwd=WTE, check=True)
    try:
        build()
        log = os.path.join(OUT, 'case1-server.log')
        start_server(log, sentry=False)
        user, crew = new_crew()
        for meters, seconds in [(5000, 1500), (3000, 1000), (5000, 1500), (3000, 1100)]:
            run_once(user, meters, seconds)
        wait_done()
        rows = failed_rows()
        ok = len(rows) == 2 and all(r[1] == str(crew) and r[2] == '3.00' for r in rows)
        result = {'runs': 4, 'expected': '3.00km 2건만 실패', 'failed': rows, 'affected': affected(), 'match': ok}
        save_symptom(1, log)
        return result
    finally:
        stop_server()
        subprocess.run(['git', 'apply', '-R', patch], cwd=WTE, check=True)
        build()


def case2():
    stop_server()
    log = os.path.join(OUT, 'case2-server.log')
    start_server(log, sentry=False)
    user, crew = new_crew()
    sql('rename table crew_statistics to crew_statistics_off')  # 잠깐의 일시 장애
    try:
        for _ in range(2):
            run_once(user, 1000, 300)
        time.sleep(2)
    finally:
        sql('rename table crew_statistics_off to crew_statistics')
    call('DELETE', f'/v1/crews/{crew}', jwt(user, 'USER'))  # 반영이 밀린 사이에 크루 삭제
    if sql(f'select count(*) from crews where id={crew}') != '0':
        raise SystemExit('크루가 삭제되지 않았습니다.')
    wait_done()
    rows = failed_rows()
    ok = len(rows) == 2 and all(r[1] == str(crew) for r in rows)
    before = affected()
    ok_api = before.get('status') == 'OK' and before.get('ids') == [r[0] for r in rows]
    save_symptom(2, log)
    w = window()
    call('POST', '/v1/admin/ops/incidents/recover', jwt(admin, 'ADMIN'),
         {'type': 'LOST', 'conditions': w, 'ids': [r[0] for r in rows], 'dryRun': False,
          'requestId': 'case2-' + uuid.uuid4().hex})
    wait_done()
    after = failed_rows()
    return {'runs': 2, 'expected': '삭제된 크루의 2건 실패, 복구해도 다시 실패', 'failed': rows,
            'affected': before, 'failedAfterRecover': after,
            'match': ok and ok_api and [r[0] for r in after] == [r[0] for r in rows]}


def case3():
    tables = sql('show tables').split()
    revoke = "REVOKE ALL PRIVILEGES ON wte.* FROM 'wte'@'%';" + ''.join(
        f"GRANT {'SELECT, INSERT' if t == 'crew_statistics' else 'ALL PRIVILEGES'} ON wte.{t} TO 'wte'@'%';"
        for t in tables)
    restore = "GRANT ALL PRIVILEGES ON wte.* TO 'wte'@'%';" + ''.join(
        f"REVOKE ALL PRIVILEGES ON wte.{t} FROM 'wte'@'%';" for t in tables)
    stop_server()
    user, crew = new_crew()
    log = os.path.join(OUT, 'case3-server.log')
    root_sql(revoke)
    try:
        start_server(log, sentry=False)  # 권한 변경은 새 연결부터 확실히 적용된다
        for _ in range(3):
            run_once(user, 1000, 300)
        wait_done()
        rows = failed_rows()
        found = affected()
        save_symptom(3, log)
    finally:
        stop_server()
        root_sql(restore)
    ok = len(rows) == 3 and all(r[1] == str(crew) for r in rows) and found.get('ids') == [r[0] for r in rows]
    return {'runs': 3, 'expected': '권한 때문에 3건 실패', 'failed': rows, 'affected': found, 'match': ok}


existing = sql("select user_id from users where role='ADMIN' limit 1")
if not existing:
    sql("insert into users(created_at,updated_at,is_onboarding_completed,is_pace_coach_enabled,kakao_id,role) "
        "values(NOW(6),NOW(6),0,0,1002,'ADMIN')")
    existing = sql("select user_id from users where kakao_id=1002")
admin = int(existing)

results = {}
try:
    for n in (['1', '2', '3'] if args.case == 'all' else [args.case]):
        sql('delete from crew_stat_update_outbox')
        print(f'--- case {n}', flush=True)
        results[n] = {'1': case1, '2': case2, '3': case3}[n]()
        print(json.dumps(results[n], ensure_ascii=False), flush=True)
finally:
    sql('delete from crew_stat_update_outbox')
    json.dump(results, open(os.path.join(OUT, 'results.json'), 'w'), ensure_ascii=False, indent=1)
    stop_server()
    start_server(os.path.join(RUN, 'wte.log'), sentry=True)  # 원래 설정으로 다시 띄운다
    print('server restored', flush=True)

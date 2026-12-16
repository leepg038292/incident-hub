#!/usr/bin/env python3
"""Claude Code PreToolUse 훅. 규칙을 AI의 기억에 맡기지 않고 도구 호출 단계에서 막는다.

1. `git commit` 직전: 재현 규칙 파일이 바뀌었는데 규칙 변경 기록이 없으면 막는다.
2. `git commit`/`git push`: 명령 문구에 '측정했다' 류 주장이 있는데 결과 파일(out*.txt)이 이번 변경에 없으면 경고한다.
3. 검증용 정답 폴더(holdout-answers)를 읽으려는 도구 호출을 막는다.
막을 때는 종료코드 2와 이유를 stderr 로 낸다.
"""
import json, re, subprocess, sys

data = json.load(sys.stdin)
tool = data.get("tool_name", "")
inp = data.get("tool_input", {}) or {}
blob = json.dumps(inp, ensure_ascii=False)


def block(msg):
    print(msg, file=sys.stderr)
    sys.exit(2)


# 3. 검증용 정답 파일 읽기 차단
if re.search(r"holdout[-_]answers", blob, re.I):
    block("검증용 정답 폴더(holdout-answers)는 읽지 않는다. 결과를 낸 뒤 사람이 연다.")

if tool == "Bash":
    cmd = inp.get("command", "")
    if re.search(r"\bgit\s+commit\b", cmd):
        r = subprocess.run([sys.executable, "scripts/check_ledger.py", "--staged"], capture_output=True, text=True)
        if r.returncode != 0:
            block(r.stdout + r.stderr)
    if re.search(r"\bgit\s+(commit|push)\b", cmd) and re.search(r"(측정했|재[었봤]|돌려\s*봤|확인했)", cmd):
        staged = subprocess.run(["git", "diff", "--cached", "--name-only"], capture_output=True, text=True).stdout
        if not re.search(r"out.*\.txt|eval-|holdout", staged):
            print("경고: 커밋 문구가 측정 결과를 주장한다. 이번 변경에 결과 파일이 없다. "
                  "실제로 잰 것만 쓰고, 안 쟀으면 '아직 재지 않았다'로 쓴다.", file=sys.stderr)
sys.exit(0)

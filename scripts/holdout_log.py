#!/usr/bin/env python3
"""검증용(holdout) 케이스 실행 기록. 추가만 하는 로그에 코드 상태와 케이스 번호를 남긴다.

사용: python3 scripts/holdout_log.py CASE_ID [CASE_ID ...]   # 실행 직전에 부른다
- 로그 위치: 환경변수 HOLDOUT_LOG (기본 ~/.incident-hub/holdout-runs.log). 저장소 밖에 둬라.
- 재현 규칙 파일(Reproducer/Symptoms/Sandbox)의 내용 해시와 git SHA를 함께 적는다.
- 같은 케이스를 이전과 다른 규칙 해시로 다시 돌리면 "개발용으로 옮겨라"고 알리고 종료코드 3을 낸다.
  (규칙을 고친 뒤 다시 돌린 케이스는 더 이상 검증용이 아니다.)
"""
import datetime, hashlib, json, os, pathlib, subprocess, sys

RULE_FILES = (
    "src/main/java/io/incidenthub/verify/Reproducer.java",
    "src/main/java/io/incidenthub/verify/Symptoms.java",
    "src/main/java/io/incidenthub/verify/Sandbox.java",
)


def rule_hash():
    h = hashlib.sha256()
    for f in RULE_FILES:
        h.update(pathlib.Path(f).read_bytes())
    return h.hexdigest()[:12]


def main(cases):
    log = pathlib.Path(os.environ.get("HOLDOUT_LOG", "~/.incident-hub/holdout-runs.log")).expanduser()
    log.parent.mkdir(parents=True, exist_ok=True)
    past = [json.loads(l) for l in log.read_text().splitlines() if l.strip()] if log.exists() else []
    sha = subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    dirty = bool(subprocess.run(["git", "status", "--porcelain", "--"] + list(RULE_FILES),
                                capture_output=True, text=True).stdout.strip())
    rules = rule_hash()
    burned = []
    for case in cases:
        earlier = {p["rules"] for p in past if p["case"] == case}
        if earlier and rules not in earlier:
            burned.append(case)
    with log.open("a") as out:
        for case in cases:
            out.write(json.dumps({"at": datetime.datetime.now().isoformat(timespec="seconds"), "case": case,
                                  "sha": sha, "rules": rules, "dirty": dirty}, ensure_ascii=False) + "\n")
    if dirty:
        print("⚠ 재현 규칙 파일에 커밋하지 않은 변경이 있다. 어떤 코드로 돌렸는지 SHA만으로는 알 수 없다.")
    if burned:
        print("⚠ 규칙이 바뀐 뒤 다시 돌린 케이스:", ", ".join(burned))
        print("  이 케이스는 규칙을 본 뒤라 검증용이 아니다. 개발용으로 옮기고 새 검증용 케이스로 재라.")
        return 3
    print(f"기록함: 케이스 {len(cases)}개, 규칙 해시 {rules}, SHA {sha}")
    return 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    sys.exit(main(sys.argv[1:]))

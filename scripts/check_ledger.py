#!/usr/bin/env python3
"""재현 규칙 파일을 고쳤는데 규칙 변경 기록 표에 새 줄이 없으면 실패한다.

사용:
  python3 scripts/check_ledger.py --staged            # 커밋 직전(git hook, Claude Code 훅)
  python3 scripts/check_ledger.py BASE HEAD           # CI: BASE..HEAD 변경 전체
규칙 파일 목록은 RULE_FILES. 표는 docs/l2-eval-protocol.md 의 '### 규칙 변경 기록' 아래 `| ` 줄이다.
새 줄은 열 5개(커밋, 규칙, 동기가 된 사례, 방향, 짝 시험)이고 방향은 정해진 단어여야 한다.
"""
import re, subprocess, sys

RULE_FILES = (
    "src/main/java/io/incidenthub/verify/Reproducer.java",
    "src/main/java/io/incidenthub/verify/Symptoms.java",
    "src/main/java/io/incidenthub/verify/Sandbox.java",
)
PROTOCOL = "docs/l2-eval-protocol.md"
DIRECTIONS = ("엄격해짐", "느슨해짐", "버그수정", "일반화")


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def main(argv):
    if argv[:1] == ["--staged"]:
        names = git("diff", "--cached", "--name-only").split()
        diff_args = ["diff", "--cached", "-U0", "--", PROTOCOL]
    elif len(argv) == 2:
        names = git("diff", "--name-only", f"{argv[0]}..{argv[1]}").split()
        diff_args = ["diff", "-U0", f"{argv[0]}..{argv[1]}", "--", PROTOCOL]
    else:
        print(__doc__)
        return 2

    changed = [n for n in names if n in RULE_FILES]
    if not changed:
        return 0

    added = [l[1:] for l in git(*diff_args).splitlines()
             if l.startswith("+") and not l.startswith("+++")]
    rows = [l for l in added if re.match(r"\|\s*`?[0-9a-f가-힣 ]", l) and l.count("|") >= 6
            and not re.match(r"\|[-| ]+\|$", l.strip())]
    problems = []
    if not rows:
        problems.append("표에 새 줄이 없다")
    for row in rows:
        cells = [c.strip() for c in row.strip().strip("|").split("|")]
        if len(cells) != 5:
            problems.append(f"열이 {len(cells)}개다(5개여야 함): {row[:60]}")
        elif not any(d in cells[3] for d in DIRECTIONS):
            problems.append(f"방향이 {DIRECTIONS} 중 하나가 아니다: {cells[3]}")
        elif "느슨해짐" in cells[3] and not cells[4]:
            problems.append("느슨해지는 변경인데 짝 시험 칸이 비었다")
    if problems:
        print("재현 규칙 파일이 바뀌었는데 규칙 변경 기록이 맞지 않는다:")
        for n in changed:
            print("  바뀐 파일:", n)
        for p in problems:
            print("  -", p)
        print(f"  {PROTOCOL} 의 '규칙 변경 기록' 표에 줄을 더하고 다시 시도하라.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

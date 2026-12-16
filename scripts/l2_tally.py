#!/usr/bin/env python3
"""L2 시험 결과 파일(out-*.txt)에서 표를 계산한다. 사람이 손으로 쓴 숫자를 쓰지 않으려는 용도다.

사용: python3 scripts/l2_tally.py DIR [DIR ...]
각 out-*.txt 의 첫 줄은 `재현됨 | 설명`, `재현못함 | 설명`, `확인불가 | 설명` 꼴이다.
같은 이름으로 남은 모델 테스트 파일(out-*.txt.try*.java)의 개수도 세서,
"모델이 테스트를 안 썼는데 재현못함으로 보이는" 경우를 따로 표시한다. 그런 결과는 장치의 변별력을 보여주지 못한다.
"""
import pathlib, re, sys

VERDICTS = ("재현됨", "재현못함", "확인불가")


def main(dirs):
    rows = []
    for d in dirs:
        for f in sorted(pathlib.Path(d).glob("out*.txt")):
            text = f.read_text(errors="replace").strip()
            first = text.splitlines()[0] if text else ""
            verdict = next((v for v in VERDICTS if first.startswith(v)), "읽을 수 없음")
            tests = len(list(f.parent.glob(f.name + ".try*.java")))
            rows.append((str(f), verdict, tests, first.split("|", 1)[-1].strip()[:70]))
    if not rows:
        print("결과 파일이 없다")
        return 1
    print(f"{'파일':45} {'판정':8} {'작성된 테스트':>12}  비고")
    for path, verdict, tests, note in rows:
        flag = ""
        if tests == 0 and verdict != "재현됨":
            flag = "  ⚠ 테스트 없음: 장치가 아니라 모델의 읽기 판단일 뿐"
        print(f"{path[-45:]:45} {verdict:8} {tests:>12}  {note}{flag}")
    reproduced = [r for r in rows if r[1] == "재현됨"]
    print(f"\n합계 {len(rows)}건: " + ", ".join(f"{v} {sum(r[1] == v for r in rows)}" for v in VERDICTS)
          + f", 테스트 없이 끝난 {sum(r[2] == 0 and r[1] != '재현됨' for r in rows)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:] or ["."]))

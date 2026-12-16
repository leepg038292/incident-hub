#!/usr/bin/env python3
"""채점 결과를 키(버전·장애·회차)와 합쳐 다시 센다. 사람이 직접 볼 `확정` 답안 목록도 낸다.

사용: python3 scripts/eval_tally.py [docs/eval-2026-12-16]
답안 원문은 answers-round1/, answers-round2/ 의 장애별 파일에서 `### G###` 블록으로 찾는다.
"""
import json, sys, collections, pathlib

root = pathlib.Path(sys.argv[1] if len(sys.argv) > 1 else "docs/eval-2026-12-16")
for rnd in ("round1", "round2"):
    key = json.loads((root / f"{rnd}-key.json").read_text())
    grade = json.loads((root / f"{rnd}-grades.json").read_text())
    missing = set(key) ^ set(grade)
    print(f"== {rnd}: 키 {len(key)}건, 채점 {len(grade)}건" + (f", 불일치 {sorted(missing)}" if missing else ""))
    agg = collections.defaultdict(lambda: collections.Counter())
    for gid, k in key.items():
        g = grade[gid]
        a = agg[k["ver"]]
        a["n"] += 1
        a["top=2"] += g["top"] == 2
        a["top=0"] += g["top"] == 0
        a["correct_refuted"] += g["correct_refuted"] > 0
        a["wrong_confirmed"] += bool(g["wrong_confirmed"])
        for t in k["tiers"]:
            a["등급:" + t] += 1
    for ver, c in agg.items():
        print(" ", ver, dict(c))
        # "틀린 확정 0건"만 보면 확정을 안 낼수록 좋아 보인다. 확정을 낸 비율과 그중 맞은 비율을 같이 본다.
        n = c["n"]
        gave = sum(1 for gid, k in key.items() if k["ver"] == ver and "확정" in k["tiers"])
        wrong = c["wrong_confirmed"]
        print(f"    확정 적용률 {gave}/{n} ({gave / n:.0%}), 그중 틀린 확정 답안 {wrong}"
              + (f" → 확정 정확도 {(gave - wrong) / gave:.0%}" if gave else " → 확정이 없어 정확도를 낼 수 없음"))
    # 사람이 다시 볼 대상: 확정이 하나라도 있는 답안, 맞는 원인을 반박한 답안
    review = [gid for gid, k in key.items() if "확정" in k["tiers"] or grade[gid]["correct_refuted"] > 0]
    print("  사람이 다시 볼 답안:", len(review), sorted(review))

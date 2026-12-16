# 교차 검증 요청서 (다른 AI 도구용)

이 문서는 incident-hub의 "분석 정확도" 작업(2026-12-15~16)을 독립적으로 검증받기 위한 것이다. 작업한 쪽(Claude)이 쓴 주장을 그대로 믿지 말고, 코드와 원자료로 직접 확인해 달라.

## 1. 프로젝트 한 줄
장애 알림이 오면 로그, 지표, DB 상태, 스레드 덤프, 코드를 모아 원인 가설을 세우고 근거로 검증해 등급(확정/추정/미확정/반박)을 매기는 허브. 첫 대상 서비스는 WayToEarth. 모델은 `claude -p`(haiku).

## 2. 검증받고 싶은 주장과 근거 위치
| # | 주장 | 어디서 확인 |
|---|---|---|
| A | 12-15 변경(유형 분류, 다시 읽기, 다시 읽어 확인해야 확정)은 정확도를 올리지 못했다. 맨 위 가설 정답 59/70(이전) → 56/70(이후) | `docs/eval-2026-12-16/round1-*.json`, `docs/work-log.md` 12-16 절 |
| B | 4단계(확정 조건 완화, 표본 일부만 보여도 반박 금지, 가설에 세부 쓰지 않기)로 이전 수준(29/35)을 회복했다. 이전을 넘지는 못했다 | `round2-*.json`, `docs/work-log.md` |
| C | 이후 버전의 x 하락은 수집 개선이 녹화 자료에 없었기 때문이다(녹화가 12-14, 수집 개선이 12-15) | `cases/waytoearth/metrics/recorded-blind/x-db.txt` |
| D | 증상(오류 번호)만 비교하는 L2 재현 검증은 맞는 원인과 틀린 원인을 가르지 못한다(1차 시험: 둘 다 재현됨) | `docs/work-log.md`, `verify/Reproducer.java` |
| E | 틀린 확정(틀린 원인이 확정으로 나감)은 이전·이후 모두 0건이다 | `round*-grades.json`의 `wrong_confirmed` |

채점 JSON의 키(G001…)는 `round*-key.json`으로 버전(old/new)과 장애, 회차에 연결된다. `grades`의 필드는 top(2 정확/1 방향만/0 틀림), any, correct_refuted, wrong_confirmed, tier_of_top.

## 3. 특히 의심해 달라는 곳
1. **채점이 Claude다.** 같은 계열 모델의 채점이라 편향이 있을 수 있다. 일부 블록(특히 top=1, top=0, correct_refuted>0)을 정답 설명(`cases/waytoearth/private/regrade/make4.py`의 `truth`)과 직접 대조해 달라.
2. **과적합.** slowcall, z, x는 작업자가 원인을 열어 보고 프롬프트를 고쳤다. 같은 케이스로 측정했다.
3. **replay 한계.** 비교는 녹화 자료를 다시 틀어 주는 방식이라 "지금 다시 읽기"가 알림 시점 기록을 돌려준다. 확정 조건이 실제보다 쉽게 통과한다.
4. **표본이 작다.** 장애당 5회, 한 서비스. 1~2건 차이를 의미 있다고 해석하지 않았는지 봐 달라.
5. **판정 코드의 허점.** `analysis/HypothesisLoop.java`의 `grade()`와 `Evidence.java`의 `confirmedNow`, `observed`. 확정이 잘못 붙거나 맞는 가설이 잘못 내려가는 경로가 있는지.
6. **L2(재현 검증).** `verify/Reproducer.java`, `Sandbox.java`, `Symptoms.java`. (a) 격리가 정말 막히는지(네트워크, 비밀, 권한), (b) 모델이 쓴 테스트가 오류 문장을 직접 찍어 통과하는 우회, (c) 주석·문자열로 가설 클래스를 부른 척하는 우회가 다 막혔는지, (d) 증상 비교가 너무 느슨하거나 엄격한지.
7. **보안.** 모델에 주는 입력(로그, 코드)에 비밀이 섞이는 경로, `Masker`, `Sandbox`의 Docker 옵션(`--cap-drop ALL` 등).

## 4. 읽는 순서
`docs/work-log.md`(12-15, 12-16 절) → `docs/diagnosis-evidence-audit.md` → `analysis/HypothesisLoop.java` → `analysis/Evidence.java` → `verify/*` → 테스트(`src/test`).

## 5. 돌려 볼 수 있는 것
- 단위 테스트: `./gradlew test --offline` (65개, Docker 없으면 Sandbox 테스트는 건너뜀)
- 비교 실행과 재현 시험은 Mac의 Claude 로그인과 Docker가 필요하다. 원자료(JSON)로 숫자 재계산만 해도 A, B, E는 확인된다.
- 집계 재계산 예: `round1-grades.json`의 top을 `round1-key.json`의 ver별로 세어 보면 된다.

## 6. 받고 싶은 답
- 위 주장 A~E 각각: 맞음 / 틀림 / 근거 부족, 한 줄 이유
- 작업자가 놓친 결함이나 과장, 코드 버그(파일과 줄)
- 결론을 바꿔야 할 만큼 큰 문제가 있으면 맨 위에 적을 것
- 확인하지 못한 것은 확인하지 못했다고 쓸 것


## 추가(교차 검증 후)
- 답안 원문, 채점 지침, 집계 스크립트를 `docs/eval-2026-12-16/`에 추가했다(`MANIFEST.md` 참고). `python3 scripts/eval_tally.py`로 집계를 다시 낼 수 있다.
- L2 재현만으로 확정하던 경로는 껐다(`e2bf378`). 시험 1~5차는 `docs/work-log.md` 마지막 절에 있다.

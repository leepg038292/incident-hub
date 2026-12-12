#!/usr/bin/env bash
# hub를 띄우고 시험 알림을 하나 보내 Slack 연결을 확인한다. 토큰은 저장하지 않는다.
set -euo pipefail
cd "$(dirname "$0")/.."

[ -n "${SLACK_BOT_TOKEN:-}" ] || { read -rsp "봇 토큰(xoxb-, 입력해도 화면에 안 보임): " SLACK_BOT_TOKEN; echo; }
[ -n "${SLACK_CHANNEL:-}" ] || read -rp "채널 ID(C로 시작): " SLACK_CHANNEL
export SLACK_BOT_TOKEN SLACK_CHANNEL
export HUB_ALERT_TOKEN=local-alert HUB_ADMIN_TOKEN=local-admin HUB_DB_URL=jdbc:h2:mem:slacktest

./gradlew bootJar -q
java -jar build/libs/incident-hub-0.1.0-SNAPSHOT.jar &
HUB=$!
trap 'kill $HUB 2>/dev/null || true' EXIT

for _ in $(seq 60); do
    curl -s -o /dev/null http://localhost:8090/api/incidents/0 && break
    sleep 1
done
curl -sS -X POST http://localhost:8090/alerts \
    -H "Authorization: Bearer local-alert" -H "Content-Type: application/json" \
    -d '{"service":"waytoearth","type":"LOST","dedupKey":"slack-test","message":"slack test"}'
echo
echo "Slack 채널을 확인하세요. 'Slack error:' 줄이 보이면 그 줄을 알려 주세요. 끝내려면 Ctrl+C"
wait $HUB

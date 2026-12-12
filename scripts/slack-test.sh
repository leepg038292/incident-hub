#!/usr/bin/env bash
# hub를 띄우고 시험 알림을 하나 보내 Slack 연결을 확인한다. 토큰은 저장하지 않는다.
set -euo pipefail
cd "$(dirname "$0")/.."

[ -n "${SLACK_BOT_TOKEN:-}" ] || { read -rsp "봇 토큰(xoxb-, 입력해도 화면에 안 보임): " SLACK_BOT_TOKEN; echo; }
[ -n "${SLACK_CHANNEL:-}" ] || read -rp "채널 ID(C로 시작): " SLACK_CHANNEL
# 승인 버튼을 시험할 때만 필요하다. Enter를 누르면 건너뛴다.
[ -n "${SLACK_SIGNING_SECRET:-}" ] || { read -rsp "Signing Secret (버튼을 안 쓰면 Enter): " SLACK_SIGNING_SECRET; echo; }
[ -n "${SLACK_APPROVERS:-}" ] || read -rp "승인할 내 멤버 ID (U로 시작, 버튼을 안 쓰면 Enter): " SLACK_APPROVERS
export SLACK_BOT_TOKEN SLACK_CHANNEL SLACK_SIGNING_SECRET SLACK_APPROVERS

# 터널로 외부에 열릴 수 있으므로 실행할 때마다 새 토큰을 만든다.
export HUB_ALERT_TOKEN="$(openssl rand -hex 24)" HUB_ADMIN_TOKEN="$(openssl rand -hex 24)"
export HUB_DB_URL=jdbc:h2:mem:slacktest

./gradlew bootJar -q
java -jar build/libs/incident-hub-0.1.0-SNAPSHOT.jar &
HUB=$!
trap 'kill $HUB 2>/dev/null || true' EXIT

for _ in $(seq 60); do
    curl -s -o /dev/null http://localhost:8090/api/incidents/0 && break
    sleep 1
done
# Sentry를 연결했다면 시험 알림을 보내지 않고 Sentry 알림을 기다린다.
if [ -z "${SENTRY_CLIENT_SECRET:-}" ]; then
curl -sS -X POST http://localhost:8090/alerts \
    -H "Authorization: Bearer $HUB_ALERT_TOKEN" -H "Content-Type: application/json" \
    -d '{"service":"waytoearth","type":"LOST","dedupKey":"slack-test","message":"slack test"}'
echo
else
echo "Sentry 알림을 기다립니다 (POST /webhooks/sentry)"
fi
echo "Slack 채널을 확인하세요. 'Slack error:' 줄이 보이면 그 줄을 알려 주세요. 끝내려면 Ctrl+C"
wait $HUB

#!/usr/bin/env bash
# 실제 PostgreSQL 에 연결해 역할별 기동을 확인한다. API 는 같은 포트와 DB 로 두 번 시작하고 종료한다.
# DB_URL, DB_USERNAME, DB_PASSWORD 가 필요하다. 저장소 루트에서 실행한다.
set -euo pipefail

jar=backend/apps/api/build/libs/api.jar
logs=backend/build/startup-logs
base=http://127.0.0.1:18080
mkdir -p "$logs"
pid=
trap '[ -z "$pid" ] || kill "$pid" 2>/dev/null || true' EXIT

status() { curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$1" || true; }

expect() {
  if [ "$2" != "$3" ]; then
    echo "$1: 기대 $2, 실제 $3"
    tail -n 60 "$logs"/*.log
    exit 1
  fi
  echo "$1: $3"
}

# 이미 떠 있는 다른 서버의 응답을 새 API 로 착각하지 않게 한다
expect "시작 전 18080 응답 없음" 000 "$(status $base/actuator/health)"

for round in 1 2; do
  java -jar "$jar" > "$logs/api-$round.log" 2>&1 &
  pid=$!
  for _ in $(seq 60); do
    [ "$(status $base/actuator/health)" = 200 ] && break
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
  done
  expect "api $round 회차 health" 200 "$(status $base/actuator/health)"
  expect "api $round 회차 인증 없는 요청" 401 "$(status $base/api/v1/channels)"
  kill -TERM "$pid"
  code=0
  wait "$pid" || code=$?
  pid=
  expect "api $round 회차 종료 코드(SIGTERM)" 143 "$code"
done

# HTTP 가 없는 역할은 로그로 기동을 확인한다. 브로커는 없다. orchestrator 의 결과 이벤트 구독은 연결 실패 경고를 남기며
# 계속 다시 연결하고, relay 는 보낼 명령이 없어 DB 조회만 확인한다
for role in orchestrator worker; do
  SPRING_PROFILES_ACTIVE=$role PROVIDER_MODE=fake KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:9 KAFKA_ENV=ci \
    java -jar "$jar" > "$logs/$role.log" 2>&1 &
  pid=$!
  for _ in $(seq 60); do
    grep -q 'Started ContentFoundryApplication' "$logs/$role.log" && break
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
  done
  sleep 3
  alive=no
  if kill -0 "$pid" 2>/dev/null && grep -q 'Started ContentFoundryApplication' "$logs/$role.log"; then alive=yes; fi
  expect "$role 기동 3초 뒤 실행 중" yes "$alive"
  expect "$role relay 오류" 0 "$(grep -c 'outbox 를 처리하지 못했습니다' "$logs/$role.log" || true)"
  kill -TERM "$pid"
  code=0
  wait "$pid" || code=$?
  pid=
  expect "$role 종료 코드(SIGTERM)" 143 "$code"
done

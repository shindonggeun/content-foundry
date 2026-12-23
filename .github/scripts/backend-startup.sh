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

# 아직 할 일이 없는 역할은 기동한 뒤 바로 끝난다
for role in orchestrator worker; do
  code=0
  SPRING_PROFILES_ACTIVE=$role PROVIDER_MODE=fake timeout 60 java -jar "$jar" > "$logs/$role.log" 2>&1 || code=$?
  expect "$role 종료 코드" 0 "$code"
done

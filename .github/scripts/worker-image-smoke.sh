#!/usr/bin/env bash
# 저장소 루트에서 실행. Docker Compose 2.24.4 이상, OOM 시험은 cgroup v2가 필요하다.
set -euo pipefail

project=cf-smoke-$(openssl rand -hex 6)
export API_IMAGE=${1:?백엔드 이미지 필요}
mode=${2:-oom}
[[ $mode == oom || $mode == kill ]] || exit 2
export DB_URL=jdbc:postgresql://pg:5432/ci DB_USERNAME=ci DB_PASSWORD=ci-only
export SPRING_FLYWAY_USER=ci SPRING_FLYWAY_PASSWORD=ci-only AUTH_TRUSTED_PROXIES=127.0.0.1/32
export KAFKA_BOOTSTRAP_SERVERS=kafka:9092 KAFKA_ENV=ci PROVIDER_MODE=fake
export TEXT_PROVIDER=fake SEARCH_PROVIDER=fake AUTH_MFA_REQUIRED=true
export STORAGE_ENDPOINT='' STORAGE_BUCKET='' STORAGE_ACCESS_KEY='' STORAGE_SECRET_KEY=''
export PUSH_VAPID_PUBLIC_KEY='' PUSH_VAPID_PRIVATE_KEY='' PUSH_VAPID_SUBJECT=''
export CHATGPT_MODEL='' SEARXNG_URL=''
AUTH_MFA_ENCRYPTION_KEY=$(openssl rand -base64 32)
export AUTH_MFA_ENCRYPTION_KEY

# 외부 네트워크와 토큰 볼륨을 사용하지 않는다. 호스트 포트도 열지 않는다.
override=$(mktemp)
cat > "$override" <<'YAML'
networks:
  default:
    internal: true
volumes:
  chatgpt-tokens: !override {}
services:
  content-foundry-api:
    networks: !override [default]
  content-foundry-worker:
    # OOM 시험용 메모리만 늘릴 수 있게 하고 컨테이너 전체 한도는 512MiB로 유지한다.
    shm_size: 512m
  pg:
    image: postgres:17.9-alpine
    environment:
      POSTGRES_USER: ci
      POSTGRES_PASSWORD: ci-only
    healthcheck:
      test: [CMD, pg_isready, -h, 127.0.0.1, -U, ci]
      interval: 2s
      retries: 30
  kafka:
    image: apache/kafka:4.3.1
    environment:
      KAFKA_NODE_ID: 1
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_LISTENERS: PLAINTEXT://:9092,CONTROLLER://:9093
      KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://kafka:9092
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@kafka:9093
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
      KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS: 0
YAML
compose() {
  docker compose --env-file /dev/null -p "$project" \
    -f backend/apps/api/docker-compose-api.yml -f backend/apps/api/docker-compose-orchestrator.yml \
    -f backend/apps/api/docker-compose-worker.yml -f "$override" "$@"
}
cleanup() {
  if (( $? != 0 )); then compose logs --tail 40 || true; fi
  compose down -v
  rm -f "$override"
}
trap cleanup EXIT
sql() { docker exec "$pg" psql -XqAt -U ci -v ON_ERROR_STOP=1 -c "$1"; }
await_sql() {
  for _ in {1..150}; do
    [[ $(sql "$1") == "$2" ]] && return 0
    sleep 1
  done
  echo "DB 대기 시간 초과: $1 → $2" >&2
  return 1
}
start_role() {
  local role=content-foundry-$1 id
  compose up -d --wait --wait-timeout 150 "$role"
  id=$(compose ps -q "$role")
  for _ in {1..120}; do
    if docker logs "$id" 2>&1 | grep 'Started ContentFoundryApplication' >/dev/null; then break; fi
    sleep 1
  done
  docker logs "$id" 2>&1 | grep 'Started ContentFoundryApplication'
  [[ $(docker inspect -f '{{.State.Status}} {{.RestartCount}}' "$id") == 'running 0' ]]
  [[ $(docker exec "$id" id -u) == 10001 ]]
}
stop_role() {
  local id
  id=$(compose ps -q "content-foundry-$1")
  compose stop "content-foundry-$1"
  [[ $(docker inspect -f '{{.State.ExitCode}} {{.State.OOMKilled}}' "$id") == '143 false' ]]
}

compose up -d --wait pg kafka
pg=$(compose ps -q pg)
start_role api
start_role orchestrator
start_role worker
worker=$(compose ps -q content-foundry-worker)
sql "INSERT INTO channels (id, slug, locale, zone_id) VALUES (gen_random_uuid(), 'ci', 'ko-KR', 'UTC')"

# 출처가 없는 수집 작업을 실제 relay와 Kafka로 보낸다. 첫 조회를 잠가 실행 중인 시점을 고정한다.
hold_job() {
  sql "BEGIN; LOCK discovery_source_results IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep(180); COMMIT" &
  lock_pid=$!
  await_sql "SELECT count(*) FROM pg_locks WHERE relation='discovery_source_results'::regclass AND granted AND mode='AccessExclusiveLock'" 1
  sql "INSERT INTO jobs (id,channel_id,subject_type,subject_id,subject_version,type,parameter_hash,status,trace_id)
       SELECT gen_random_uuid(),id,'CHANNEL',id,0,'DISCOVERY_RUN',repeat('$1',64),'RETRY_WAIT','$1' FROM channels"
  await_sql "SELECT count(*) FROM pg_locks WHERE relation='discovery_source_results'::regclass AND NOT granted" 1
  [[ $(sql "SELECT status FROM jobs WHERE trace_id='$1'") == RUNNING ]]
}
release_job() {
  sql "SELECT pg_cancel_backend(pid) FROM pg_locks WHERE relation='discovery_source_results'::regclass AND granted AND mode='AccessExclusiveLock'"
  wait "$lock_pid" || true
}

hold_job a
if [[ $mode == oom ]]; then
  # 실제 한도를 먼저 확인한다. 작은 dd가 tmpfs를 채우면 가장 큰 프로세스인 JVM이 종료된다.
  [[ $(docker exec "$worker" cat /sys/fs/cgroup/memory.max) == 536870912 ]]
  docker exec "$worker" dd if=/dev/zero of=/dev/shm/pressure bs=1M count=512 || true
  for _ in {1..20}; do
    [[ $(docker inspect -f '{{.RestartCount}}' "$worker") == 1 ]] && break
    sleep 1
  done
  [[ $(docker inspect -f '{{.RestartCount}}' "$worker") == 1 ]]
  docker events --since 1m --until "$(date +%s.%N)" --filter "container=$worker" --filter event=oom --format '{{.Action}}' | grep -x oom
else
  # 메모리 제어가 없는 로컬 Docker 전용. CI는 반드시 OOM을 확인한다.
  docker kill "$worker"
  docker start "$worker"
fi
release_job
await_sql "SELECT status FROM jobs WHERE trace_id='a'" SUCCEEDED
[[ $(sql "SELECT string_agg(outcome, ',' ORDER BY attempt_no) FROM job_attempts") == LEASE_EXPIRED,SUCCEEDED ]]
echo "$mode 이후 lease 회수 및 재실행 성공"

hold_job b
stop_role worker &
stop_pid=$!
# 새 명령의 구독이 끝나고도 이미 수락한 작업은 처리해야 한다.
for _ in {1..30}; do
  if docker logs "$worker" 2>&1 | grep 'discovery-v1: Consumer stopped' >/dev/null; then break; fi
  sleep 0.2
done
docker logs "$worker" 2>&1 | grep 'discovery-v1: Consumer stopped'
[[ $(sql "SELECT status FROM jobs WHERE trace_id='b'") == RUNNING ]]
release_job
wait "$stop_pid"
[[ $(sql "SELECT status,attempt FROM jobs WHERE trace_id='b'") == 'SUCCEEDED|1' ]]
stop_role orchestrator
stop_role api

#!/usr/bin/env bash
# 이미지를 만들어 컨테이너를 바꾸고 확인한다. 확인에 실패하면 직전 이미지로 되돌린다.
#   TARGET=api|web REVISION=<전체 SHA> SOURCE=<그 커밋의 소스> ENV_FILE=<vault-env.sh 가 만든 파일> [ROLLBACK_DRILL=1]
# 종료 코드: 0 배포됨, 2 되돌림, 3 생략, 1 실패(로그의 안내를 본다)
set -euo pipefail
: "${TARGET:?}" "${REVISION:?}" "${SOURCE:?}" "${ENV_FILE:?}"

case "$TARGET" in
  api) compose_file="$SOURCE/backend/apps/api/docker-compose-api.yml"; dockerfile="$SOURCE/backend/apps/api/api.Dockerfile"; variable=API_IMAGE ;;
  web) compose_file="$SOURCE/frontend/docker-compose-web.yml"; dockerfile="$SOURCE/frontend/web.Dockerfile"; variable=WEB_IMAGE ;;
  *) echo "TARGET 은 api 나 web 이다" >&2; exit 1 ;;
esac
service="content-foundry-$TARGET"
image="$service:$REVISION"

compose() { env "$variable=$1" docker compose --env-file "$ENV_FILE" -f "$compose_file" "${@:2}"; }
container() { docker ps -q --filter "label=com.docker.compose.project=$1" | head -n 1; }

# API 를 바꾸기 전에 작업 역할을 비워 멈춰야 한다(docs/infra-integration.md 의 "올리는 순서"). 자동으로 멈추지 않는다
check_roles() {
  if [ "$TARGET" != api ]; then return 0; fi
  for role in orchestrator worker; do
    active="$(container "content-foundry-$role")"
    if [ -n "$active" ]; then
      echo "$role 가 떠 있다. 작업을 비우고 멈춘 뒤 다시 시작한다" >&2
      exit 1
    fi
  done
}

check_roles
running="$(container "$service")"
previous=
if [[ -n "$running" ]]; then
  # 수동으로 같은 SHA를 다시 빌드해도 원래 이미지 ID를 가리키도록 별도 태그를 보존한다.
  previous_id="$(docker inspect -f '{{.Image}}' "$running")"
  [[ "$previous_id" =~ ^sha256:[a-f0-9]{64}$ ]] || exit 1
  previous="$service:rollback-${previous_id#sha256:}"
  docker tag "$previous_id" "$previous"
fi
docker build --pull --label "org.opencontainers.image.revision=$REVISION" -f "$dockerfile" -t "$image" "$SOURCE"

echo "직전 이미지: ${previous:-없음}, 새 이미지: $image"

# 컨테이너 안에서 로그인 없이 업무 API 를 부르면 401 이어야 한다. web 은 API 까지 이어지는지도 함께 본다
unauthorized() {
  local id active revision
  id="$(container "$service")" || return 1
  [ -n "$id" ] || return 1
  active="$(docker inspect -f '{{.Image}}' "$id")" || return 1
  if [[ "$1" == "$image" ]]; then
    revision="$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$active")" || return 1
    [[ "$revision" == "$REVISION" ]] || return 1
    echo "$service 실행 이미지 revision=$revision"
  else
    [[ "$active" == "$previous_id" ]] || return 1
  fi
  case "$TARGET" in
    api) [ "$(docker exec "$id" curl -s -o /dev/null -w '%{http_code}' --max-time 10 http://127.0.0.1:18080/api/v1/channels)" = 401 ] ;;
    web) docker exec "$id" node -e \
      "fetch('http://127.0.0.1:3000/api/v1/channels', { signal: AbortSignal.timeout(10000) }).then((r) => process.exit(r.status === 401 ? 0 : 1), () => process.exit(1))" ;;
  esac
}
start() { compose "$1" up -d --no-build --wait --wait-timeout 240 && unauthorized "$1"; }

# 잠금 대기와 이미지 빌드 사이에 CI가 다시 실행됐을 수도 있다. 잠금 안에서는 기다리지 않는다.
CI_SHA="$REVISION" CI_MAX_POLLS=1 CI_MISSING_LIMIT=0 bash scripts/jenkins/wait-ci.sh
check_roles
bash scripts/jenkins/plan.sh
# 이 지점 뒤에는 새 push가 와도 기동 검사와 복귀를 중단하지 않는다.
if start "$image" && [ "${ROLLBACK_DRILL:-0}" != 1 ]; then
  echo "배포했다: $image"
  # 되돌릴 수 있게 직전 이미지와 최근 세 개를 남긴다
  docker images "$service" --format '{{.Repository}}:{{.Tag}}' | tail -n +4 | while read -r old; do
    [ "$old" = "$previous" ] || [ "$old" = "$image" ] || docker rmi "$old" > /dev/null || true
  done
  exit 0
fi

echo "확인에 실패했다: $image" >&2
compose "$image" logs --tail 40 >&2 || true
if [ -z "$previous" ]; then
  # 확인하지 못한 버전을 열어 두지 않는다. 컨테이너는 원인을 볼 수 있게 남긴다
  compose "$image" stop || true
  echo "되돌릴 이미지가 없어 멈춰 뒀다" >&2
  exit 1
fi
if start "$previous"; then
  echo "직전 이미지로 되돌렸다: $previous" >&2
  exit 2
fi
echo "되돌리지 못했다. 서버에서 컨테이너 상태를 확인한다: $previous" >&2
exit 1

#!/usr/bin/env bash
# 운영 잠금 안에서 호출한다. 0 교체 필요, 3 생략, 그 외 오류.
set -euo pipefail
: "${TARGET:?}" "${REVISION:?}" "${AUTO_DEPLOY:?}" "${CHECK_LATEST:?}"
[[ "$REVISION" =~ ^[0-9a-f]{40}$ ]] || exit 1
# tests는 각 Dockerfile.dockerignore가 이미지에 넣지 않는 경로만 적는다. 여기에 넣으면 그 변경만으로는 배포하지 않는다.
# src/main 아래의 같은 이름까지 빼지 않도록 모듈 자리를 고정한다. 모듈 깊이가 달라지면 생략하지 않고 배포한다.
case "$TARGET" in
  api) inputs=(backend); tests=('backend/*/*/src/test/**') ;;
  web)
    inputs=(frontend contracts/openapi.yaml)
    tests=('frontend/tests/**' 'frontend/e2e/**' frontend/playwright.config.ts frontend/vitest.config.ts) ;;
  *) exit 1 ;;
esac
if [[ "$CHECK_LATEST" == 1 ]]; then bash scripts/jenkins/latest.sh "$REVISION"; fi
if [[ "$AUTO_DEPLOY" == 0 ]]; then
  echo "$TARGET 수동 배포 $REVISION"
  exit 0
fi
[[ "$AUTO_DEPLOY" == 1 && "$CHECK_LATEST" == 1 ]] || exit 1
service="content-foundry-$TARGET"
running="$(docker ps -q --filter "label=com.docker.compose.project=$service")"
[[ "$running" =~ ^[0-9a-f]+$ ]] || { echo "$service 실행 컨테이너가 하나여야 한다" >&2; exit 1; }
image="$(docker inspect -f '{{.Image}}' "$running")"
deployed="$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$image")"
echo "$service 운영 $deployed → 후보 $REVISION"
[[ "$deployed" =~ ^[0-9a-f]{40}$ ]] && git merge-base --is-ancestor "$deployed" "$REVISION" ||
  { echo '운영 이미지 SHA 또는 main 이력 확인 실패' >&2; exit 1; }
if [[ "$deployed" == "$REVISION" ]]; then echo '동일 SHA 생략'; exit 3; fi
# 끝 커밋만 보지 않고 운영 이미지부터 비교한다. 테스트 머지가 뒤에 와도 앞의 미배포 변경이 남는다.
changed() { git -c core.quotePath=false diff --no-renames "$1" "$deployed" "$REVISION" -- "${inputs[@]}" .dockerignore "${@:2}"; }
rc=0
changed --quiet "${tests[@]/#/:(exclude,glob)}" || rc=$?
case "$rc" in
  0)
    files="$(changed --name-only)"
    if [[ -z "$files" ]]; then echo "$TARGET 누적 변경 없음, 생략"; exit 3; fi
    echo "$TARGET 테스트 파일만 변경, 생략"
    echo "$files"
    exit 3 ;;
  1) echo "$TARGET 누적 변경 확인" ;;
  *) echo '누적 변경 조회 실패' >&2; exit 1 ;;
esac
bash scripts/jenkins/latest.sh "$REVISION"

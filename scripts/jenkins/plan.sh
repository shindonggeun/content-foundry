#!/usr/bin/env bash
# 운영 잠금 안에서 호출한다. 0 교체 필요, 3 생략, 그 외 오류.
set -euo pipefail
: "${TARGET:?}" "${REVISION:?}" "${AUTO_DEPLOY:?}" "${CHECK_LATEST:?}"
[[ "$REVISION" =~ ^[0-9a-f]{40}$ ]] || exit 1
case "$TARGET" in
  api) inputs=(backend) ;;
  web) inputs=(frontend contracts/openapi.yaml) ;;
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
rc=0
git diff --quiet "$deployed" "$REVISION" -- "${inputs[@]}" .dockerignore || rc=$?
case "$rc" in
  0) echo "$TARGET 누적 변경 없음, 생략"; exit 3 ;;
  1) echo "$TARGET 누적 변경 확인" ;;
  *) echo '누적 변경 조회 실패' >&2; exit 1 ;;
esac
bash scripts/jenkins/latest.sh "$REVISION"

#!/usr/bin/env bash
# 저장소 루트에서 실행. 실행마다 빈 결과 볼륨을 쓰고 종료 시 삭제한다.
set -euo pipefail
export RENDER_IMAGE=${1:?렌더 이미지 필요}
RENDER_JOB_ID=$(openssl rand -hex 6)
export RENDER_JOB_ID
# 러너의 CPU 수가 Compose 기본값(4개)보다 작아도 실행할 수 있게 한다.
RENDER_CPUSET=$(python3 -c 'import os; print(",".join(map(str, sorted(os.sched_getaffinity(0))[:4])))')
export RENDER_CPUSET
compose() { docker compose --env-file /dev/null -p "render-$RENDER_JOB_ID" -f workers/render/docker-compose-render.yml "$@"; }
trap 'compose down -v' EXIT

# Chromium 자식 프로세스가 생긴 뒤 tini가 그룹에 SIGTERM을 전달하는지 확인한다.
compose up -d
id=$(compose ps -q render)
# Docker가 컨테이너에 속한 행을 거르려면 PID 열이 필요하다.
for _ in {1..120}; do
  children=$(docker top "$id" -eo pid,comm | awk 'tolower($2) ~ /chrome|headless/ {print $1}') || {
    compose logs --tail 40 render
    exit 1
  }
  if [[ -n $children ]]; then break; fi
  sleep 1
done
[[ -n $children ]]
compose stop
# CI 러너와 같은 호스트의 Docker에서 중단 직전 Chromium PID가 남지 않아야 한다.
for pid in $children; do
  [[ ! -e /proc/$pid ]]
done
[[ $(docker inspect -f '{{.State.ExitCode}} {{.State.OOMKilled}}' "$id") == '143 false' ]]
compose down -v

# 기본 명령이 모든 자막 프리셋의 코덱, 길이, 해상도와 캡처를 검증한다.
compose up --exit-code-from render
id=$(compose ps -aq render)
[[ $(docker inspect -f '{{.HostConfig.NetworkMode}} {{.State.ExitCode}}' "$id") == 'none 0' ]]
compose run --rm --no-deps render node -e '
  const fs = require("node:fs");
  const report = JSON.parse(fs.readFileSync("out/render-report.json"));
  if (!(Math.abs(report.durationSeconds - 5) < 0.05)) process.exit(1);
  for (const file of ["korean-caption-spike.mp4", "caption-30.png", "caption-90.png"]) {
    if (!fs.statSync("out/" + file).size) process.exit(1);
  }
'

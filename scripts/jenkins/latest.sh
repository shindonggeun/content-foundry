#!/usr/bin/env bash
# 호출자는 원격 조회 오류(1)와 뒤처진 후보(3)를 구분한다.
set -euo pipefail
[[ "${1:-}" =~ ^[0-9a-f]{40}$ ]] || exit 1
tip="$(git ls-remote --exit-code origin refs/heads/main)" || { echo '원격 main 조회 실패' >&2; exit 1; }
[[ "$tip" =~ ^([0-9a-f]{40})[[:space:]]refs/heads/main$ ]] || exit 1
if [[ "${BASH_REMATCH[1]}" != "$1" ]]; then
  echo "교체 생략: $1 이후 원격 main 변경 ($tip)"
  exit 3
fi

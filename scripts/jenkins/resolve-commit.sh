#!/usr/bin/env bash
set -euo pipefail
git fetch --quiet --no-tags origin refs/heads/main
tip="$(git rev-parse --verify 'FETCH_HEAD^{commit}')"
git merge-base --is-ancestor HEAD "$tip" || { echo '작업 체크아웃이 main 이력에 없다' >&2; exit 1; }
git diff --quiet HEAD "$tip" -- Jenkinsfile-api Jenkinsfile-web Jenkinsfile.deploy-common.groovy scripts/jenkins ||
  { echo '대기 중 배포 규칙 변경. 최신 main 작업에서 다시 확인한다' >&2; exit 1; }
wanted="${WANTED:-}"
if [[ -z "$wanted" ]]; then
  echo "$tip"
  exit 0
fi
[[ "$wanted" =~ ^[0-9a-f]{7,40}$ ]] || { echo 'DEPLOY_COMMIT은 SHA 7~40자리만 허용한다' >&2; exit 1; }
sha="$(git rev-parse --verify "$wanted^{commit}")"
[[ "$sha" == "$wanted"* ]] && git merge-base --is-ancestor "$sha" "$tip" || { echo "$wanted 은 main에 없다" >&2; exit 1; }
git cat-file -e "$sha:Jenkinsfile-api" || { echo 'Jenkins 도입 전 커밋은 배포하지 않는다' >&2; exit 1; }
echo "$sha"

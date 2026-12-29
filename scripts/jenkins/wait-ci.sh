#!/usr/bin/env bash
# 배포할 내용이 main 의 CI 를 통과할 때까지 기다린다.
#   CI_SHA=<커밋> CI_WORKFLOWS="backend-ci web-ci" scripts/jenkins/wait-ci.sh
#
# CI 는 정한 경로가 바뀐 push 에서만 돈다. 그래서 커밋이 같은 실행이 아니라, 그 워크플로가 보는 경로의 내용이 같은 실행을 찾는다.
# 경로는 워크플로 파일의 push.paths 에서 읽는다. 공개 저장소라 토큰 없이 조회한다(1시간 60번까지).
set -euo pipefail
: "${CI_SHA:?}" "${CI_WORKFLOWS:?}"
REPO="${CI_REPO:-shindonggeun/content-foundry}"
INTERVAL="${CI_INTERVAL:-90}"
# 실행이 하나도 없을 때 더 기다릴 횟수. push 직후에는 실행이 아직 만들어지지 않았을 수 있다
MISSING_LIMIT="${CI_MISSING_LIMIT:-5}"

push_paths() {
  git show "$CI_SHA:.github/workflows/$1.yml" | tr -d '\r' | awk '
    /^  push:/ { push = 1; next }
    push && /^  ?[^ ]/ { push = 0 }
    push && /^    paths:/ { paths = 1; next }
    push && /^    [^ ]/ { paths = 0 }
    push && paths && /^      - / { sub(/^      - /, ""); gsub(/\047|"/, ""); print ":(glob)" $0 }'
}

# 0 통과, 1 실패, 2 진행 중, 3 해당하는 실행이 없음
state_of() {
  local runs="$1" sha status conclusion
  while read -r sha status conclusion; do
    git cat-file -e "$sha^{commit}" 2>/dev/null || continue
    git diff --quiet "$sha" "$CI_SHA" -- "${PATHS[@]}" || continue
    [ "$status" = completed ] || return 2
    case "$conclusion" in
      success) echo "통과: $sha"; return 0 ;;
      cancelled|skipped) continue ;;
      *) echo "실패($conclusion): $sha"; return 1 ;;
    esac
  done <<< "$runs"
  return 3
}

for workflow in $CI_WORKFLOWS; do
  mapfile -t PATHS < <(push_paths "$workflow")
  [ "${#PATHS[@]}" -gt 0 ] || { echo "$workflow 의 push.paths 를 읽지 못했다" >&2; exit 1; }
  missing=0
  errors=0
  while :; do
    if json="$(curl -q -sS --fail --connect-timeout 10 --max-time 30 \
        "https://api.github.com/repos/$REPO/actions/workflows/$workflow.yml/runs?branch=main&event=push&per_page=100")"; then
      errors=0
      runs="$(jq -r '.workflow_runs[] | "\(.head_sha) \(.status) \(.conclusion)"' <<< "$json" | tr -d '\r')"
      rc=0
      state_of "$runs" || rc=$?
      case "$rc" in
        0) echo "$workflow 확인"; break ;;
        1) echo "$workflow 가 실패해 배포하지 않는다" >&2; exit 1 ;;
        3) missing=$((missing + 1))
           [ "$missing" -le "$MISSING_LIMIT" ] || { echo "$workflow 에 이 내용을 검사한 실행이 없다" >&2; exit 1; } ;;
      esac
    else
      errors=$((errors + 1))
      [ "$errors" -le 5 ] || { echo "GitHub 에서 CI 결과를 읽지 못했다" >&2; exit 1; }
    fi
    echo "$workflow 를 기다린다"
    sleep "$INTERVAL"
  done
done

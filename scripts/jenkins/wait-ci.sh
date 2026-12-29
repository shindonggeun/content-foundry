#!/usr/bin/env bash
# 배포할 내용이 main 의 CI 를 통과할 때까지 기다린다.
#   CI_SHA=<커밋> CI_WORKFLOWS="backend-ci web-ci" scripts/jenkins/wait-ci.sh
#
# CI 는 정한 경로가 바뀐 push 에서만 돈다. 그래서 커밋이 같은 실행이 아니라, 그 워크플로가 보는 경로의 내용이 같은 실행을 찾는다.
# PR 에서 통과한 실행도 내용이 같으면 인정한다. main 의 실행이 이미 실패했으면 PR 결과와 상관없이 막는다.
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

api() { curl -q -sS --fail --connect-timeout 10 --max-time 30 "https://api.github.com/repos/$REPO/actions/workflows/$1.yml/runs?$2"; }

# 이 저장소의 PR 에서 통과했고 내용이 같은 실행이 있으면 0. 읽지 못하면 main 의 실행을 기다리면 되므로 조용히 1 이다
passed_in_pr() {
  local json sha
  json="$(api "$1" "event=pull_request&status=success&per_page=30")" || return 1
  # 포크의 실행은 보지 않는다
  while read -r sha; do
    [ -n "$sha" ] || continue
    # 머지한 브랜치는 지워지므로 커밋이 없을 수 있다
    git cat-file -e "$sha^{commit}" 2>/dev/null || git fetch -q --no-tags --depth=1 origin "$sha" 2>/dev/null || continue
    if git diff --quiet "$sha" "$CI_SHA" -- "${PATHS[@]}"; then echo "PR 에서 통과: $sha"; return 0; fi
  done < <(jq -r --arg repo "$REPO" '[.workflow_runs[] | select(.head_repository.full_name == $repo) | .head_sha]
    | reduce .[] as $s ([]; if index($s) then . else . + [$s] end) | .[:10][]' <<< "$json" | tr -d '\r')
  return 1
}

for workflow in $CI_WORKFLOWS; do
  mapfile -t PATHS < <(push_paths "$workflow")
  [ "${#PATHS[@]}" -gt 0 ] || { echo "$workflow 의 push.paths 를 읽지 못했다" >&2; exit 1; }
  missing=0
  pr_checked=0
  errors=0
  while :; do
    if json="$(api "$workflow" "branch=main&event=push&per_page=100")"; then
      errors=0
      runs="$(jq -r '.workflow_runs[] | "\(.head_sha) \(.status) \(.conclusion)"' <<< "$json" | tr -d '\r')"
      rc=0
      state_of "$runs" || rc=$?
      # 조회 횟수를 아끼려고 한 번만 본다
      if [ "$rc" -ge 2 ] && [ "$pr_checked" = 0 ]; then
        pr_checked=1
        if passed_in_pr "$workflow"; then rc=0; fi
      fi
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

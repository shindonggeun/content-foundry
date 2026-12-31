#!/usr/bin/env bash
# 후보와 같은 저장소 main push만 인정한다. CI 규칙은 배포할 커밋에서 읽는다.
set -euo pipefail
: "${CI_SHA:?}" "${CI_WORKFLOWS:?}"
[[ "$CI_SHA" =~ ^[0-9a-f]{40}$ ]] || exit 1
repo=shindonggeun/content-foundry
interval="${CI_INTERVAL:-90}"
limit="${CI_MAX_POLLS:-30}"
missing_limit="${CI_MISSING_LIMIT:-5}"

latest() {
  if [[ "${CHECK_LATEST:-1}" == 1 ]]; then bash scripts/jenkins/latest.sh "$CI_SHA"; fi
}

# 저장소에서 쓰는 단순한 push.paths 목록만 허용한다. 일부만 읽어 통과시키지 않는다.
push_paths() {
  git show "$CI_SHA:.github/workflows/$1.yml" | tr -d '\r' | awk '
    /^  push:$/ { push = 1; next }
    /^  [^ ]|^[^ #]/ { push = paths = 0 }
    push && /^    paths:$/ { paths = 1; next }
    paths && /^    [^ ]/ { paths = 0 }
    paths && NF && !/^ *#/ {
      if (!sub(/^      - /, "")) exit 1
      gsub(/^\047|\047$|^"|"$/, "")
      if ($0 !~ /^[a-zA-Z0-9_.*\/-]+$/) exit 1
      print ":(glob)" $0
      count++
    }
    END { if (!count) exit 1 }'
}

# GitHub의 조회 조건 외에도 반환된 실행의 출처와 상태를 검사한다.
state() {
  local sha="$1" json
  json="$(curl -q -sS --fail --connect-timeout 10 --max-time 30 \
    "https://api.github.com/repos/$repo/actions/workflows/$workflow.yml/runs?branch=main&event=push&per_page=100&head_sha=$sha")" || return 1
  jq -er --arg repo "$repo" --arg sha "$sha" '
    if (.workflow_runs | type) != "array" then error("실행 목록 오류") else
      .workflow_runs |
      if length == 0 then "missing"
      elif length != 1 then "ambiguous"
      else .[0] |
        if .head_sha != $sha or .head_repository.full_name != $repo or .head_branch != "main" or .event != "push" then "untrusted"
        elif .status == "completed" then
          if .conclusion == "success" then "success" else "blocked(\(.conclusion))" end
        elif (.status == "queued" or .status == "in_progress" or .status == "waiting" or .status == "pending")
          and .conclusion == null then "pending"
        else "unknown" end
      end
    end' <<< "$json"
}

case "$CI_WORKFLOWS" in
  'web-ci'|'backend-ci'|'backend-ci web-ci') ;;
  *) echo '알 수 없는 CI 목록' >&2; exit 1 ;;
esac
for workflow in $CI_WORKFLOWS; do
  [[ "$workflow" == backend-ci || "$workflow" == web-ci ]] || exit 1
  paths="$(push_paths "$workflow")" || { echo "$workflow push.paths 확인 실패" >&2; exit 1; }
  mapfile -t inputs <<< "$paths"
  inputs+=(".github/workflows/$workflow.yml")
  source_sha="$(git log -1 --first-parent --format=%H "$CI_SHA" -- "${inputs[@]}")"
  [[ -n "$source_sha" ]] || exit 1
  git diff --quiet "$source_sha" "$CI_SHA" -- "${inputs[@]}"
  missing=0
  for ((poll=1; ; poll++)); do
    latest
    checked="$CI_SHA"
    result="$(state "$checked")" || { echo "$workflow CI 조회 오류" >&2; exit 1; }
    if [[ "$result" == missing && "$CI_SHA" != "$source_sha" ]]; then
      checked="$source_sha"
      echo "$workflow 경로 필터: $checked → $CI_SHA 입력 동일 ${inputs[*]}"
      result="$(state "$checked")" || { echo "$workflow 선행 CI 조회 오류" >&2; exit 1; }
    fi
    echo "$workflow $checked $result"
    case "$result" in
      success) break ;;
      pending) ;;
      missing) (( ++missing <= missing_limit )) || { echo "$workflow 근거 없음" >&2; exit 1; } ;;
      *) exit 1 ;;
    esac
    (( poll < limit )) || { echo "$workflow 시간 초과" >&2; exit 1; }
    sleep "$interval"
  done
done
latest

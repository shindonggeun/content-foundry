#!/usr/bin/env bash
# 실행: bash scripts/jenkins/test-ci.sh
# 원격 브랜치도 임시 저장소에 둔다. curl과 대기 시간은 아래 모형이 맡는다.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export FIXTURES="$tmp" PATH="$tmp/bin:$PATH"
export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ALLOW_PROTOCOL=file
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR
mkdir -p "$tmp/bin" "$tmp/repo/.github/workflows"
cd "$tmp/repo"
git init -q -b main
git config user.name fixture
git config user.email fixture@example.invalid
git remote add origin "$PWD"
cp "$root"/.github/workflows/{backend-ci,web-ci}.yml .github/workflows/
mkdir -p backend frontend scripts/jenkins
cp "$root"/scripts/jenkins/{wait-ci,latest}.sh scripts/jenkins/
echo initial > backend/example
echo initial > frontend/example

commit() {
  git add .
  git commit -qm "$1"
  git rev-parse HEAD
}

base=$(commit initial)
echo changed > backend/example
commit intermediate >/dev/null
# 더 오래된 base도 같은 내용이다. 같은 트리의 성공으로 최근 실패나 누락을 덮지 못해야 한다.
echo initial > backend/example
backend=$(commit backend)
echo changed > frontend/example
web=$(commit frontend)
echo docs > README.md
docs=$(commit docs)
echo more >> README.md
latest=$(commit latest)
git checkout -q --detach "$latest"

cat > "$tmp/bin/curl" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
url=${!#}
prefix=https://api.github.com/repos/shindonggeun/content-foundry/actions/workflows/
workflow=${url#"$prefix"}
workflow=${workflow%%.yml*}
query="&${url#*\?}&"
if [[ "$url" != "$prefix$workflow.yml/runs?"* ||
      ! "$workflow" =~ ^(backend-ci|web-ci)$ ||
      "$query" != *'&branch=main&'* || "$query" != *'&event=push&'* ||
      "$query" != *'&per_page=100&'* ]]; then
  echo "$url" >> "$FIXTURES/unexpected"
  exit 22
fi
echo "$workflow" >> "$FIXTURES/queries"
fixture="$FIXTURES/$workflow"
case "$(cat "$fixture")" in
  error) exit 22 ;;
  invalid) echo '{'; exit ;;
esac
if [[ "$query" =~ \&head_sha=([a-f0-9]{40})\& ]]; then
  jq --arg sha "${BASH_REMATCH[1]}" '.workflow_runs |= map(select(.head_sha == $sha))' "$fixture"
else
  cat "$fixture"
fi
MOCK
cat > "$tmp/bin/sleep" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == 0 ]] || exit 91
echo wait >> "$FIXTURES/waits"
# 대상 스크립트에서 횟수 제한이 사라져도 테스트가 끝나야 한다.
[[ $(wc -l < "$FIXTURES/waits") -le 12 ]] || exit 92
if [[ -f "$FIXTURES/advance" ]]; then
  git update-ref refs/heads/main "$(cat "$FIXTURES/advance")"
  mv "$FIXTURES/after" "$FIXTURES/backend-ci"
fi
MOCK
chmod +x "$tmp/bin/"{curl,sleep}

export CI_SHA="$latest" CI_WORKFLOWS='backend-ci web-ci' CI_INTERVAL=0
export CI_MISSING_LIMIT=1 CI_MAX_POLLS=2 CHECK_LATEST=1 CI_REPO=shindonggeun/content-foundry

# 인자 순서는 SHA, 결론, 상태, 사건, 브랜치, 저장소다.
run() {
  jq -cn --arg sha "$1" --arg result "${2:-success}" --arg status "${3:-completed}" \
    --arg event "${4:-push}" --arg branch "${5:-main}" --arg repo "${6:-$CI_REPO}" \
    '{head_sha:$sha, head_branch:$branch, event:$event, head_repository:{full_name:$repo},
      status:$status, conclusion:(if $status == "completed" then $result else null end)}'
}

runs() {
  local name=$1
  shift
  jq -n --args '$ARGS.positional | map(fromjson) | {workflow_runs:.}' "$@" > "$tmp/$name"
}

expect() {
  local expected=$1 label=$2 rc=0
  git update-ref refs/heads/main "$CI_SHA"
  : > "$tmp/queries"
  : > "$tmp/waits"
  bash scripts/jenkins/wait-ci.sh > "$tmp/log" 2>&1 || rc=$?
  if [[ "$rc" != "$expected" || -s "$tmp/unexpected" ]] ||
     { [[ "$expected" == 0 ]] && ! grep -qx web-ci "$tmp/queries"; } ||
     ! grep -qx backend-ci "$tmp/queries"; then
    echo "실패: $label (기대 $expected, 실제 $rc)" >&2
    cat "$tmp/log" "$tmp/queries" >&2
    if [[ -s "$tmp/unexpected" ]]; then cat "$tmp/unexpected" >&2; fi
    exit 1
  fi
  echo "통과: $label"
}

runs web-ci "$(run "$CI_SHA")"
runs backend-ci "$(run "$CI_SHA")"
expect 0 '두 워크플로의 대상 SHA 성공'
runs web-ci "$(run "$CI_SHA" failure)"
expect 1 '두 번째 워크플로 실패'
runs web-ci "$(run "$CI_SHA")"
for result in failure cancelled skipped timed_out unknown; do
  runs backend-ci "$(run "$CI_SHA" "$result")" "$(run "$backend")"
  expect 1 "대상 SHA의 $result 결과가 과거 성공보다 우선"
done
runs backend-ci "$(run "$CI_SHA" success unexpected)" "$(run "$backend")"
expect 1 '알 수 없는 상태'
runs backend-ci "$(run "$CI_SHA")" "$(run "$CI_SHA" failure)"
expect 1 '같은 SHA 결과가 엇갈림'
runs backend-ci "$(run "$CI_SHA" success in_progress)" "$(run "$backend")"
expect 1 '진행 중인 대상 SHA가 제한 안에 끝나지 않음'
[[ $(wc -l < "$tmp/waits") == 1 ]]
for bad in error invalid; do
  echo "$bad" > "$tmp/backend-ci"
  expect 1 "조회 실패 또는 깨진 응답 $bad"
done
runs backend-ci
expect 1 '실행 없음'
runs backend-ci "$(run "$CI_SHA" success completed pull_request)"
expect 1 'PR 성공 제외'
runs backend-ci "$(run "$CI_SHA" success completed push main fork/content-foundry)"
expect 1 '포크 성공 제외'
runs backend-ci "$(run "$CI_SHA" success completed push topic)"
expect 1 '다른 브랜치 성공 제외'

runs backend-ci "$(run "$backend")"
runs web-ci "$(run "$web")"
CI_SHA="$docs" expect 0 '바로 앞 부모의 웹 성공과 이전 백엔드 성공'
expect 0 '문서만 연속 변경한 경우 워크플로별 마지막 입력 변경 성공'
runs backend-ci "$(run "$backend" success completed pull_request)"
expect 1 '이전 입력의 PR 성공도 제외'
runs backend-ci "$(run "$base")"
expect 1 '같은 내용의 더 오래된 성공만 있음'
runs backend-ci "$(run "$backend" failure)" "$(run "$base")"
expect 1 '최근 입력 변경 실패를 같은 내용의 과거 성공으로 대체할 수 없음'

runs backend-ci "$(run "$docs" success in_progress)"
runs after "$(run "$docs")"
echo "$latest" > "$tmp/advance"
CI_SHA="$docs" expect 3 '대기 중 main이 이동하면 뒤늦은 성공도 배포하지 않음'
[[ -s "$tmp/waits" ]]

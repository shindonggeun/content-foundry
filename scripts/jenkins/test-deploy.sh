#!/usr/bin/env bash
# 실제 네트워크와 Docker 없이 로컬 main, 대기열의 오래된 체크아웃, 서비스별 이미지 ID를 따로 둔다.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
export FIX="$tmp" PATH="$tmp/bin:$PATH" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_ALLOW_PROTOCOL=file
export GIT_AUTHOR_DATE=2026-12-30T00:00:00Z GIT_COMMITTER_DATE=2026-12-30T00:00:00Z
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR
mkdir -p "$tmp/bin" "$tmp/main"
cd "$tmp/main"
git init -q -b main
git config user.name fixture
git config user.email fixture@example.invalid
mkdir -p scripts/jenkins .github/workflows backend/apps/api/src/main frontend
cp "$root"/scripts/jenkins/{resolve-commit,latest,plan,deploy,wait-ci}.sh scripts/jenkins/
cp "$root"/.github/workflows/{backend-ci,web-ci}.yml .github/workflows/
touch Jenkinsfile-api
commit() { git add . && git commit -qm "$1" && git rev-parse HEAD; }
base=$(commit start)
git clone -q . "$tmp/job"
for change in A B C D; do
  git switch -qc "$change"
  echo "$change" > "backend/apps/api/src/main/$change"
  commit "$change" >/dev/null
  git switch -q main
  git merge -q --ff-only "$change"
done
echo web > frontend/view
web=$(commit web)
echo docs > README.md
docs=$(commit docs)
echo more >> README.md
more=$(commit more)
cd "$tmp/job"
git fetch -q origin
tip() { git -C "$FIX/main" update-ref refs/heads/main "$1"; }
resolve() { WANTED="${1:-}" bash scripts/jenkins/resolve-commit.sh; }
label() { cat "$FIX/$(cat "$FIX/$1")"; }
for target in api web; do
  id="sha256:$(printf '%s' "$target" | sha256sum | cut -d' ' -f1)"
  echo "$id" > "$FIX/$target"
  echo "$base" > "$FIX/$id"
done

cat > "$tmp/bin/curl" <<'MOCK'
#!/usr/bin/env bash
set -eu
sha="${!#}"
jq -nc --arg sha "${sha##*head_sha=}" --arg result "${RESULT:-success}" \
  '{workflow_runs:[{head_sha:$sha,event:"push",head_repository:{full_name:"shindonggeun/content-foundry"},
    head_branch:"main",status:"completed",conclusion:$result}]}'
MOCK
cat > "$tmp/bin/docker" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
case "$1" in
  ps)
    case "$4" in
      *-worker|*-orchestrator) if [[ -n "${ROLE:-}" && "$4" == *-"$ROLE" ]]; then echo abcd; fi ;;
      *-"$TARGET") echo aabb ;;
      *) exit 99 ;;
    esac ;;
  inspect) [[ "$3" == '{{.Image}}' ]]; cat "$FIX/$TARGET" ;;
  image)
    [[ "$2" == inspect && "$4" == *org.opencontainers.image.revision* ]]
    cat "$FIX/$5" ;;
  tag) echo "$2" > "$FIX/$3" ;;
  build)
    [[ "$4" == "org.opencontainers.image.revision=$REVISION" ]]
    id="sha256:$(printf '%s' "$8-$RANDOM" | sha256sum | cut -d' ' -f1)"
    echo "$id" > "$FIX/$8"
    echo "$REVISION" > "$FIX/$id"
    if [[ "$TARGET" == api && "$REVISION" == "$FINAL" ]]; then
      for change in A B C D; do grep -qx "$change" "$9/backend/apps/api/src/main/$change"; done
    fi
    if [[ -n "${ADVANCE:-}" ]]; then git -C "$FIX/main" update-ref refs/heads/main "$ADVANCE"; fi ;;
  compose)
    if [[ "$6" == up ]]; then
      tag="${API_IMAGE:-${WEB_IMAGE:?}}"
      cat "$FIX/$tag" > "$FIX/$TARGET"
      echo "$tag" >> "$FIX/starts"
      if [[ -n "${DURING:-}" ]]; then git -C "$FIX/main" update-ref refs/heads/main "$DURING"; fi
      if [[ "${FAIL_START:-}" == yes && "$tag" != *:rollback-* ]]; then exit 1; fi
    fi ;;
  exec)
    if [[ -f "$FIX/deny-once" ]]; then mv "$FIX/deny-once" "$FIX/denied"; exit 1; fi
    if [[ "$TARGET" == api ]]; then echo 401; fi ;;
  images) ;;
  *) exit 99 ;;
esac
MOCK
chmod +x "$tmp/bin/"{curl,docker}
unset API_IMAGE WEB_IMAGE
export AUTO_DEPLOY=1 CHECK_LATEST=1 ENV_FILE="$tmp/empty" TARGET=api CI_WORKFLOWS='backend-ci web-ci'
export FINAL="$(git rev-parse origin/D)"
touch "$ENV_FILE" "$tmp/starts"

expect() {
  local expected=$1 rc=0
  shift
  "$@" > "$tmp/log" 2>&1 || rc=$?
  if [[ "$rc" != "$expected" ]]; then cat "$tmp/log"; echo "기대 $expected, 실제 $rc"; exit 1; fi
}
plan() { bash scripts/jenkins/plan.sh; }
deploy() {
  SOURCE=$(mktemp -d "$tmp/source.XXXXXX")
  export SOURCE
  git archive "$REVISION" | tar -x -C "$SOURCE" || return 1
  bash scripts/jenkins/deploy.sh
}
export REVISION
# A에서 시작한 작업이 잠금을 기다리는 동안 B~D가 도착한다.
tip "$(git rev-parse origin/A)"
REVISION=$(resolve)
tip "$FINAL"
expect 3 plan
REVISION=$(resolve)
[[ "$REVISION" == "$FINAL" ]]
for role in worker orchestrator; do ROLE="$role" expect 1 deploy; done
RESULT=cancelled expect 1 deploy
[[ ! -s "$tmp/starts" ]]
expect 0 plan
expect 0 deploy
[[ "$(label api)" == "$FINAL" ]]
echo "A~D 누적 API 이미지 revision=$(label api)"
for old in A B C D; do
  REVISION=$(git rev-parse "origin/$old")
  expect 3 plan
done
[[ $(wc -l < "$tmp/starts") == 1 ]]
# 문서가 마지막이어도 미배포 웹만 교체한다.
tip "$docs"
REVISION=$(resolve)
expect 3 plan
export TARGET=web CI_WORKFLOWS=web-ci
expect 0 plan
ADVANCE="$more" expect 3 deploy
[[ "$(label web)" == "$base" ]]
REVISION=$(resolve)
FAIL_START=yes expect 2 deploy
[[ "$(label web)" == "$base" ]]
touch "$FIX/deny-once"
expect 2 deploy
[[ "$(label web)" == "$base" && -f "$FIX/denied" ]]
expect 0 deploy
[[ "$(label web)" == "$more" ]]
echo "문서 뒤 누적 웹 이미지 revision=$(label web)"
expect 3 plan

# 수동 SHA 복귀, 같은 SHA 재빌드 실패 후에도 원래 이미지 ID를 보존한다.
export AUTO_DEPLOY=0 CHECK_LATEST=0
REVISION=$(resolve "${web:0:12}")
expect 0 deploy
[[ "$(label web)" == "$web" ]]
before=$(cat "$tmp/web")
ROLLBACK_DRILL=1 expect 2 deploy
[[ "$(cat "$tmp/web")" == "$before" ]]
echo "수동 복귀 및 동일 SHA 복귀 훈련 revision=$(label web)"
expect 1 resolve invalid
export AUTO_DEPLOY=1 CHECK_LATEST=1
REVISION=$(resolve)
expect 3 plan
echo invalid > "$tmp/$before"
expect 1 plan
echo "$web" > "$tmp/$before"
# 교체 도중 새 push가 도착해도 기동을 끝내고, 뒤따른 문서 변경은 생략한다.
echo update >> "$tmp/main/frontend/view"
next=$(cd "$tmp/main" && commit update)
echo final >> "$tmp/main/README.md"
last=$(cd "$tmp/main" && commit final)
tip "$next"
REVISION=$(resolve)
DURING="$last" expect 0 deploy
[[ "$(label web)" == "$next" ]]
REVISION=$(resolve)
expect 3 plan
# 실패한 최신 API 커밋은 차단하고, 후속 수정 뒤 문서만 병합되어도 누적 변경을 반영한다.
export TARGET=api CI_WORKFLOWS='backend-ci web-ci'
echo broken > "$tmp/main/backend/change"
(cd "$tmp/main" && commit broken >/dev/null)
REVISION=$(resolve)
RESULT=failure expect 1 deploy
[[ "$(label api)" == "$FINAL" ]]
echo fixed > "$tmp/main/backend/change"
(cd "$tmp/main" && commit fixed >/dev/null)
echo docs >> "$tmp/main/README.md"
(cd "$tmp/main" && commit docs-after-fix >/dev/null)
REVISION=$(resolve)
expect 0 plan
expect 0 deploy
[[ "$(label api)" == "$REVISION" ]]
expect 3 plan
TARGET=web expect 3 plan
echo "최종 라벨 api=$(label api) web=$(label web)"
echo guard >> "$tmp/main/Jenkinsfile-api"
(cd "$tmp/main" && commit guard >/dev/null)
expect 1 resolve
git remote set-url origin "$tmp/missing"
expect 1 plan
echo '통과: 제어 파일 변경 및 원격 main 조회 오류 차단'

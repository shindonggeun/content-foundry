#!/usr/bin/env bash
# 실제 Jenkins에서 API·웹 파이프라인을 돌리는 격리 리허설.
#   bash scripts/jenkins/rehearsal/rehearse.sh <내려받은 파일을 둘 폴더>
# 처음에는 Jenkins와 플러그인을 받는다(약 100MB). Linux(GNU 도구), Java 21, Git, jq, curl, openssl이 필요하다.
# 커밋한 파일만 시험한다. GitHub, CI, Vault, S3, Docker는 가짜다. Jenkins는 루프백에만 열고 끝나면 지운다.
# 연속 머지(merge)와 실패·복귀(failure)를 Jenkins 두 개로 동시에 돌린다. 하나만 보려면 둘째 인자로 고른다.
# KEEP=1이면 실패했을 때 임시 폴더를 남긴다.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(git -C "$here" rev-parse --show-toplevel)
version=2.580.3
mkdir -p "${1:?내려받은 파일을 둘 폴더}/$version"
kit=$(cd "$1/$version" && pwd)
if [[ ! -f "$kit/ready" ]]; then
  echo "Jenkins $version 내려받기"
  mkdir -p "$kit/plugins"
  curl -q -sSL --fail -o "$kit/jenkins.war" "https://get.jenkins.io/war-stable/$version/jenkins.war"
  curl -q -sSL --fail "https://get.jenkins.io/war-stable/$version/jenkins.war.sha256" | cut -d' ' -f1 |
    sed "s#\$#  $kit/jenkins.war#" | sha256sum -c --quiet
  curl -q -sSL --fail "https://updates.jenkins.io/update-center.actual.json?version=$version" | jq -r '
    .plugins as $all | def need: ., ($all[.].dependencies[] | select(.optional | not) | .name | need);
    [("workflow-aggregator", "git", "lockable-resources", "credentials-binding", "plain-credentials") | need] | unique[] |
    "\(.) \($all[.].url) \($all[.].sha256)"' > "$kit/plugins.txt"
  while read -r name link sum; do
    curl -q -sSL --fail -o "$kit/plugins/$name.jpi" "$link"
    echo "$(base64 -d <<< "$sum" | od -An -v -tx1 | tr -d ' \n')  $kit/plugins/$name.jpi" | sha256sum -c --quiet
  done < "$kit/plugins.txt"
  touch "$kit/ready"
fi
if [[ -z "${2:-}" ]]; then
  bash "$0" "$1" merge & first=$!
  bash "$0" "$1" failure & second=$!
  # 뒤에서 도는 묶음은 Ctrl-C를 받지 않으므로 여기서 멈춘다.
  trap 'kill "$first" "$second" 2>/dev/null; wait; exit 143' INT TERM
  rc=0
  wait "$first" || rc=1
  wait "$second" || rc=1
  [[ "$rc" == 0 ]] && echo '통과: 격리 Jenkins 리허설 전체'
  exit "$rc"
fi
part=$2
[[ "$part" == merge || "$part" == failure ]] || { echo '둘째 인자는 merge나 failure다' >&2; exit 1; }
exec > >(sed -u "s/^/[$part] /") 2>&1
tmp=$(mktemp -d)
http() { command -p curl -q -sS --fail --noproxy '*' --max-time 20 "$@"; }
pid=
finish() {
  local rc=$?
  if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
  if [[ "$rc" != 0 && -n "${KEEP:-}" ]]; then echo "남긴 폴더: $tmp" >&2; else rm -rf -- "$tmp"; fi
  exit "$rc"
}
trap finish EXIT
trap 'exit 143' INT TERM

export FIX="$tmp/fix" HOME="$tmp/home" JENKINS_HOME="$tmp/jenkins" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL="$tmp/gitconfig"
unset BASH_ENV ENV GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR API_IMAGE WEB_IMAGE
mkdir -p "$FIX"/{ci,images,running} "$HOME" "$JENKINS_HOME"/{plugins,init.groovy.d} "$tmp"/{bin,main}
url=https://github.com/shindonggeun/content-foundry.git
git config --global user.name fixture
git config --global user.email fixture@example.invalid
git config --global init.defaultBranch main
git config --global "url.file://$tmp/origin.git.insteadOf" "$url"

# 지금 커밋의 파일 전체로 원본을 만든다. 진입점, 공통부와 스크립트는 고치지 않는다.
git -C "$root" archive HEAD | tar -x -C "$tmp/main"
git init -q --bare "$tmp/origin.git"
cd "$tmp/main"
git init -q && git add -A && git commit -qm start
git remote add origin "$url"
git push -q origin main
start=$(git rev-parse HEAD)
for target in api web; do
  id="sha256:$(printf '%s' "$target" | sha256sum | cut -d' ' -f1)"
  echo "$id" > "$FIX/running/content-foundry-$target"
  echo "$start" > "$FIX/images/$id.revision"
done
openssl req -x509 -newkey rsa:2048 -nodes -keyout /dev/null -out "$tmp/cert.pem" -subj /CN=rehearsal -days 1 2>/dev/null
grep -hoE '\$\{[A-Z][A-Z0-9_]*' backend/apps/api/docker-compose-api.yml frontend/docker-compose-web.yml scripts/jenkins/backup.keys |
  tr -d '${' | sort -u | jq -R . | jq -s --arg cert "$(base64 -w0 "$tmp/cert.pem")" '{data:{data:(map({(.):"rehearsal"}) | add + {
    DB_URL:"jdbc:postgresql://db.invalid:5432/rehearsal", BACKUP_ENDPOINT:"https://s3.invalid", BACKUP_CERT_BASE64:$cert})}}' > "$FIX/secret.json"
: > "$FIX/events"

cp "$here"/{curl,docker} "$tmp/bin/" && chmod +x "$tmp/bin/"*
cp "$kit"/plugins/*.jpi "$JENKINS_HOME/plugins/"
cp "$here/setup.groovy" "$JENKINS_HOME/init.groovy.d/"
port=$(( 20000 + RANDOM % 20000 ))
base="http://127.0.0.1:$port"
CF_AUTO_DEPLOY=true VAULT_ADDR=https://vault.invalid CI_INTERVAL=1 CI_MAX_POLLS=120 \
  DOCKER_HOST=tcp://127.0.0.1:1 PATH="$tmp/bin:$PATH" \
  java -Djava.awt.headless=true -Djenkins.model.Jenkins.slaveAgentPort=-1 -Djenkins.install.runSetupWizard=false \
  -Dhudson.plugins.git.GitStatus.NOTIFY_COMMIT_ACCESS_CONTROL=disabled -Dhudson.model.UpdateCenter.never=true \
  -jar "$kit/jenkins.war" --httpListenAddress=127.0.0.1 --httpPort="$port" > "$tmp/jenkins.log" 2>&1 &
pid=$!

fail() { echo "실패: $*" >&2; tail -n 30 "$tmp/jenkins.log" >&2; exit 1; }
until_ok() { # 초, 설명, 명령
  local limit=$(( SECONDS + $1 )) what=$2
  shift 2
  until "$@"; do
    kill -0 "$pid" 2>/dev/null || fail 'Jenkins가 멈췄다'
    (( SECONDS < limit )) || fail "$what 시간 초과"
    sleep 0.3
  done
}
job() { echo "$base/job/content-foundry-$1/job/main"; }
api() { http -g "$1/api/json${2:+?tree=$2}" 2>/dev/null; }
up() { [[ "$(api "$base" mode | jq -r .mode 2>/dev/null)" == NORMAL ]]; }
last() { api "$(job "$1")" 'lastBuild[number]' | jq -r '.lastBuild.number // 0' || echo 0; }
idle() {
  [[ "$(api "$base/queue" 'items[id]' | jq '.items | length')" == 0 ]] || return 1
  local target
  for target in api web; do
    [[ "$(api "$(job "$target")" 'builds[building]' | jq '[.builds[] | select(.building)] | length')" == 0 ]] || return 1
  done
}
settled() { idle && sleep 1 && idle; }
result() { api "$(job "$1")/$2" result | jq -r .result; }
log() { http "$(job "$1")/$2/consoleText"; }
label() { cat "$FIX/images/$(cat "$FIX/running/content-foundry-$1").revision"; }
files() { tr '\n' ' ' < "$FIX/images/$(cat "$FIX/running/content-foundry-$1").files"; }

# 변경 하나를 브랜치에서 만들어 main에 fast-forward로 올린다(rebase merge와 같은 이력).
change() { # 이름, 파일들
  local name=$1 file
  shift
  git switch -qc "pr-$name"
  for file in "$@"; do mkdir -p "$(dirname "$file")"; echo "$name" >> "$file"; done
  git add -A && git commit -qm "$name"
  git switch -q main && git merge -q --ff-only "pr-$name"
  sha=$(git rev-parse HEAD)
}
push() { git push -q origin main; http "$base/git/notifyCommit?url=$url&branches=main" >/dev/null; }
ci() { echo "$2" > "$FIX/ci/$1-$sha"; }
app() { echo "backend/apps/api/src/main/resources/Rehearsal$1"; }
page() { echo "frontend/src/Rehearsal$1"; }
ups() { grep -c "^up $1 " "$FIX/events" || true; }
expect() { # 설명, 실제, 기대
  [[ "$2" == "$3" ]] || fail "$1: 기대 $3, 실제 $2"
}
logged() { # 대상, 번호, 문구
  log "$1" "$2" > "$tmp/build.log"
  grep -qF -- "$3" "$tmp/build.log" || { tail -n 40 "$tmp/build.log" >&2; fail "$1 #$2 로그에 없음: $3"; }
}
# 기다리는 동안 새 빌드가 시작되므로 부를 때마다 마지막 빌드를 다시 찾는다.
seen() { log "$1" "$(last "$1")" 2>/dev/null > "$tmp/seen.log" && grep -qF -- "$2" "$tmp/seen.log"; }
pushes='[.actions[].causes[]? | select(._class == "jenkins.branch.BranchEventCause")] | length'
queued() { # 대기 중인 API 빌드 하나에 합쳐진 push 수
  [[ "$(api "$base/queue" 'items[task[url],actions[causes[*]]]' |
    jq "[.items[] | select(.task.url | contains(\"content-foundry-api\")) | $pushes] == [$1]")" == true ]]
}
merged() { api "$(job api)/$(last api)" 'actions[causes[*]]' | jq "$pushes"; }
# API의 마지막 빌드가 배포 잠금을 기다린다.
waiting() { seen api 'Trying to acquire lock' && ! grep -q 'Lock acquired' "$tmp/seen.log"; }
state() { echo "  api=$(label api) web=$(label web) 교체 api=$(ups api) web=$(ups web)"; }

until_ok 120 'Jenkins 기동' up
echo "Jenkins $(http -I "$base/api/json" | tr -d '\r' | awk 'tolower($1) == "x-jenkins:" { print $2 }') 준비"
for target in api web; do http -X POST "$base/job/content-foundry-$target/build?delay=0" >/dev/null; done
until_ok 60 '브랜치 발견' eval '[[ "$(last api)" == 1 && "$(last web)" == 1 ]]'
until_ok 60 '첫 빌드' settled
expect '브랜치 인덱싱은 배포하지 않음' "$(result api 1) $(result web 1)" 'NOT_BUILT NOT_BUILT'

if [[ "$part" == merge ]]; then
echo '1. 백엔드 PR 4개 연속 머지, 첫 빌드의 CI 지연'
change A "$(app A)"; ci backend-ci pending; first=$sha; push
until_ok 60 'A의 CI 대기' seen api "backend-ci $first pending"
# 운영은 90초마다 다시 보므로 그동안 여러 push가 쌓인다. 여기서는 CI 조회를 붙잡아 같은 상황을 만든다.
touch "$FIX/hold-ci"
until_ok 30 'A의 CI 조회를 붙잡음' test -f "$FIX/held-ci"
count=0
for name in B C D; do
  change "$name" "$(app "$name")"; push
  count=$((count + 1))
  until_ok 30 "$name push가 대기 빌드에 합쳐짐" queued "$count"
done
echo success > "$FIX/ci/backend-ci-$first"
rm "$FIX/hold-ci"
until_ok 120 'A~D 처리' settled
state
expect '마지막 빌드에 합쳐진 push' "$(merged)" 3
expect '뒤처진 A 빌드' "$(result api 2)" NOT_BUILT
logged api 2 "교체 생략: $first 이후 원격 main 변경"
expect 'API 이미지' "$(label api)" "$sha"
expect '누적 변경' "$(files api)" 'RehearsalA RehearsalB RehearsalC RehearsalD '
expect '교체 횟수' "$(ups api) $(ups web)" '1 0'
logged api "$(last api)" "실행 이미지 revision=$sha"

echo '2. 같은 이벤트 반복과 앞선 빌드의 잠금 대기'
number=$(last api); push
sleep 3
until_ok 60 '반복 이벤트' settled
expect '반복 이벤트는 새 빌드를 만들지 않음' "$(last api) $(label api) $(ups api)" "$number $sha 1"
touch "$FIX/hold-web"
change E "$(page E)"; push
until_ok 60 '웹 빌드의 잠금 획득' grep -q "^build web $sha" "$FIX/events"
change F "$(app F)"; push
# E의 API 빌드가 먼저 기다리면 F는 대기열에 남고, 이미 끝났으면 F가 기다린다. 어느 쪽이든 G만 배포돼야 한다.
until_ok 60 'API의 잠금 대기' waiting
change G "$(app G)"; push
rm "$FIX/hold-web"
until_ok 180 'E~G 처리' settled
state
expect 'API와 웹 이미지' "$(label api) $(label web)" "$sha $sha"
expect '웹 누적 변경' "$(files web | grep -c RehearsalE)" 1
expect '교체 횟수' "$(ups api) $(ups web)" '2 1'

echo '3. 문서와 테스트 머지'
change docs README.md; ci backend-ci missing; ci web-ci missing; push
until_ok 120 '문서 머지' settled
for target in api web; do logged "$target" "$(last "$target")" "후보 $sha"; done
expect '문서만 바뀐 머지' "$(ups api) $(ups web)" '2 1'
if grep -q '테스트 파일만 변경' "$tmp/main/scripts/jenkins/plan.sh"; then
  change unit backend/apps/api/src/test/kotlin/RehearsalTest.kt frontend/tests/rehearsal.test.ts; push
  until_ok 120 '테스트 머지' settled
  for target in api web; do
    expect "$target 테스트만 바뀐 머지" "$(result "$target" "$(last "$target")")" NOT_BUILT
    logged "$target" "$(last "$target")" "$target 테스트 파일만 변경, 생략"
  done
  expect '교체 횟수' "$(ups api) $(ups web)" '2 1'
else
  echo '  미실행: plan.sh에 테스트 파일 제외 규칙이 없다'
fi
change H "$(app H)"; ci backend-ci pending; first=$sha; push
until_ok 60 'H의 CI 대기' seen api "backend-ci $first pending"
change unit-after backend/apps/api/src/test/kotlin/RehearsalTest.kt; push
echo success > "$FIX/ci/backend-ci-$first"
until_ok 120 '기능 뒤 테스트 머지' settled
state
expect '기능 뒤 테스트 머지' "$(label api) $(ups api)" "$sha 3"
expect '미배포 기능 포함' "$(files api | grep -c RehearsalH)" 1

echo "최종 라벨 api=$(label api) web=$(label web)"
echo '통과: 연속 머지'
exit 0
fi

echo '4. 실패하면 교체하지 않고, 고친 커밋은 자동으로 진행'
good=$start
blocked() { # 이름, 사유
  push
  until_ok 120 "$1" settled
  expect "$1 결과" "$(result api "$(last api)")" FAILURE
  logged api "$(last api)" "$2"
  expect "$1 뒤 이미지" "$(label api) $(ups api)" "$good 0"
  echo "  $1: 교체 없음, $2"
}
for bad in failure cancelled error; do
  change "ci-$bad" "$(app Ci)"; ci backend-ci "$bad"
  if [[ "$bad" == error ]]; then blocked "CI $bad" 'backend-ci CI 조회 오류'; else blocked "CI $bad" "blocked($bad)"; fi
done
touch "$FIX/backup-down"
change backup "$(app Backup)"; blocked '백업 실패' '가짜 저장소 장애'
rm "$FIX/backup-down"
for role in orchestrator worker; do
  echo on > "$FIX/running/content-foundry-$role"
  change "$role" "$(app Role)"; blocked "$role 가동" "$role 가 떠 있다"
  rm "$FIX/running/content-foundry-$role"
done
change fixed "$(app Fixed)"; push
until_ok 120 '고친 커밋' settled
state
expect '고친 커밋' "$(result api "$(last api)") $(label api) $(ups api)" "SUCCESS $sha 1"

echo '5. 기동 실패 복귀와 운영자의 SHA 지정 롤백'
good=$sha image=$(cat "$FIX/running/content-foundry-api")
touch "$FIX/fail-start"
change broken "$(app Broken)"; push
until_ok 120 '기동 실패' settled
rm "$FIX/fail-start"
expect '기동 실패 결과' "$(result api "$(last api)") $(label api)" "FAILURE $good"
expect '원래 이미지 ID' "$(cat "$FIX/running/content-foundry-api")" "$image"
logged api "$(last api)" '기동 확인 실패로 직전 이미지로 복귀했다'
change repaired "$(app Repaired)" "$(page Repaired)"; push
until_ok 120 '복구 커밋' settled
expect '복구 커밋' "$(label api) $(label web)" "$sha $sha"
touch "$FIX/hold-web"
change web-next "$(page Next)"; push
until_ok 60 '웹 빌드의 잠금 획득' grep -q "^build web $sha" "$FIX/events"
until_ok 60 'API 자동 빌드 시작' seen api "$sha"
number=$(( $(last api) + 1 ))
http -X POST "$(job api)/buildWithParameters?delay=0&DEPLOY_COMMIT=${good:0:12}" >/dev/null
sleep 3
expect '앞선 배포 중 수동 롤백은 기다림' "$(label api)" "$(git rev-parse HEAD~1)"
rm "$FIX/hold-web"
until_ok 180 '수동 롤백' settled
state
expect '수동 롤백 결과' "$(result api "$number") $(label api)" "SUCCESS $good"
logged api "$number" "api 수동 배포 $good"
expect '웹은 최신' "$(label web)" "$sha"
echo "최종 라벨 api=$(label api) web=$(label web)"
echo '통과: 실패와 복귀'

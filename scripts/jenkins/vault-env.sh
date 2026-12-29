#!/usr/bin/env bash
# Vault(KV v2)에서 compose 가 쓰는 값만 읽어 --env-file 용 파일을 만든다.
#   VAULT_ADDR, VAULT_PATH=kv/content-foundry/backend/prod/env, ENV_FILE, COMPOSE_FILE, VAULT_ROLE_ID, VAULT_SECRET_ID
#   PIPELINE_KEYS: Vault 가 아니라 배포 스크립트가 채우는 키(공백으로 나눔)
#
# 값은 로그와 명령 인자에 나오지 않는다. 자격과 토큰은 표준입력으로 curl 에 넘기고, 키 이름만 찍는다.
# 실패하면 아무것도 바꾸기 전에 멈추므로 실행 중인 컨테이너는 그대로다.
set +x
set -euo pipefail
umask 077
: "${VAULT_ADDR:?Jenkins 전역 환경 변수 VAULT_ADDR}" "${VAULT_PATH:?}" "${ENV_FILE:?}" "${COMPOSE_FILE:?}"
: "${VAULT_ROLE_ID:?}" "${VAULT_SECRET_ID:?}"
base="${VAULT_ADDR%/}"
case "$base" in https://*) ;; *) echo "VAULT_ADDR 는 https:// 여야 한다" >&2; exit 1 ;; esac

mkdir -p "$(dirname "$ENV_FILE")"
work="$(mktemp -d -p "$(dirname "$ENV_FILE")")"
token=
cleanup() {
  local rc=$?
  if [ -n "$token" ]; then
    printf 'X-Vault-Token: %s\n' "$token" | curl -q -sS --fail -o /dev/null --connect-timeout 5 --max-time 10 \
      --header @- -X POST "$base/v1/auth/token/revoke-self" || echo "Vault 토큰 폐기를 확인하지 못했다. 10분 뒤 저절로 끝난다" >&2
  fi
  rm -rf "$work"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 143' TERM

# 주석을 뺀 compose 의 ${KEY...} 와 그중 필수인 ${KEY:?}
keys() { grep -vE '^[[:space:]]*#' "$COMPOSE_FILE" | grep -oE "$1" | tr -d '${:?' | sort -u; }
printf '%s\n' ${PIPELINE_KEYS:-} | sort -u > "$work/pipeline"
keys '\$\{[A-Z][A-Z0-9_]*' | comm -23 - "$work/pipeline" > "$work/used"
keys '\$\{[A-Z][A-Z0-9_]*:\?' | comm -23 - "$work/pipeline" > "$work/required"
[ -s "$work/used" ] || { echo "$COMPOSE_FILE 에서 쓰는 키를 찾지 못했다" >&2; exit 1; }

jq -n '{role_id: env.VAULT_ROLE_ID, secret_id: env.VAULT_SECRET_ID}' \
  | curl -q -sS --fail --connect-timeout 10 --max-time 30 -X POST --data @- "$base/v1/auth/approle/login" > "$work/login" \
  || { echo "Vault 로그인에 실패했다" >&2; exit 1; }
token="$(jq -r '.auth.client_token // empty' "$work/login")"
rm -f "$work/login"
[ -n "$token" ] || { echo "Vault 로그인 응답에 토큰이 없다" >&2; exit 1; }

printf 'X-Vault-Token: %s\n' "$token" \
  | curl -q -sS --fail --connect-timeout 10 --max-time 30 --header @- "$base/v1/${VAULT_PATH%%/*}/data/${VAULT_PATH#*/}" > "$work/secret" \
  || { echo "$VAULT_PATH 를 읽지 못했다" >&2; exit 1; }

# 작은따옴표로 감싸 쓰므로 그 규칙을 깨는 값은 받지 않는다. 걸린 키의 이름만 찍는다
bad="$(jq -r --rawfile used "$work/used" '($used | split("\n")) as $u | .data.data | to_entries[] | select(.key | IN($u[]))
  | select((.value | type) != "string" or (.value | test("[\u0027\\\\\\n\\r]"))) | .key' "$work/secret")"
[ -z "$bad" ] || { echo "쓸 수 없는 값이 있다(문자열이 아님, 작은따옴표, 역슬래시, 줄바꿈): $bad" >&2; exit 1; }
missing="$(jq -r '.data.data | to_entries[] | select(.value != "") | .key' "$work/secret" | tr -d '\r' | sort -u | comm -23 "$work/required" -)"
[ -z "$missing" ] || { echo "$VAULT_PATH 에 필수 키가 없거나 비었다: $(tr '\n' ' ' <<< "$missing")" >&2; exit 1; }

jq -r --rawfile used "$work/used" '($used | split("\n")) as $u | .data.data | to_entries[] | select(.key | IN($u[]))
  | "\(.key)=\u0027\(.value)\u0027"' "$work/secret" > "$work/env"
mv -f "$work/env" "$ENV_FILE"
echo "$VAULT_PATH 에서 키 $(wc -l < "$ENV_FILE" | tr -d ' ')개를 읽었다"

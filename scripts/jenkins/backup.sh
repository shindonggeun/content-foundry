#!/usr/bin/env bash
# 운영 DB 를 덤프해 공개 키로 암호화하고 MinIO 에 올린다. 평문은 디스크에 쓰지 않는다.
#   ENV_FILE=<vault-env.sh 가 만든 파일>
# 복호화 키는 여기서 읽을 수 없는 Vault 경로에 있다. 오래된 백업은 버킷의 수명 규칙이 지운다.
set +x
set -euo pipefail
umask 077
: "${ENV_FILE:?}"
# vault-env.sh 가 작은따옴표로 감싸 쓴 파일이다
# shellcheck disable=SC1090
. "$ENV_FILE"
IMAGE="${BACKUP_PG_IMAGE:-postgres:17-alpine}"

[[ "$DB_URL" =~ ^jdbc:postgresql://([^:/]+):([0-9]+)/([A-Za-z0-9_]+)$ ]] || { echo "DB_URL 형식을 읽지 못했다" >&2; exit 1; }
host="${BASH_REMATCH[1]}" port="${BASH_REMATCH[2]}" db="${BASH_REMATCH[3]}"

work="$(mktemp -d -p "$(dirname "$ENV_FILE")")"
trap 'rm -rf "$work"' EXIT
base64 -d <<< "$BACKUP_CERT_BASE64" > "$work/cert.pem"

name="$db.$(date -u +%Y%m%dT%H%M%SZ).dump.cms"
PGPASSWORD="$SPRING_FLYWAY_PASSWORD" docker run --rm -e PGPASSWORD -e PGCONNECT_TIMEOUT=10 --memory 256m "$IMAGE" \
    pg_dump -Fc -h "$host" -p "$port" -U "$SPRING_FLYWAY_USER" "$db" \
  | openssl cms -encrypt -binary -stream -aes-256-gcm -outform DER -recip "$work/cert.pem" > "$work/$name"
size="$(stat -c %s "$work/$name")"

s3() { curl -q -sS --fail --connect-timeout 10 --max-time 900 --aws-sigv4 aws:amz:us-east-1:s3 \
  -K <(printf 'user = "%s:%s"\n' "$BACKUP_ACCESS_KEY" "$BACKUP_SECRET_KEY") "$@"; }
target="$BACKUP_ENDPOINT/$BACKUP_BUCKET/$name"
s3 -o /dev/null -T "$work/$name" "$target"
stored="$(s3 -I "$target" | tr -d '\r' | awk 'tolower($1) == "content-length:" { print $2 }')"
[ "$stored" = "$size" ] || { echo "올린 크기가 다르다: $stored, 원래 $size" >&2; exit 1; }
echo "백업했다: $name (${size}바이트)"

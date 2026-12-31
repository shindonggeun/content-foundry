#!/usr/bin/env bash
# Content Foundry 공통 개발 환경 초기화 스크립트.
# 반복 실행 가능(멱등), 공식 배포처·lockfile 우선, 비밀값 비노출, 중첩 AI 세션 실행 금지.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
if [[ -n "${CF_SETUP_STATE_DIR:-}" ]]; then
  STATE_DIR="${CF_SETUP_STATE_DIR}"
elif [[ -n "${XDG_CACHE_HOME:-}" ]]; then
  STATE_DIR="${XDG_CACHE_HOME}/content-foundry-setup"
elif [[ -n "${HOME:-}" ]]; then
  STATE_DIR="${HOME}/.cache/content-foundry-setup"
else
  STATE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/cf-setup-XXXXXX")"
fi
TIMEOUT_SEC="${CF_SETUP_TIMEOUT_SEC:-300}"
SKIP_DEPS="${CF_SETUP_SKIP_DEPS:-0}"
OFFLINE_CHECK="${CF_SETUP_OFFLINE_CHECK:-0}"

log() {
  printf '[setup-common] %s\n' "$*"
}

warn() {
  printf '[setup-common][WARN] %s\n' "$*" >&2
}

fail() {
  printf '[setup-common][ERROR] %s\n' "$*" >&2
  exit "$1"
}

run_with_timeout() {
  local seconds="$1"
  shift
  if command -v timeout >/dev/null 2>&1; then
    timeout "${seconds}" "$@"
  else
    "$@"
  fi
}

find_python() {
  if command -v python3 >/dev/null 2>&1; then
    printf '%s' "python3"
  elif command -v python >/dev/null 2>&1; then
    printf '%s' "python"
  else
    return 1
  fi
}

file_sha256() {
  local target="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${target}" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "${target}" | awk '{print $1}'
  else
    local py
    py="$(find_python)" || return 1
    "${py}" -c 'import hashlib, pathlib, sys; print(hashlib.sha256(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest())' "${target}"
  fi
}

check_java_21() {
  if ! command -v java >/dev/null 2>&1; then
    return 1
  fi
  local version_line major
  version_line="$(java -version 2>&1 | head -n 1 || true)"
  major="$(printf '%s' "${version_line}" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
  if [[ -z "${major}" ]]; then
    major="$(printf '%s' "${version_line}" | sed -nE 's/.*openjdk ([0-9]+).*/\1/p')"
  fi
  if [[ "${major}" == "21" ]]; then
    log "Java 확인: ${version_line}"
    return 0
  fi
  warn "Java 21 필요 (backend/apps/api/build.gradle.kts jvmToolchain(21)), 관측값: ${version_line:-unknown}"
  return 1
}

check_node_engine() {
  if ! command -v node >/dev/null 2>&1; then
    return 1
  fi
  local raw ver major minor patch
  raw="$(node -v 2>/dev/null || true)"
  ver="${raw#v}"
  IFS='.' read -r major minor patch <<< "${ver}"
  major="${major:-0}"
  minor="${minor:-0}"
  patch="${patch:-0}"
  # frontend/package.json: ^22.22.2 || ^24.15.0 || >=26.0.0
  # workers/render/package.json: >=22.18
  if (( major >= 26 )) \
    || (( major == 24 && minor >= 15 )) \
    || (( major == 22 && (minor > 22 || (minor == 22 && patch >= 2)) )); then
    log "Node.js 확인: ${raw}"
    return 0
  fi
  warn "Node.js 엔진 불일치 (필요: ^22.22.2 || ^24.15.0 || >=26.0.0), 관측값: ${raw:-unknown}"
  return 1
}

check_gradle_wrapper() {
  local props="${REPO_ROOT}/backend/gradle/wrapper/gradle-wrapper.properties"
  local gradlew="${REPO_ROOT}/backend/gradlew"
  if [[ ! -f "${props}" || ! -f "${gradlew}" ]]; then
    warn "Gradle Wrapper 파일이 없습니다: backend/gradlew 또는 gradle-wrapper.properties"
    return 1
  fi
  if ! grep -q '^distributionSha256Sum=' "${props}" || ! grep -q '^validateDistributionUrl=true' "${props}"; then
    warn "Gradle Wrapper 무결성 설정(distributionSha256Sum/validateDistributionUrl)을 확인하세요."
    return 1
  fi
  log "Gradle Wrapper 무결성 설정 확인 완료 (8.14.3)"
  return 0
}

install_npm_workspace() {
  local rel_dir="$1"
  local ws_dir="${REPO_ROOT}/${rel_dir}"
  local lockfile="${ws_dir}/package-lock.json"
  local stamp_name="${rel_dir//\//_}.lock.sha256"
  local stamp_file="${STATE_DIR}/${stamp_name}"

  if [[ ! -f "${lockfile}" ]]; then
    warn "lockfile 없음, 건너뜀: ${rel_dir}/package-lock.json"
    return 0
  fi

  local expected_hash current_hash=""
  expected_hash="$(file_sha256 "${lockfile}")"
  if [[ -f "${stamp_file}" ]]; then
    current_hash="$(cat "${stamp_file}" 2>/dev/null || true)"
  fi

  if [[ -d "${ws_dir}/node_modules" && "${current_hash}" == "${expected_hash}" ]]; then
    log "npm 의존성 이미 최신 상태 (건너뜀): ${rel_dir}"
    return 0
  fi

  if [[ "${SKIP_DEPS}" == "1" ]]; then
    log "CF_SETUP_SKIP_DEPS=1 지정으로 npm ci 생략: ${rel_dir}"
    return 0
  fi

  log "npm ci 실행 (lockfile 고정, timeout=${TIMEOUT_SEC}s): ${rel_dir}"
  local npm_args=(--prefix "${ws_dir}" ci --no-audit --no-fund)
  if [[ "${OFFLINE_CHECK}" == "1" ]]; then
    npm_args+=(--offline)
  fi
  if ! run_with_timeout "${TIMEOUT_SEC}" npm "${npm_args[@]}"; then
    fail 21 "npm ci 실패 또는 제한 시간 초과: ${rel_dir}"
  fi
  mkdir -p "${STATE_DIR}"
  printf '%s\n' "${expected_hash}" > "${stamp_file}"
  log "npm 의존성 준비 완료: ${rel_dir}"
}

main() {
  mkdir -p "${STATE_DIR}"
  log "저장소 경로 확인: ${REPO_ROOT}"

  local missing_required=()

  if ! command -v git >/dev/null 2>&1; then
    missing_required+=("git")
  else
    log "Git 확인: $(git --version 2>/dev/null || true)"
  fi

  local py_bin=""
  if py_bin="$(find_python)"; then
    log "Python 확인: $("${py_bin}" --version 2>&1 || true)"
  else
    missing_required+=("python3")
  fi

  if ! check_java_21; then
    missing_required+=("java-21")
  fi

  if ! check_node_engine; then
    missing_required+=("node")
  fi

  if ! command -v npm >/dev/null 2>&1; then
    missing_required+=("npm")
  else
    log "npm 확인: $(npm -v 2>/dev/null || true)"
  fi

  if ! check_gradle_wrapper; then
    missing_required+=("gradle-wrapper")
  fi

  if (( ${#missing_required[@]} > 0 )); then
    fail 10 "필수 런타임 또는 빌드 도구 누락: ${missing_required[*]}"
  fi

  # 선택적/기능별 도구 점검 (결손이 공통 초기화를 중단하지 않음)
  for opt in gh curl docker ffmpeg ffprobe; do
    if command -v "${opt}" >/dev/null 2>&1; then
      log "선택 도구 사용 가능: ${opt}"
    else
      warn "선택 도구 미설치(${opt}): 해당 영역 검증은 mock 또는 CI 워크플로로 대체됩니다."
    fi
  done

  install_npm_workspace "frontend"
  install_npm_workspace "workers/render"

  log "공통 개발 환경 초기화 완료"
}

main "$@"

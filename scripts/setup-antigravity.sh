#!/usr/bin/env bash
# Content Foundry Antigravity Remote Agents 전용 초기화 스크립트.
# .agents/environment.json 의 install 진입점으로 호출된다.
# 기존 Codex/Claude 설정을 변경하지 않으며, 상시 서비스나 중첩 AI 세션을 시작하지 않는다.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
STATE_DIR="${CF_SETUP_STATE_DIR:-${XDG_CACHE_HOME:-${HOME:-/tmp}/.cache}/content-foundry-setup}"
VERIFY_OUT="${CF_VERIFY_OUTPUT:-${STATE_DIR}/verify-antigravity.json}"

log() {
  printf '[setup-antigravity] %s\n' "$*"
}

warn() {
  printf '[setup-antigravity][WARN] %s\n' "$*" >&2
}

main() {
  mkdir -p "${STATE_DIR}"
  log "Antigravity 환경 초기화 시작 (저장소: ${REPO_ROOT})"

  # 1. 공통 개발 런타임 및 lockfile 기반 의존성 준비
  bash "${SCRIPT_DIR}/setup-common.sh"

  # 2. Antigravity 저장소 진입 파일 확인 (기존 Codex/Claude 파일 수정 없음)
  if [[ ! -f "${REPO_ROOT}/.agents/environment.json" ]]; then
    warn ".agents/environment.json 파일이 없습니다."
    exit 12
  fi

  local required_skills=(orchestrator issue issue-start pr cloud-supervisor)
  local missing_skills=()
  for skill in "${required_skills[@]}"; do
    if [[ ! -f "${REPO_ROOT}/.agents/skills/${skill}/SKILL.md" ]]; then
      missing_skills+=("${skill}")
    fi
  done
  if (( ${#missing_skills[@]} > 0 )); then
    warn "필수 프로젝트 스킬 누락: ${missing_skills[*]}"
    exit 13
  fi

  # 3. 선택적 플러그인/MCP는 설치 실패로 일반 개발 환경을 막지 않음.
  # GitHub·Context7은 계정 단위 Marketplace/원격 MCP를 우선 사용하므로 세션마다 npm install을 반복하지 않는다.
  # Context Mode·TokenEconomizer는 Remote Agents 지속성 및 지원 여부가 확인된 경우에만 선택 적용한다.
  log "선택적 플러그인(GitHub, Context7, Context Mode, TokenEconomizer)은 프로젝트 필수 초기화를 차단하지 않습니다."

  # 4. 환경 검증 실행 및 증거 스냅샷 기록 (추적 파일 외부 상태 디렉터리)
  bash "${SCRIPT_DIR}/verify-environment.sh" --provider antigravity --json > "${VERIFY_OUT}"
  log "환경 검증 완료: ${VERIFY_OUT}"
}

main "$@"

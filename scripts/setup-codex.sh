#!/usr/bin/env bash
# Content Foundry Codex 보조 초기화 진입점.
# 기존 Codex Cloud 환경 구축 방식을 변경하거나 .agents/environment.json 을 자동 실행하지 않는다.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

bash "${SCRIPT_DIR}/setup-common.sh"
bash "${SCRIPT_DIR}/verify-environment.sh" --provider codex

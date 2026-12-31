# GEMINI.md

This file provides guidance to Google Antigravity (`agy`, Antigravity App, Antigravity Remote Agents) when working in this repository.

프로젝트 공통 작업 원칙, 설계 기준, 검증 기록과 승인 경계는 [AGENTS.md](AGENTS.md)를 정본으로 따른다. 현재 단계와 계약 문서는 [설계 문서 지도](docs/README.md)를 확인한다.

## Antigravity 전용 참조

- 모델·추론 강도 라우팅 및 `.agents/agents/` 서브에이전트 규칙: [docs/antigravity-agents.md](docs/antigravity-agents.md) · [config/agent-routing/antigravity.yaml](config/agent-routing/antigravity.yaml)
- Remote Agents 환경 초기화(`.agents/environment.json`)와 검증: [docs/antigravity-environment.md](docs/antigravity-environment.md)
- Remote Agents 감독, 사용량 정책과 플러그인 검증: [docs/antigravity-cloud-supervisor.md](docs/antigravity-cloud-supervisor.md)

## 실행 경계

- `.agents/environment.json`은 Antigravity Remote Agents 초기화 전용이며 다른 공급자(Codex, Claude Code)에서 자동 실행하지 않는다.
- 기존 프로젝트 비즈니스 로직과 서비스 아키텍처, 승인 정책(유료 호출·계정 연결·공유 인프라·실제 업로드/공개는 명시적 승인 필요)은 [AGENTS.md](AGENTS.md)와 [CONTRIBUTING.md](CONTRIBUTING.md)를 그대로 따른다.
- 기본 운영 방식은 Cloud-Only이며, 서브에이전트가 추가 Remote Agent를 생성하거나 재귀적으로 에이전트를 호출하지 않는다.

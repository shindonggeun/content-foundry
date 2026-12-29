# Codex 스킬 및 모델 라우팅

프로젝트 스킬의 진입점은 `.agents/skills/`에 있고, Codex 역할 설정은 `.codex/agents/`에 있다. Content Foundry의 Claude 작업 절차에서 이슈·PR 양식, 설계·검증 기준, 프로젝트 권한을 공유한다. [Claude Code 역할과 등급](claude-agents.md)

| 역할 | Claude Code 기준 | Codex 요청값 |
| --- | --- | --- |
| 아키텍처·교차 모듈 설계 | Fable · `xhigh` | Astra 6.3 `gpt-6.3-astra` · 표준 설계 `high`, 경합·계약 설계의 역할 기본값 `xhigh` |
| 위험 구현·전용 검토 | Opus · `high` | Sol 6.2 `gpt-6.2-sol` · `high`, 어려운 정합성 조사에 `xhigh` |
| 일반 구현·검토 | Sonnet · `medium` | Sol 6.2 · `medium`, 원인 확인이 필요하면 `high` |
| 위치 탐색·정형 Git/GitHub 작업 | Haiku · `medium`/`low` | Terra 6.1 `gpt-6.1-terra` · `medium`/`low` |

위 표는 작업 위험도와 역할에 따른 대응이다. Terra는 2026-12-29에 공식 모델 목록과 로컬 Codex 모델 캐시에서 확인한 6.1을 적용한다. Astra의 `high`와 `xhigh`는 Codex 추론 강도이며, Pro 계정의 모델 접근 여부는 실제 모델 선택 화면에서 확인한다. [OpenAI 모델 목록](https://developers.openai.com/api/docs/models) · [Codex 설정](https://learn.chatgpt.com/docs/config-file/config-reference)

운영 규칙은 다음과 같다.

- `T0`은 메인 세션에서 바로 처리한다. 위험 신호가 없는 `T1`·`T2`에는 일반 구현과 검토 등급을 쓴다. 승인·비용·Kafka·권한·외부 제출·동시성을 건드리면 핵심 등급으로 올린다. `T3` 설계는 설계 역할로 분리한다.
- 위임이 허용된 작업에서만 역할을 호출한다. 도구가 요청한 모델·추론 조합을 실제 제공할 때 호출 인자로 조정한다. 적용값을 확인할 수 없으면 기록에 미확인으로 표시한다. 설계·탐색·검토 역할은 읽기 및 검사 실행을 맡고, 메인 세션이 수정 권한과 검증 결과를 확인한다.
- `$issue-start`, `$issue`, `$pr`은 요청 범위에서만 Git과 GitHub에 변경을 낸다. 구현 기준 브랜치와 PR 대상은 `main`이다. 워크트리는 소유 경로가 겹치지 않도록 분리한다.
- Claude 역할이나 공유 스킬의 설명을 바꾸면 `python -B -X utf8 scripts/sync_codex_skills.py`로 Codex 진입점과 역할을 갱신한다. `--check`는 UTF-8 바이트까지 일치하는지 확인한다. 감독 스킬은 Codex Cloud 동작을 직접 정의한다. [감독 운영](codex-cloud-supervisor.md)

# Content Foundry 작업 지침

[AGENTS.md](AGENTS.md)를 읽고 해당 지침을 적용한다. 현재 단계, 계약과 확인할 문서는 [설계 문서 지도](docs/README.md)에 있다.

## 스킬과 역할

스킬은 `.claude/skills/`, 하위 에이전트는 `.claude/agents/` 에 있다. 전체 목록과 등급·권한 규칙은 [스킬 · 역할 운영](docs/claude-agents.md)을 따른다.

- 비단순 개발 작업은 `/orchestrator` 로 분류하고 필요한 역할만 부른다.
- 작업 상태·Kafka 를 바꾸면 `/workflow-guard`, 승인·비용·공급사·발행을 바꾸면 `/publish-guard` 를 돌린다.
- 이슈·브랜치·PR 은 `/issue` · `/issue-start` · `/pr` 을 쓴다. 커밋·푸시·이슈·PR 은 요청받았을 때만 만든다.
- 작업 트리를 다른 세션과 같이 쓴다. `git add -A` · `git add .` · `git stash` 를 쓰지 않고 경로를 하나씩 스테이징한다.
- 완료 보고 전에 검증 명령을 실제로 돌린다. 돌리지 않은 것은 미실행으로 적는다.

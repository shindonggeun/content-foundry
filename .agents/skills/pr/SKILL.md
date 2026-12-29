---
name: pr
description: "content-foundry Pull Request 를 저장소 템플릿으로 작성하고 gh 로 main 대상 PR 을 만든다. 브랜치명에서 이슈 번호를 읽어 Closes/Refs 로 연결하고, 변경 경로로 라벨을, assignee 는 @me 로 지정한다. $pr 요청, PR body, pull request 생성, '[BE] feat: ... PR 올려줘' 가 트리거다."
---

# pr

[공유 작업 절차](../../../.claude/skills/pr/SKILL.md)를 읽고 아래 Codex 규칙을 적용한다.
공유 문서의 검증·경로·GitHub 규칙을 따른다. 스킬 호출은 `$이름`으로 해석하고,
Claude 도구·frontmatter·모델 라우팅은 Codex 실행 설정으로 대체한다.

## Codex 모델 라우팅

[Codex 역할과 등급](../../../docs/codex-agents.md)을 따른다. 운영체제와 도구의 실제 지원 모델 목록도 확인한다.
위임 범위가 승인되어 있으면 `.codex/agents/`의 같은 이름의 역할을 사용한다.
쓰기 역할은 기본 순차 실행이며, 동시 쓰기는 명시된 범위와 격리된 워크트리가 있을 때만 한다.
호출에 모델·추론 재지정이 지원되면 분류에 맞게 한 번만 지정한다. 지원 범위가 다르면 역할 기본값을 사용하고 실제 값이나 미확인 상태를 기록한다.

작업 트리와 요청 범위를 먼저 확인하고, 승인된 Git/GitHub 변경만 실행한다.

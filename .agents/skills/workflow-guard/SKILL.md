---
name: workflow-guard
description: "content-foundry 의 비동기 작업 코드를 workflow-design 기준으로 점검한다. 상태 전이, outbox/inbox 트랜잭션, 커밋 뒤 offset ACK, fenced lease, retry·DLT, 취소 경합, DAG join 유일성, executor 포화를 본다. job·Kafka listener·relay·복구 스케줄러·worker 변경이나 관련 PR 직전이 트리거다."
---

# workflow-guard

[공유 작업 절차](../../../.claude/skills/workflow-guard/SKILL.md)를 읽고 아래 Codex 규칙을 적용한다.
공유 문서의 검증·경로·GitHub 규칙을 따른다. 스킬 호출은 `$이름`으로 해석하고,
Claude 도구·frontmatter·모델 라우팅은 Codex 실행 설정으로 대체한다.

## Codex 모델 라우팅

[Codex 역할과 등급](../../../docs/codex-agents.md)을 따른다. 운영체제와 도구의 실제 지원 모델 목록도 확인한다.
위임 범위가 승인되어 있으면 `.codex/agents/`의 같은 이름의 역할을 사용한다.
쓰기 역할은 기본 순차 실행이며, 동시 쓰기는 명시된 범위와 격리된 워크트리가 있을 때만 한다.
호출에 모델·추론 재지정이 지원되면 분류에 맞게 한 번만 지정한다. 지원 범위가 다르면 역할 기본값을 사용하고 실제 값이나 미확인 상태를 기록한다.

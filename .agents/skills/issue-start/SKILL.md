---
name: issue-start
description: "content-foundry GitHub 이슈 번호로 작업을 시작한다. 이슈를 gh 로 읽어 브랜치명(<type>/<영역>/<번호>-<요약>)을 만들고 최신 origin/main 에서 분기(또는 워크트리 생성)한 뒤, 이슈의 작업 범위를 작업 계획으로 정리한다. $issue-start 12, '12번 이슈 시작하자', '이슈 브랜치 따줘', '워크트리 파줘' 요청이 트리거다."
---

# issue-start

[공유 작업 절차](../../../.claude/skills/issue-start/SKILL.md)를 읽고 실행 중인 공급자 규칙을 적용한다.
공유 문서의 검증·경로·GitHub 규칙을 따른다. Codex에서는 `$이름`, Antigravity에서는 `/이름`으로 스킬을 해석하고,
Claude 도구·frontmatter·모델 라우팅은 현재 공급자의 실행 설정으로 대체한다.

## Codex 모델 라우팅

[Codex 역할과 등급](../../../docs/codex-agents.md)을 따른다. 운영체제와 도구의 실제 지원 모델 목록도 확인한다.
위임 범위가 승인되어 있으면 `.codex/agents/`의 같은 이름의 역할을 사용한다.
쓰기 역할은 기본 순차 실행이며, 동시 쓰기는 명시된 범위와 격리된 워크트리가 있을 때만 한다.
호출에 모델·추론 재지정이 지원되면 분류에 맞게 한 번만 지정한다. 지원 범위가 다르면 역할 기본값을 사용하고 실제 값이나 미확인 상태를 기록한다.

## Antigravity 모델·서브에이전트 라우팅

Antigravity(`agy`, Antigravity App, Remote Agents)에서 실행할 때는 [Antigravity 역할과 라우팅](../../../docs/antigravity-agents.md) 및 [라우팅 정책](../../../config/agent-routing/antigravity.yaml)을 따른다.
스킬 호출은 `/이름`으로 해석하고, 커스텀 서브에이전트는 `.agents/agents/`의 동일 역할을 사용한다.
T0~T3 분류와 위험 신호에 따라 Carbon High(설계)·Neon High(핵심)·Helium Medium(일반)·Hydrogen Low(빠름)를 적용하며, `xhigh` 자동 실행과 재귀 에이전트 생성은 금지한다.
실제 적용 모델·추론 강도를 런타임에서 확인할 수 없으면 `UNCONFIRMED`로 기록한다.

작업 트리와 요청 범위를 먼저 확인하고, 승인된 Git/GitHub 변경만 실행한다.

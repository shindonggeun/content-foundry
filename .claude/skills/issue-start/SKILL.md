---
name: issue-start
description: "content-foundry GitHub 이슈 번호로 작업을 시작한다. 이슈를 gh 로 읽어 브랜치명(<type>/<영역>/<번호>-<요약>)을 만들고 최신 origin/main 에서 분기(또는 워크트리 생성)한 뒤, 이슈의 작업 범위를 작업 계획으로 정리한다. /issue-start 12, '12번 이슈 시작하자', '이슈 브랜치 따줘', '워크트리 파줘' 요청이 트리거다."
argument-hint: "<이슈 번호> [--worktree]"
context: fork
agent: git-ops
model: haiku
effort: low
background: false
---

# Issue Start

이슈 하나의 작업을 규칙대로 시작한다. 대화 기록 없이 실행될 수 있으므로 필요한 정보는 인자(이슈 번호, `--worktree`)와 저장소에서만 얻는다.

## Read First

- [CONTRIBUTING.md](../../../CONTRIBUTING.md) "이슈와 브랜치"

## 절차

1. **이슈 읽기**

   ```bash
   gh issue view <번호> --json number,title,state,assignees,labels,body
   ```

   - 닫힌 이슈면 멈추고 알린다.
   - 담당자가 비어 있으면 보고에 적는다.

2. **브랜치명 만들기** — `<type>/<영역>/<번호>-<요약>`

   | 제목 | 값 |
   |------|-----|
   | `feat`·`fix`·`docs`·`test`·`refactor`·`chore` 그대로 | `type` |
   | `[BE]` → `be`, `[WEB]` → `web`, `[MEDIA]` → `media`, `[INFRA]` → `infra`, `[DOCS]` → `docs` | `영역` |
   | 제목 요약을 영문 kebab-case 2~4단어로 | `요약` |

   예: `[BE] feat: 작업 수락 트랜잭션과 lease 추가` (#12) → `feat/be/12-job-acceptance-lease`

3. **작업 트리 확인 · 모드 결정** — `git status --short`
   - 인자에 `--worktree`·`워크트리` 가 있거나 커밋되지 않은 변경이 있으면 **워크트리 모드**다.
     남의 변경을 건드리지 않고 별도 디렉터리에서 시작한다. `git stash` 로 치우지 않는다.
   - 그 외에는 현재 작업 트리에서 분기한다.

4. **분기**

   ```bash
   git fetch origin
   # 기본
   git switch --no-track -c <브랜치명> origin/main
   # 워크트리 모드 — 메인 저장소 밖 content-foundry-wt/<번호>-<요약>
   MAIN=$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")
   git worktree add --no-track -b <브랜치명> "$MAIN/../content-foundry-wt/<번호>-<요약>" origin/main
   ```

   - **`--no-track` 을 붙인다.** 원격 브랜치에서 분기하면 git 이 upstream 을 `origin/main` 으로 잡아, 맨 `git push` 가 main 쪽을 향할 수 있다.
     upstream 은 첫 푸시 `git push -u origin HEAD` 가 잡는다. 분기 뒤 `git rev-parse --abbrev-ref @{u}` 가 비어 있어야 한다.
   - 같은 이름의 브랜치나 워크트리(`git worktree list`)가 이미 있으면 새로 만들지 않고 멈춰서 보고한다.
   - 이슈가 필요로 하는 코드가 `origin/main` 에 없으면(아직 머지되지 않은 선행 작업) 보고에 적는다. 다른 base 는 호출자가 정한다.

5. **작업 계획 출력** — 이슈의 `작업 범위` · `인수 기준` 을 그대로 가져와 순서를 매긴다.
   - `[BE]` 이고 새 모듈·컨텍스트면 `/backend-feature-bootstrap` 을 먼저 권한다.
   - 작업·이벤트 이슈면 `docs/workflow-design.md`, 승인·근거면 `docs/editorial-review.md`, 렌더·발행이면 `docs/media-and-publication.md` 를 읽을 문서로 적는다.
   - 큰 작업이면 `/orchestrator` 로 분류를 권한다.

## 출력

```text
ISSUE START
===========
Issue:    #12 [BE] feat: 작업 수락 트랜잭션과 lease 추가
Branch:   feat/be/12-job-acceptance-lease (from origin/main @ <short sha>)
Worktree: D:/.../content-foundry-wt/12-job-acceptance-lease   (워크트리 모드일 때만 — 이후 작업은 이 경로에서)
Assignee: shindonggeun   Labels: enhancement, backend-core, phase:p1

Read First:
- docs/workflow-design.md
- ...

Plan:
1. ...
2. ...

Done When:
- ... (인수 ID)
```

## Rules

- 커밋·푸시는 하지 않는다. 브랜치(워크트리) 생성과 계획까지만 한다.

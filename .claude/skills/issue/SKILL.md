---
name: issue
description: "content-foundry GitHub 이슈를 한국어 템플릿으로 작성하고 gh CLI 로 바로 등록한다. 담당자는 shindonggeun 으로 지정하고 유형·영역·단계 라벨을 붙인다. /issue 요청, '이슈 만들어줘/등록해줘/쪼개줘', [BE]/[FE]/[MEDIA] feat: ... 제목 생성, 기능을 여러 이슈로 나눠 일괄 등록할 때 사용한다."
---

# Issue

content-foundry 이슈를 작성하고 **gh 로 바로 등록**한다.

## Read First

- [CONTRIBUTING.md](../../../CONTRIBUTING.md) — 양식, 담당자, 라벨, 제목
- [docs/implementation-plan.md](../../../docs/implementation-plan.md) — 단계와 작업 순서

## 모드

| 요청 | 동작 |
|------|------|
| 기본 (`/issue ...`, "이슈 등록해줘") | 작성 → **바로 등록** → 결과 표 출력 |
| "초안만", "등록하지 말고", `--draft` | 작성한 제목·본문만 출력하고 등록하지 않는다 |
| 큰 기능 ("P1 이슈 쪼개줘") | 나눈 목록을 먼저 표로 보여주고 등록한다 |

## 1. 쪼개기

- **검증 가능한 기능 단위**로 쪼갠다. 하나의 이슈 = 하나의 PR 을 목표로 하고 **30파일 이내**로 잡는다.
- 명세·구현·테스트를 한 이슈에 묶는다. "DTO 작성" 처럼 단계로 쪼개지 않는다.
- 단계 계획의 작업 ID(P1-1 …)와 인수 ID(P1-01 …)를 이슈에 연결한다.
- migration 과 이벤트 계약을 동시에 바꾸는 작업은 선후 관계를 정해 나눈다.
- 백엔드와 화면·렌더가 같은 기능을 다루면 영역별로 따로 만들고 본문에서 서로 참조한다.

## 2. 제목

`[영역] type: 요약`

| 영역 | 범위 |
|------|------|
| `BE` | `backend/`, 백엔드가 소유한 `contracts/` |
| `FE` | `frontend/`. 폰과 PC를 함께 맞추는 반응형 PWA 하나라 웹과 모바일을 나누지 않는다 |
| `MEDIA` | `workers/`, 렌더·음성·자막 계약 |
| `INFRA` | `*.Dockerfile`, 배포 compose, 빌드, CI, Claude 설정, 저장소 공통 설정 |
| `DOCS` | 문서만 |

타입은 `feat` · `fix` · `docs` · `test` · `refactor` · `chore`. 예정된 작업 목적으로 고른다. 기존 동작의 테스트 보강은 `test`, 기능과 그 테스트를 함께 계획하면 `feat` 다.

예: `[BE] feat: 작업 수락 트랜잭션과 lease 추가`, `[MEDIA] feat: 한글 자막 합성 추가`

## 3. 담당자

`shindonggeun`. 사용자가 담당자를 직접 말하면 그것이 우선한다.

## 4. 라벨

**유형 + 영역 + 단계**를 조합한다.

| 구분 | 라벨 |
|------|------|
| 유형 | `feat` → `enhancement`, `fix` → `bug`, `docs` → `documentation`, `refactor` → `refactor`, 그 외 없음 |
| 영역 | 백엔드 코드 `backend-core`, 백엔드 문서 `backend-docs`, 공통 문서 `common-docs`, 화면 `frontend-web`, 렌더·음성 `media`, 인프라 `infra`, 저장소 설정 `repository-setup` |
| 단계 | `phase:p0`, `phase:p1` — 이슈의 인수 범위에 해당할 때만 |

등록 전에 `gh label list` 로 확인한다. **표에 없는 라벨은 만들지 않는다.** P2 이후 단계 라벨이 필요하면 사용자에게 묻는다.

## 5. 본문

[.github/ISSUE_TEMPLATE](../../../.github/ISSUE_TEMPLATE) 의 양식을 **파일에서 읽어** 그 절 구성을 그대로 쓴다. 앞머리(frontmatter)와 안내 주석은 뺀다.

| 양식 | 사용하는 경우 |
|------|---------------|
| `feature-issue.md` | 기능·구성 작업 |
| `bug-issue.md` | 버그 |
| `design-issue.md` | API·이벤트·DB·승인·운영 경계의 설계 변경 |

- 배경에 단계(P0~P6)를, 인수 기준에 인수 ID 와 실행 명령을, 의존성에 선행 이슈를 적는다.
- 체크박스는 절마다 2~6개. `[BE]` 이슈면 API·이벤트 초안(경로·키·권한)을 작업 범위에 적는다.
- 외부 유료 호출·공유 인프라·실제 업로드가 필요하면 "승인 필요" 를 의존성에 적는다.

## 6. 등록 절차

1. **중복 확인** — `gh issue list --state all --search "<핵심 키워드> in:title" --limit 10`. 같은 일이 있으면 등록하지 않고 알린다.
2. **본문 파일 저장** — Write 도구로 본문을 임시 파일(세션 scratchpad)에 UTF-8 로 저장한다. 셸 문자열로 넘기면 한글·백틱·`$` 가 깨진다.
3. **등록**

   ```bash
   gh issue create \
     --title "[BE] feat: 작업 수락 트랜잭션과 lease 추가" \
     --body-file <본문 파일> \
     --assignee shindonggeun \
     --label enhancement --label backend-core --label "phase:p1"
   ```

4. 여러 건이면 **선후 관계 순서대로** 등록하고, 뒤 이슈 본문의 의존성에 앞 이슈 번호를 적는다.
5. **게시 확인** — `gh issue view <번호> --json title,body` 로 한글이 `?` 나 대체 문자로 바뀌지 않았는지 본다.
6. 등록 실패(권한, 없는 라벨)는 숨기지 않고 그대로 보고한다.

## 7. 출력

```text
| # | 제목 | 담당 | 라벨 | 브랜치 제안 |
|---|------|------|------|-------------|
| 12 | [BE] feat: 작업 수락 트랜잭션과 lease 추가 | shindonggeun | enhancement, backend-core, phase:p1 | feat/be/12-job-acceptance-lease |
```

브랜치 제안은 `<type>/<영역>/<번호>-<영문 kebab 2~4단어>` 다 (영역은 `be`·`fe`·`media`·`infra`, `[DOCS]` → `docs`).
작업을 바로 시작하려면 `/issue-start <번호>` 를 안내한다.

## Rules

- 한국어로 쓴다.
- 토큰·키, 서명 URL, 실제 영상·계정 식별자, 개인정보, 수집 원문 전체를 본문에 쓰지 않는다.
- 범위가 너무 크면 등록 전에 쪼개는 안을 먼저 보여준다.

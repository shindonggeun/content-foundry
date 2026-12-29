---
name: pr
description: "content-foundry Pull Request 를 저장소 템플릿으로 작성하고 gh 로 main 대상 PR 을 만든다. 브랜치명에서 이슈 번호를 읽어 Closes/Refs 로 연결하고, 변경 경로로 라벨을, assignee 는 @me 로 지정한다. /pr 요청, PR body, pull request 생성, '[BE] feat: ... PR 올려줘' 가 트리거다."
argument-hint: "검증: <실행한 명령과 결과> [인수: P1-04 ...] [이슈: 완료|부분] [참고: ...] [호환성: ...] [--draft]"
context: fork
agent: git-ops
model: haiku
effort: low
background: false
---

# PR

content-foundry PR 본문을 작성하고 **gh 로 생성**한다. 대화 기록 없이 실행될 수 있으므로 필요한 정보는 인자와 저장소에서만 얻는다.

## Read First

- [CONTRIBUTING.md](../../../CONTRIBUTING.md) "커밋과 PR" · "UTF-8 확인"
- [.github/PULL_REQUEST_TEMPLATE.md](../../../.github/PULL_REQUEST_TEMPLATE.md)

## 모드

| 요청 | 동작 |
|------|------|
| 기본 (`/pr`) | 본문 작성 → 푸시 → **PR 생성** → URL 출력 |
| "초안만", `--draft-body` | 제목·본문만 출력 |
| "드래프트 PR", `--draft` | `gh pr create --draft` |

## 입력 (인자)

호출자(메인 세션)는 저장소에서 알 수 없는 사실을 인자로 넘긴다.

| 인자 | 쓰는 곳 | 없을 때 |
|------|---------|---------|
| `검증:` 실제로 돌린 명령·환경·결과, 미실행 사유 | `검증 내역` 표 | 본문 파일까지만 만들고 **푸시·생성하지 않는다** — "검증 내역 필요" 로 보고 |
| `인수:` 인수 ID | `검증 내역` 표의 인수 ID | 빈칸 대신 `-` |
| `이슈:` 완료 / 부분 | `Closes` / `Refs` | `Refs` 로 연결한다 |
| `참고:` 리뷰어가 알 점, guard 결과, 30파일 초과 이유 | `주요 변경 사항` 끝 | 저장소에서 확인한 사실만 적는다 |
| `호환성:` migration 순서, 이벤트 호환, 롤백, 외부 승인 | `마이그레이션 · 호환성 · 공유 인프라` | migration·`contracts/`·`deploy/` 가 바뀌었으면 PR 을 만들지 않고 필요한 내용을 보고한다 |

## 절차

1. **변경 범위 확인**

   ```bash
   git status --short
   git fetch origin
   git log --oneline origin/main..HEAD
   git diff --stat origin/main...HEAD
   git diff --name-only origin/main...HEAD
   ```

   - 현재 브랜치가 `main`·`develop` 이거나 `origin/main` 보다 앞선 커밋이 없으면 멈추고 보고한다.
   - 커밋되지 않은 변경이 있으면 PR 에 포함되지 않는다고 알린다. 남의 변경일 수 있으니 대신 커밋하지 않는다.
   - **30파일 / 1,000줄을 넘으면**(lockfile 제외) 인자 `참고:` 의 이유를 적는다. 이유가 없으면 PR 을 만들지 않고
     파일 수·줄 수를 보고한다 — 쪼갤지는 호출자가 정한다.
   - `.env`, 키·인증서, 임시 파일, `workers/render/out/` 이 들어 있으면 멈추고 보고한다.

2. **이슈 번호** — 브랜치명 `<type>/<영역>/<번호>-<요약>` 의 번호를 쓴다. `gh issue view <번호> --json title,state` 로 확인한다.
   번호가 없으면 인자에서 찾고, 그래도 없으면 멈추고 보고한다.

3. **제목** — `[BE|WEB|MEDIA|INFRA|DOCS] type: 요약`. 이슈가 아니라 **커밋된 diff** 의 영역과 주된 목적으로 고른다.

4. **라벨** — 변경 경로와 제목 타입으로 정한다.

   | 조건 | 라벨 |
   |------|------|
   | `backend/**` | `backend-core` |
   | `frontend/**` | `frontend-web` |
   | `workers/**` | `media` |
   | `*.Dockerfile` · `docker-compose-*.yml` · CI | `infra` |
   | `docs/**` 만 | `common-docs` |
   | `.github/**` · `.claude/**` · 루트 설정 | `repository-setup` |
   | `feat` / `fix` / `docs` / `refactor` | `enhancement` / `bug` / `documentation` / `refactor` |
   | 이슈에 단계 라벨이 있으면 | 같은 `phase:*` |

   저장소에 없는 라벨은 만들지 않고 보고한다.

5. **본문 작성** — 템플릿 파일의 절을 그대로 채워 Write 도구로 저장소 밖 임시 파일에 UTF-8 로 저장한다. 안내 주석은 지운다.
   - `리뷰 체크리스트` 는 확인한 항목만 체크한다.
   - `검증 내역` 에는 인자로 받은 **실제로 돌린 명령과 결과**만 적는다. 미실행·실패를 숨기지 않는다.
   - 작업·승인·비용·발행을 건드렸으면 `/workflow-guard` · `/publish-guard` 결과 요약을 적는다. 받지 못했으면 "미실행" 으로 적는다.
   - 해당 없는 절은 "해당 없음" 으로 적는다.
   - 본문 끝에 호출자가 준 도구 표기 줄이 있으면 그대로 붙인다.

6. **PR 상태 확인 · 푸시 · 생성**

   ```bash
   gh pr view --json number,state,url   # 현재 브랜치의 PR
   ```

   - `MERGED`·`CLOSED` 면 **푸시하지 않고** 보고한다.
   - `OPEN` 이면 푸시한 뒤 `gh pr edit <번호> --title <제목> --body-file <본문 파일>` 로 갱신한다. 타입이 바뀌면 이전 타입 라벨을 제거한다.
   - PR 이 없으면 푸시 · 생성한다.

   ```bash
   git push -u origin HEAD
   gh pr create --base main \
     --title "[BE] feat: 작업 수락 트랜잭션과 lease 추가" \
     --body-file <본문 파일> \
     --assignee @me \
     --label enhancement --label backend-core --label "phase:p1"
   ```

7. **게시 확인** — `gh pr view <번호> --json title,body` 로 한글이 `?` 나 대체 문자로 바뀌지 않았는지 본다.

8. **출력** — PR URL, 붙인 라벨, 연결한 이슈, 그리고 머지 방법을 안내한다:
   `gh pr merge <번호> --rebase` (저장소는 rebase 머지만 허용). 머지 뒤 브랜치·워크트리·이슈 정리는 `git-ops` 에 맡긴다.

## Rules

- 한국어로 쓴다. 기능 단위로 묶고 파일 나열식 changelog 를 피한다.
- 토큰, 서명 URL, 실제 계정·영상 식별자, 개인정보, 원문 전체는 포함하지 않는다.
- 머지하지 않는다.

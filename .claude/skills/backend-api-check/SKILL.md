---
name: backend-api-check
description: content-foundry 의 REST·SSE API(경로, 채널 권한, 202 접수, 멱등 키, If-Match, 오류 본문, 페이지네이션, OpenAPI)와 이벤트 봉투가 docs/contracts.md 를 따르는지 점검한다. Controller/DTO/이벤트 스키마 변경이나 PR 직전 계약 확인이 트리거다.
---

# Backend API Check

API 와 이벤트 구현이 계약 문서와 일치하는지 점검한다. 코드를 고치지 않고 보고한다.

## When to Use

- Controller, request/response DTO, SSE 응답을 추가·수정했을 때
- `contracts/**` 스키마를 추가·수정했을 때
- PR 직전 계약(화면과 worker 가 보는 모양)을 확인할 때

## Read First

1. [docs/contracts.md](../../../docs/contracts.md)
2. [docs/architecture.md](../../../docs/architecture.md) §10 REST API, 이벤트면 §7.2 (해당 절만)
3. [docs/system-design.md](../../../docs/system-design.md) "검수 화면과 역할"

## 대상 확보

```bash
git diff --name-only origin/main...HEAD -- backend contracts
git status --short -- backend contracts
```

새로 생긴 Controller 와 스키마는 전부 본다.

## What to Check

1. **경로** — `architecture.md` §10 의 v1 경로와 일치하는가. 다르면 문서가 함께 바뀌었는가. 복수형 kebab-case

2. **권한**
   - 채널 자원의 읽기·쓰기·승인·목록·파일 URL·SSE 가 같은 범위 검사를 거친다
   - 행위자와 채널을 요청 본문이 아니라 인증과 DB 에서 정한다
   - 타 채널 자원의 응답(403/404)이 한 규칙으로 통일돼 있다

3. **비동기 접수**
   - 길고 비싼 작업은 **DB 커밋 뒤 202** 와 job ID·조회 경로를 돌려준다
   - 요청 스레드에서 렌더·공급사 호출·Kafka 직접 발행을 하지 않는다

4. **멱등·동시 편집**
   - 접수 요청이 `Idempotency-Key` 를 받는다. 같은 키·같은 입력은 기존 응답, 다른 입력은 409 `IDEMPOTENCY_CONFLICT`
   - 편집은 `If-Match`, 승인은 제출 해시로 현재 대상을 대조한다. 불일치는 409 `VERSION_CONFLICT`·`APPROVAL_STALE`

5. **오류** — 본문이 `{code,message,traceId,details}` 이고, 400/422/401/403/409 구분이 계약과 같다. 내부 예외·SQL·공급사 원문이 나가지 않는다

6. **응답 모양**
   - JPA entity·domain 을 그대로 직렬화하지 않는다
   - 목록에 페이지네이션과 상한이 있다
   - 미수집·미확인 값은 null 이나 명시적 상태다. 추정 비용과 실제 비용을 구분한다
   - 시각은 UTC ISO-8601, 비용은 단위와 함께
   - secret 참조·토큰·업로드 세션 URL 이 없다

7. **SSE** — 이벤트 ID·revision 이 있고, `Last-Event-ID` 재접속과 재생 구간 이탈 시 snapshot 복구 경로가 있다. Kafka offset 을 cursor 로 노출하지 않는다

8. **이벤트 스키마** — 필수 필드·키가 contracts 의 봉투 표와 같다. v1 은 선택 필드 추가만 허용하고, 의미·필수 여부·키 변경은 새 버전과 전환 계획이 있다. 정상·거절 fixture 로 검증한다

9. **OpenAPI** — 문서와 실제 응답이 일치하고, 생성 타입을 쓰는 화면에 영향이 있으면 적는다

## Output Format

```text
BACKEND API CHECK
=================

Scope: [controller, schema or feature]

Findings:
1. [CRITICAL|HIGH|MEDIUM|LOW] [file:line]
   - issue
   - expected rule (doc 절)
   - recommended fix

Contract Impact:
- [경로·필드·오류 코드·이벤트 변경과 영향을 받는 화면·consumer] (없으면 "없음")

Confirmed:
- [이미 규칙에 맞는 항목]
```

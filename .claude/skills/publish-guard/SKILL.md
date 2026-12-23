---
name: publish-guard
description: content-foundry 의 되돌리기 어려운 외부 효과 — 유료 공급사 호출, 비공개 업로드, 공개 — 와 그 앞의 근거·승인 게이트를 점검한다. 승인 해시 결합과 무효화, 근거 판정, 권리, 예산 예약·정산, 결과 불명 처리, 채널 일치, private 기본값을 본다. 승인·예산·공급사·업로드·발행·렌더 결과 변경이나 관련 PR 직전이 트리거다.
---

# Publish Guard

**승인받지 않은 것이 나가거나, 비용·업로드 기록이 실제와 갈라지는** 결함을 찾는다. 코드를 고치지 않고 보고한다.
깊은 검토가 필요하면 `be-workflow-reviewer`(정합성)와 `be-security-reviewer`(토큰·채널)에 위임한다.

## Read First

1. [docs/editorial-review.md](../../../docs/editorial-review.md) — 전 절
2. [docs/media-and-publication.md](../../../docs/media-and-publication.md) — 전 절
3. [docs/architecture.md](../../../docs/architecture.md) §7.7 비용, §11 YouTube (해당 절만)

## 대상 확보

```bash
git diff --name-only origin/main...HEAD -- backend contracts workers
git status --short -- backend contracts workers
```

diff 밖도 본다 — 승인 대상 필드가 바뀌었으면 **해시 계산·무효화·실행 직전 가드가 같은 필드를 쓰는지** 함께 확인한다.
아직 구현되지 않은 단계(P2~P5)의 항목은 "해당 없음" 으로 적고 결함으로 세지 않는다.

## What to Check (위에서부터 심각도 순)

1. **공개 게이트** — CRITICAL
   - 최종 영상 승인과 **공개 승인이 분리**돼 있고, 공개는 관리자 승인으로만 가능한가
   - 실행 직전에 채널·revision·render 해시·제목/설명·권리·AI 공개 표시·일정을 다시 검증하는가
   - 업로드 기본값이 `private` 이고, 설정 누락이 공개로 이어지지 않는가
   - 정정 요청이 예정 공개를 보류시키는가

2. **승인 해시와 무효화** — CRITICAL
   - 승인이 대상 종류·버전·해시·행위자에 묶이는가. "콘텐츠가 승인됨" 같은 불리언이면 결함
   - 대본·제목·썸네일·설명·자막·화면 숫자·에셋·권리·일정이 바뀌면 해당 단계부터 승인이 무효인가
   - 해시 입력의 필드·순서·직렬화가 버전화돼 있는가
   - 승인 이력을 고치지 않고 새 revision 으로 진행하는가

3. **외부 제출 결과 불명** — CRITICAL
   - 타임아웃·응답 유실·lease 만료를 실패로 보고 재제출하지 않고 `NEEDS_RECONCILIATION` 으로 남기는가
   - 업로드는 기존 세션·원격 ID 를 먼저 조회하는가
   - **자동 유료 retry·다른 유료 공급사로의 fallback 이 없는가**

4. **예산** — CRITICAL
   - 예약·원장·요청 기록이 한 트랜잭션에서 커밋된 뒤 외부를 부르는가
   - 여러 pool 을 고정 순서로 잠그고 `available >= max` 를 조건부로 확인하는가
   - 정산이 멱등이고, 결과 불명 동안 예약을 유지하는가. 늦은 비용이 원래 기간에 귀속되는가
   - 잔량이 stale·unknown 이면 차단하는가. 단위가 다른 크레딧을 합산하지 않는가
   - 유료 호출·overage 기본값이 꺼져 있고 cash cap 이 0 인가

5. **근거** — HIGH
   - 사용 주장이 모두 `SUPPORTED` 이고 근거 묶음이 승인돼야 대본·미디어로 넘어가는가
   - `PARTIAL`·`CONTRADICTED`·`STALE`·`INSUFFICIENT` 가 차단되는가
   - 원문 버전·locator 가 실재하는가. 재인용을 독립 출처로 세지 않는가. AI 판정만으로 승인되지 않는가
   - 새 사실이 제목·자막·그래픽으로 들어와도 검증으로 돌아가는가

6. **권리와 산출물** — HIGH
   - mock·비상업·Beta 산출물과 권리 미확인 에셋이 발행 경로에서 막히는가
   - 업로드 파일의 SHA-256 이 승인된 output 해시와 같은가. preview 승인을 최종 승인으로 쓰지 않는가

7. **채널과 비밀정보** — CRITICAL (발견 시)
   - 인증된 원격 채널 ID 와 대상 채널을 업로드 직전에 대조하는가
   - 토큰·업로드 세션 URL·presigned URL 이 로그·응답·이벤트·픽스처에 없는가

8. **실행 환경** — HIGH
   - 테스트·기본 프로필이 fake 공급사만 쓰고, 설정 누락 시 실제 공급사로 넘어가지 않는가

9. **테스트** — 승인 변경 뒤 실행, 해시 불일치, 응답 유실, 동시 예약, 채널 불일치, 공개 승인 없음이 테스트되는가

```bash
# 빠른 탐지
git grep -nEi --untracked "privacyStatus|\"public\"|publishAt" -- backend contracts
git grep -nEi --untracked "paid_api_enabled|paid-api|cash_cap|cash-cap|overage" -- backend deploy
git grep -nEi --untracked "(cost|price|amount|credit)\w*: *(Double|Float)" -- 'backend/**/*.kt'
```

## Output Format

```text
PUBLISH GUARD REPORT
====================

Scope: [files / flows]

Findings:
1. [CRITICAL|HIGH|MEDIUM|LOW] [file:line]
   - 어떤 상황에서 미승인 공개·이중 과금·잘못된 채널 업로드가 생기는가 (구체적 시나리오)
   - expected rule (doc 절)
   - recommended fix

Verified Safe:
- [확인한 안전 경로]

Not Applicable:
- [아직 구현되지 않은 단계]

Untested Paths:
- [테스트가 없는 위험 경로]
```

# 주장과 원문 검토 기록 저장

[#48](https://github.com/shindonggeun/content-foundry/issues/48)의 P2 저장 단계다. [기존 판정 규칙](claim-evidence-validation.md)과 [claim-pack v1](../contracts/claim-pack.schema.json)을 따른다. 판정 결과는 읽는 시점에 계산한다. 저장된 조사 회차를 읽는 것만으로는 대본 작성이나 제작을 승인하지 않는다.

## 호출 경계

- `ClaimPackWriter.save(pack, reviews)`는 내부 호출자가 완성한 조사 회차를 한 트랜잭션에서 추가한다. 호출자는 권한을 확인한 채널로 `ResearchRevision`을 만들고, 제출된 주장과 독립적으로 검토한 위치별 기록을 넘긴다. 제출자가 보낸 `verificationStatus`나 지지·반박 표시로 검토 기록을 만들지 않는다.
- `ClaimPackReader.find(revision)`은 채널, 주제, 회차 번호가 모두 일치할 때만 묶음을 반환한다. 근거가 없는 주장과 반복 인용도 입력 순서대로 복원한다. 다른 범위와 없는 회차는 모두 null이다.
- `EvidenceReviewReader.find(revision, keys)`는 같은 회차에 속하는 검토만 일괄 조회한다. 주장 ID·버전뿐 아니라 문장, 범위, 유형, 원문 버전 ID와 위치가 모두 같아야 한다. 하나의 위치를 여러 번 인용해도 검토는 한 번만 반환한다. 검토가 없는 키는 생략하고 DB 오류는 호출자에게 전달한다.
- `ValidateClaimPack.validate(revision, now)`가 읽은 자료에 만료와 반증 등 기존 판정 규칙을 적용한다. 지지로 제출한 위치에서도 반증이 확인될 수 있다. 조회 시각이 바뀌면 같은 회차도 만료될 수 있다. PostgreSQL의 시각 정밀도에 맞춰 마이크로초 미만은 버린다. 만료를 늦추지 않으며 최대 999나노초 일찍 만료될 수 있다.

## 저장과 일관성

V29의 조사 회차는 `(channel_id, topic_id, research_revision)`으로 구분한다. 주제와 원문 버전은 각각 `topics`, `web_page_versions`의 채널 복합 키로 확인한다. 채널을 넘는 참조가 하나라도 있으면 회차 전체를 롤백한다. 같은 회차를 동시에 제출해도 하나만 확정한다. 재시도할 때는 먼저 기존 회차를 읽어 확인한다. 내용을 바꾸거나 검토를 추가하려면 새 회차를 쓴다.

저장 순서는 묶음, 주장과 인용 위치, 원천 정보와 위치별 검토, 확정 기록이다. `claim_packs`에서 `claim_pack_seals`로 향하는 지연 외래 키가 있어 확정 기록을 빠뜨리면 커밋할 수 없다. 확정할 때는 주장이 하나 이상인지, 같은 주장·원문 버전·위치의 검토가 중복되지 않는지 검사한다. 확정 이후 행을 추가할 수 없고 기존 기록도 수정하거나 삭제할 수 없다. 따라서 두 조회 사이에 새 회차가 생겨도 이전 회차에서 읽은 주장과 검토가 뒤섞이지 않는다. 보관한 채널은 조회만 가능하다.

원문 본문을 복사하거나 주소에 다시 접속하지 않는다. 원문과 위치에 들어 있는 지시문은 데이터로만 취급한다. PostgreSQL로 보낼 수 없는 NUL과 짝 없는 surrogate는 저장 전에 거절한다. V16이 저장한 원문의 주소와 공급사를 기준으로 삼고, 검색 결과·AI 응답·모의 원문으로 주장을 입증할 수 없다. 잘린 부분처럼 실제로 볼 수 없는 위치는 검토자가 확인으로 표시하면 안 된다. 이용 권리와 적용 기한도 검토자가 확인해야 한다.

같은 채널에서 한 원문 버전의 원천 ID는 바뀌지 않는다. 재인용은 검토자가 같은 원천으로 묶고, 주소가 같은 다른 버전은 이미 정한 원천을 이어받는다([ADR-074](decisions.md)). 같은 본문을 다시 읽으면 이전 버전이 재사용될 수 있어 번호만으로 대체 여부를 판단하지 않는다. 회차를 저장할 때 채널이 가장 최근에 성공해 읽은 버전과 견줘 정하고 그 회차에 고정한다.

## 대본 문구와의 연결

대본의 어느 문구가 어느 주장에 기대는지는 content의 `revision_claim_sets`와 `revision_claims`(V34)에 둔다([ADR-076](decisions.md)). 저장하는 서비스는 있지만 **부르는 REST가 아직 없어 운영에서는 묶음이 생기지 않는다.** 묶음이 없는 콘텐츠의 편집, 승인, 작업은 예전과 같다.

- 문구는 제목, 장면의 내레이션, 장면의 자막이다. 한 문구에 주장을 10개까지 잇거나, 사실 주장이 아니라고 `OPINION`, `QUESTION`, `ASSUMPTION`, `ANALOGY`, `DIRECTION` 가운데 하나를 적는다. 아무것도 적지 않은 문구는 미연결이다.
- 묶음은 현재 revision에 다음 번호로 붙이고 연결 전체를 담는다. 번호가 가장 큰 묶음이 지금 연결이며, 연결을 모두 지우는 것도 0건짜리 새 묶음이다. 앞의 묶음은 남는다.
- 묶음 하나가 봉인한 조사 회차 하나를 고정한다. 조사 회차가 없는 주제의 콘텐츠는 묶음을 만들 수 없다. 가장 최근 회차가 아니어도 받는다.
- 연결은 주장이 `SUPPORTED`라는 뜻이 아니다. 판정은 저장하지 않으며 그 회차로 `ValidateClaimPack`이 읽을 때 계산한다.
- `RevisionClaimStore.append`는 `ContentStore.lock`으로 콘텐츠를 잠근 트랜잭션에서 부른다.

`RevisionClaims.replace`가 현재 revision의 연결 전체를 바꾼다([ADR-077](decisions.md)). 권한, 봉인한 회차인지, 주장이 그 회차에 있는지는 부르는 쪽이 같은 트랜잭션에서 먼저 확인한다.

1. 콘텐츠를 잠그고 부르는 쪽이 본 `contents.version`과 revision을 비교한다. 다르면 409 `VERSION_CONFLICT`다. 같은 버전을 본 두 사람 가운데 뒤에 저장한 쪽도 여기서 멈춘다.
2. 저장할 수 없는 연결이면 422다. 위치는 정렬하기 전, 보낸 순서의 `entries/3`이다.
3. 주제, 회차, 연결이 지금 묶음과 같으면 상태와 관계없이 아무것도 쓰지 않는다. 승인도 유지된다. 묶음이 없던 revision에 0건을 저장하면 새 묶음이다.
4. 다음 번호의 묶음을 넣고 `contents.version`을 1 올린다. 상태는 새 revision을 저장할 때와 같은 [표](contracts.md#콘텐츠-상태)를 따라 검수를 요청한 뒤였다면 `SCRIPT_READY`로 돌아가고, 비공개 업로드 이후는 409 `CONTENT_STATE_CONFLICT`다. revision과 장면 ID, 장면 영상은 그대로다. 감사 기록 `REVISION_CLAIMS_SAVED`를 남긴다.

묶음이 있는 revision의 승인 해시는 `approval-script-v2`다. `approval-script-v2`, `revisionId`, revision ID, `contentHash`, 내용 해시, `claimSetNo`, 묶음 번호, `claimLinksHash`, 저장된 `links_hash`를 이 순서로 넣은 `stableHash`다. 그래서 연결을 붙이거나 바꾸거나 비우면 앞의 승인은 무효이고, 앞의 연결로 되돌려도 번호가 달라 다시 검수한다. 그 승인을 적은 `READY` 작업은 수락할 때 `BLOCKED`와 `APPROVAL_STALE`이 된다. 묶음이 없으면 `approval-script-v1` 그대로다. 해시는 묶음까지 담은 `RevisionSummary`로만 계산하고, 묶음은 승인, 현재 revision과 같은 SQL 문장에서 읽는다.

DB는 앱을 거치지 않은 행도 다음 이름으로 거절한다.

| 제약 | 막는 것 |
| --- | --- |
| `revision_claim_sets_content_fk`, `revision_claim_sets_revision_fk` | 다른 채널이나 다른 주제의 조사 회차, 다른 콘텐츠의 revision |
| `revision_claim_sets_research_fk` | 없거나 봉인하지 않은 조사 회차 |
| `revision_claim_sets_on_current`, `revision_claim_sets_in_order` | 지난 revision, 건너뛴 번호. 보관한 채널과 콘텐츠는 V24의 `CF001` |
| `revision_claims_claim_fk`, `revision_claims_scene_fk` | 그 회차에 없는 주장이나 다른 버전, 없는 장면 자리 |
| `revision_claims_set_fk`, `revision_claims_fit_set`, `revision_claims_pkey` | 묶음과 다른 회차, 묶음이 정한 자리 밖의 추가, 커밋한 뒤 이미 찬 자리의 추가 |
| `revision_claims_phrase_claim_key`, `revision_claim_sets_one_answer`, `revision_claim_sets_complete` | 한 문구에 같은 주장 둘, 주장과 '주장 없음'을 함께 적음, 건수가 모자란 묶음 |
| `revision_claim_sets_phrase_limit`, `revision_claim_sets_carried_first` | 한 문구에 주장 11개, 첫 묶음이 아닌데 이어졌다고 적음 |

묶음을 넣는 트리거는 `contents` 행을 `FOR SHARE`로 잠근 뒤 현재 revision을 본다. 편집이 먼저 잠갔으면 끝나기를 기다렸다가 바뀐 값으로 판단하고, 묶음이 먼저면 편집이 기다린다. 부르는 쪽이 콘텐츠를 잠그지 않아도 지난 revision이나 겹친 번호는 남지 않는다. 다만 진 쪽이 409가 아니라 제약 위반이나 교착으로 끝나므로 먼저 잠그는 것이 약속이다.

새 revision으로 잇는 규칙(`carryClaims`)은 같은 종류의 문구가 글자까지 같을 때만 연결을 옮긴다. 앞 revision에서 글자가 같은 문구가 하나뿐이거나 여럿이어도 표시가 모두 같으면 그 표시를 옮긴다. 표시가 다르면 그 글자의 자리가 모두 그대로이고 장면의 다른 문구도 그대로일 때만 제자리의 표시를 옮기고, 아니면 짐작하지 않고 미연결로 둔다. 조사 회차는 바꾸지 않는다.

편집, 장면 하나 교체, 대화의 답변 저장은 모두 `ContentService`의 한 곳을 지난다. 앞 revision에 묶음이 있으면 새 revision을 저장한 트랜잭션에서 이은 결과를 첫 묶음(`CARRIED`)으로 넣는다. 이은 것이 없어도 0건으로 만든다. 만들지 않으면 연결이 있던 대본이 연결을 보지 않는 승인 해시로 돌아가기 때문이다. 잇지 못하면 revision도 저장하지 않는다. 앞에 묶음이 없으면 쿼리도 늘지 않는다.

## 적용과 복구

V28 다음에 `V29__claim_evidence.sql`을 적용한 후 새 애플리케이션을 기동한다. 기존 데이터를 옮기지 않는다. 이전 애플리케이션으로 복구할 때는 추가한 테이블을 유지한다. 원문과 검토 이력을 지우는 롤백은 하지 않는다.

V34는 V33 다음에 적용한다. 새 테이블 둘 말고는 `contents`와 `claim_pack_claims`에 FK가 가리킬 UNIQUE를 하나씩 더할 뿐이다. 각각 기본 키와 회차 안에서 이미 유일한 `claim_id`를 포함하므로 있던 행 때문에 실패할 수 없다. 잠금 하나를 5초 넘게 기다리면 모두 되돌리고 앱이 뜨지 않는다. 그동안 `contents`를 읽는 요청도 기다릴 수 있다. 다시 기동하면 된다. 이전 애플리케이션은 새 테이블을 모르고 그대로 동작한다. 되돌릴 때는 이전 이미지만 배포하고 스키마는 남긴다.

**연결 묶음이 생긴 뒤에는 이전 이미지로 바로 되돌리지 않는다.** 이전 앱은 `approval-script-v1`만 계산한다. 연결을 붙이기 전에 받은 v1 승인을 다시 유효하다고 보아 그 승인을 적은 작업을 실행한다. 연결을 보지 않은 채 승인하고, 편집하면 연결을 잇지 않는다. 다음 순서로 되돌린다.

1. 연결을 저장하는 요청을 먼저 막는다. 막지 않으면 대상을 찾은 뒤에 붙인 연결을 놓친다. 막는 방법은 연결 API를 여는 PR이 정한다. 그다음 대상을 찾는다.

   ```sql
   SELECT DISTINCT c.channel_id, c.id FROM contents c
   JOIN revision_claim_sets s ON s.revision_id = c.current_revision_id
   WHERE c.archived_at IS NULL;
   ```

2. 그 콘텐츠의 끝나지 않은 작업을 취소하고 콘텐츠를 [보관](contracts.md#채널과-콘텐츠-보관-176)한다. 끝나지 않은 작업이 있으면 보관이 거절되고, 보관한 동안에는 이전 앱이 편집, 승인, 작업 생성을 시도해도 DB가 거절한다. 외부 요청이 남은 작업은 `NEEDS_RECONCILIATION`이 되므로 대조를 끝내야 보관할 수 있다.
3. 1번의 조회가 0건인지 다시 확인하고 api와 모든 worker를 함께 되돌린다. 되돌린 동안 이 콘텐츠를 복원하지 않는다.
4. 새 버전을 다시 올린 뒤 복원한다. v1 승인은 다시 무효이고 묶음은 그대로 남아 있다. 보관하지 않은 채 이전 앱에서 편집했다면 그 revision에는 묶음이 없으므로 다시 연결하고 검수한다.

같은 이유로 연결을 저장하는 API는 이 버전이 api와 모든 worker에 배포된 뒤에 연다. 먼저 열면 이전 worker가 무효인 승인으로 작업을 수락한다.

## 후속 작업

조사 회차와 검증 상태의 [조회 API](contracts.md#조사-결과-조회)는 멤버 권한을 확인한다. 대화의 답변에 있는 주장은 [저장 API](contracts.md#답변의-주장을-조사-회차로-저장)가 새 회차로 넣고, 검토자의 입력은 [원문 검토 API](contracts.md#원문-검토-저장)가 다음 회차로 넣는다. 두 경로 모두 같은 주장, 원문 버전, 위치의 검토와 파일 연결을 잇는다. 답변이 이어 쓰는 주장의 반박 근거를 빠뜨리면 자동으로 붙이고, 고치거나 뺀 주장의 반박은 조회 응답의 `omittedRefutations`로 보여 준다. 근거 묶음의 승인이 이 목록을 확인하는 것, 잘못 정한 원천의 정정, 조사 작업의 검색과 원문 수집은 별도 단계다. 대본 연결을 저장하는 API와 문구별 판정 조회도 아직 없다. 승인 전에는 근거 묶음과 조사 회차를 고정하고, 이후 실행 직전에는 원문 교체·권리·만료를 다시 확인해야 한다. 조사 회차와 검토를 저장하는 경로는 공급사, 작업 큐, 승인 및 공개 상태를 변경하지 않는다.

# 확정 에셋의 사용처 조회와 삭제 가능 여부 재검사 (#178)

`AssetRetentionCheck.inspect(actor, channelId, assetId)`는 같은 채널의 `READY` 에셋을 읽는다.
내부 조회는 `IMPORT_ASSET` 권한(EDITOR 이상)을 사용한다. 삭제 접수에는 채널 OWNER가 필요하다.
비회원은 리소스 없음, VIEWER는 권한 부족으로 에셋 조회 전에 거절한다.
타 채널 파일, 누락된 파일 행, PENDING·EXPIRED 행은 모두 리소스 없음으로 처리한다. 저장소의 실물 존재 여부는 검사하지 않는다.

## 결과 해석

- `references`는 파일을 붙잡고 있는 곳이다. 종류와 ID가 같은 항목만 합친다. 조회 실패는 오류로 전파한다.
- `references`가 비어야 `eligibleForDeletion`이 참이다.

## 사용처를 빠뜨리지 않는 방법

- 파일을 붙잡는 표는 `assets`를 가리키는 외래 키를 `NO ACTION`으로 건다. 조회가 빠뜨려도 파일의 행을 지울 때 DB가 거절한다.
- `AssetReferenceCatalogPostgresTest`가 DB 카탈로그의 외래 키를 조회 범위와 비교한다. 새 표가 파일을 가리키는데 조회에 넣지 않았거나, `CASCADE`·`SET NULL`·`DEFERRABLE`로 걸면 실패한다.
- 외래 키 없이 파일을 적는 열은 이름을 `asset_id`나 `asset_ids`로 끝내고, 붙잡지 않는 이유를 같은 시험에 적는다. JSON 안의 파일 ID는 붙잡지 않는다.

## PostgreSQL 조회 범위 (V44 기준)

| 종류 | 확인 경로와 반환 ID |
| --- | --- |
| SCENE_VIDEO | #151의 scene_videos.asset_id에 연결된 장면 ID. 이전 대본과 보관한 콘텐츠도 포함한다. |
| MUSIC, EFFECT | audio_tracks.asset_id로 등록한 트랙 ID |
| RIGHTS_EVIDENCE | audio_track_rights.evidence_asset_id가 가리키는 파일을 증빙으로 쓴 권리 판정 ID. 과거 판정도 포함한다. |
| ASSET_RIGHTS | asset_rights.asset_id(V44)로 이 영상의 권리를 확인한 마지막 기록의 ID. 거둔 뒤에도 포함한다. |
| ASSET_RIGHTS_EVIDENCE | asset_rights.evidence_asset_id가 가리키는 파일을 증빙으로 쓴 영상 권리 기록의 ID. 과거 기록도 포함한다. |
| SOUND_PLAN | 해당 트랙을 sound_plan_items에서 사용한 계획 ID. 반복 재생은 한 계획으로 센다. |
| CLAIM_EVIDENCE | claim_evidence_assets(V31)에서 봉인된 조사 회차의 근거와 파일을 잇는 행 ID |
| NARRATION_LINE | narration_lines.asset_id로 연결된 줄 음성 ID. 줄 음성은 지우지 않고 다음 대본이 다시 쓰므로 지금 쓰는 트랙이 없어도 포함한다. |
| SCENE_ASSET | `scene_assets.asset_id`가 가리키는, 앱이 만든 장면의 그림이나 영상의 ID. 앞 제작의 것도 포함한다. |
| RENDER_OUTPUT | `renders.asset_id`가 가리키는 완성본의 ID |
| ACTIVE_RENDER | 아직 끝나지 않은 같은 채널의 최종 렌더 작업 ID |
| RENDER_INPUT_UNVERIFIED | 업로드 뒤 이 채널에서 저장한 완성본의 ID. 과거 입력의 파일 목록을 확인할 수 없으면 삭제를 보류한다. |
| APPROVED_MEDIA_UNVERIFIED | 업로드 뒤 같은 채널에서 렌더·최종 검토·발행 단계에 들어간 콘텐츠 ID. 독립적인 파일 목록이 없으면 삭제를 보류한다. |
| SCRIPT_APPROVAL_CONTEXT | 연결된 장면이나 소리 계획과 같은 revision의 SCRIPT 승인(APPROVE) ID |
| APPROVED_CONTENT_CONTEXT, PUBLISHED_CONTENT_CONTEXT | 연결된 revision이 현재 대본인 경우 APPROVED 또는 PUBLISHED 상태의 콘텐츠 ID |

승인과 공개 상태는 참고 정보다. 대본 승인 시점의 파일 목록, 교체·해제된 장면 연결, 실제 공개본의 구성은 이 관계만으로 복원할 수 없다.
`contracts/timeline.schema.json`의 에셋 ID는 타임라인 내부 식별자다. DB 파일 UUID로 간주하거나 해시로 역추정하지 않는다.
주장 근거는 사람이 파일을 명시해 연결한 것만 보인다. 연결하지 않고 근거로 쓴 파일은 사용처로 잡히지 않는다.

## 트랜잭션에서 재검사하기

`inspect`의 결과는 조회 시점의 정보다. 후속 작업의 근거로 재사용하지 않는다.

1. 호출자가 PostgreSQL의 쓰기 가능한 `READ COMMITTED` 트랜잭션 안에서 `AssetRetentionCheck.recheck(actor, channelId, assetId)`를 호출한다.
   트랜잭션이 없거나 스냅샷이 고정되는 격리 수준이면 중단한다.
2. 권한을 확인하고 같은 채널의 `READY` 에셋 행을 `FOR UPDATE`로 잠근다. 장면 영상·오디오 트랙·권리 증빙·줄 음성의 외래 키 검사가 얻는 `KEY SHARE`, 주장 근거의 연결이 얻는 `SHARE`, 영상의 권리 기록이 얻는 `NO KEY UPDATE`와 충돌하는 잠금이다.
3. 먼저 연결한 트랜잭션이 끝날 때까지 기다린 경우도 포함해 권한과 사용처를 별도 SQL로 다시 읽는다. 잠금 SQL과 조회를 합치면 대기 중 커밋된 참조를 놓칠 수 있다.
4. 호출자 트랜잭션이 끝나면 대기하던 연결이 진행된다. 그 트랜잭션이 파일의 행을 지웠으면 장면 연결과 영상의 권리 기록은 404, 음악·효과음 등록과 권리 증빙은 422로 거절되고 아무것도 남지 않는다. 연결하는 쪽이 파일을 잠그고 읽기 때문이다.

## 삭제 접수와 저장소 정리

`DELETE /api/v1/assets/{assetId}`는 채널 OWNER의 확정된 수동 업로드를 처리한다. 같은 트랜잭션에서 사용처를 확인하고 `assets` 행을 제거한 뒤 `asset_deletions`과 `ASSET_DELETED` 감사 기록을 남긴다. 파일 목록, 직접 조회와 용량 집계는 커밋 직후 바뀐다. 확정본을 가리키는 외래 키는 삭제를 막는다.

API 예약 작업은 업로드 만료와 유예가 지난 기록에서 임시 파일과 최종 파일을 지운다. 성공 시 정리 시각을 저장하고, 실패 항목은 10분 뒤로 미룬다. 다른 실행이 이미 해당 키를 지웠어도 성공으로 처리한다. 수동 업로드의 키는 접수마다 새로 만들고 생성형 작업의 재사용 키는 이 API로 지우지 않는다.

`STORAGE_FINAL_DELETE_ENABLED`의 기본값은 false다. 운영에서 켜기 전에 앱 DB 역할의 `assets` DELETE와 `asset_deletions` SELECT·INSERT·UPDATE, 앱 저장소 계정의 기존 `uploads/*` 및 해당 버킷 `channels/*/assets/*/original.*` 삭제 권한을 확인한다. V38은 기존 에셋을 수정하지 않는다. 기능을 끄면 새 삭제 접수와 저장소 정리를 중지하고, 이미 기록된 정리는 설정을 다시 켜면 이어진다.

## 검증

`backend`에서 Docker 실행 후 다음 명령으로 가짜 조회 포트와 임시 PostgreSQL을 검증한다.

```sh
./gradlew :apps:api:test --tests '*AssetRetention*' --tests '*AssetReferenceCatalog*' --tests '*AssetDeletion*' --tests '*ArchitectureTest'
```

승인·공개 보존 테스트는 대본 승인을 생성하고 콘텐츠 상태를 시험 데이터로 설정한 뒤 조회 전후의 행을 비교한다. 실제 렌더나 공개는 수행하지 않는다.

동시성 테스트는 두 DB 연결에서 장면 참조를 먼저 추가한 경우와 재검사가 먼저 잠근 경우를 각각 재현한다.
`pg_blocking_pids`로 실제 대기를 확인한 뒤 먼저 시작한 트랜잭션을 커밋하고 두 장면의 참조가 보이는지 확인한다.

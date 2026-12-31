# 확정 에셋의 사용처 조회와 삭제 가능 여부 재검사 (#178)

`AssetRetentionCheck.inspect(actor, channelId, assetId)`는 같은 채널의 `READY` 에셋을 읽는다.
별도 삭제 권한이 정의되기 전까지 내부 조회에 기존 `IMPORT_ASSET` 권한(EDITOR 이상)을 적용한다.
비회원은 리소스 없음, VIEWER는 권한 부족으로 에셋 조회 전에 거절한다.
타 채널 파일, 누락된 파일 행, PENDING·EXPIRED 행은 모두 리소스 없음으로 처리한다. 저장소의 실물 존재 여부는 검사하지 않는다.

## 결과 해석

- `REFERENCED`는 아래 사용처가 하나 이상 있다는 뜻이다. 종류와 ID가 같은 항목만 합친다.
- `UNVERIFIED`는 조회 범위 안에서 연결을 찾지 못했다는 뜻이다. 조회 실패는 오류로 전파한다.
- 두 결과 모두 삭제를 허용하지 않는다. `unverified`에는 근거 자료, 렌더, 최종 승인, 공개 결과와의 미확인 연결이 항상 남는다.

## PostgreSQL 조회 범위 (V32 기준)

| 종류 | 확인 경로와 반환 ID |
| --- | --- |
| SCENE_VIDEO | #151의 scene_videos.asset_id에 연결된 장면 ID. 이전 대본과 보관한 콘텐츠도 포함한다. |
| MUSIC, EFFECT | audio_tracks.asset_id로 등록한 트랙 ID |
| RIGHTS_EVIDENCE | audio_track_rights.evidence_asset_id가 가리키는 파일을 증빙으로 쓴 권리 판정 ID. 과거 판정도 포함한다. |
| SOUND_PLAN | 해당 트랙을 sound_plan_items에서 사용한 계획 ID. 반복 재생은 한 계획으로 센다. |
| CLAIM_EVIDENCE | claim_evidence_assets(V31)에서 봉인된 조사 회차의 근거와 파일을 잇는 행 ID |
| NARRATION_LINE | narration_lines.asset_id로 연결된 줄 음성 ID. 줄 음성은 지우지 않고 다음 대본이 다시 쓰므로 지금 쓰는 트랙이 없어도 포함한다. |
| SCRIPT_APPROVAL_CONTEXT | 연결된 장면이나 소리 계획과 같은 revision의 SCRIPT 승인(APPROVE) ID |
| APPROVED_CONTENT_CONTEXT, PUBLISHED_CONTENT_CONTEXT | 연결된 revision이 현재 대본인 경우 APPROVED 또는 PUBLISHED 상태의 콘텐츠 ID |

승인과 공개 상태는 참고 정보다. 대본 승인 시점의 파일 목록, 교체·해제된 장면 연결, 실제 공개본의 구성은 이 관계만으로 복원할 수 없다.
`contracts/timeline.schema.json`의 에셋 ID는 타임라인 내부 식별자다. DB 파일 UUID로 간주하거나 해시로 역추정하지 않는다.
주장 근거는 사람이 파일을 명시해 연결한 것만 보인다. 연결 없이 근거로 쓴 파일은 알 수 없어 `unverified`에 근거 자료를 계속 남긴다.

## 트랜잭션에서 재검사하기

`eligibleForDeletion`은 확인된 사용처와 미확인 항목이 모두 비어야 참이다. 현재는 네 가지 미확인 항목이 항상 남아 거짓이다.
`inspect`의 결과는 조회 시점의 정보다. 후속 작업의 근거로 재사용하지 않는다.

1. 호출자가 PostgreSQL의 쓰기 가능한 `READ COMMITTED` 트랜잭션 안에서 `AssetRetentionCheck.recheck(actor, channelId, assetId)`를 호출한다.
   트랜잭션이 없거나 스냅샷이 고정되는 격리 수준이면 중단한다.
2. 권한을 확인하고 같은 채널의 `READY` 에셋 행을 `FOR UPDATE`로 잠근다. 장면 영상·오디오 트랙·권리 증빙·줄 음성의 외래 키 검사가 얻는 `KEY SHARE`, 주장 근거의 연결이 얻는 `SHARE`와 충돌하는 잠금이다.
3. 먼저 연결한 트랜잭션이 끝날 때까지 기다린 경우도 포함해 권한과 사용처를 별도 SQL로 다시 읽는다. 잠금 SQL과 조회를 합치면 대기 중 커밋된 참조를 놓칠 수 있다.
4. 호출자 트랜잭션이 끝나면 대기하던 연결이 진행될 수 있다. 잠금은 이후의 연결을 영구 차단하지 않는다.

향후 삭제를 구현하려면 미확인 항목을 판별할 영속 계약과 삭제 상태를 검사하는 연결 경로가 필요하다.
재검사와 삭제 상태 기록도 같은 트랜잭션에 두어야 한다. 이 단계에는 DELETE API, 스키마 변경, 용량 조정, 오브젝트 제거가 없다.

## 검증

`backend`에서 Docker 실행 후 다음 명령으로 가짜 조회 포트와 임시 PostgreSQL을 검증한다.

```sh
./gradlew :apps:api:test --tests '*AssetRetention*' --tests '*ArchitectureTest'
```

승인·공개 보존 테스트는 대본 승인을 생성하고 콘텐츠 상태를 시험 데이터로 설정한 뒤 조회 전후의 행을 비교한다. 실제 렌더나 공개는 수행하지 않는다.

동시성 테스트는 두 DB 연결에서 장면 참조를 먼저 추가한 경우와 재검사가 먼저 잠근 경우를 각각 재현한다.
`pg_blocking_pids`로 실제 대기를 확인한 뒤 먼저 시작한 트랜잭션을 커밋하고 두 장면의 참조가 보이는지 확인한다.

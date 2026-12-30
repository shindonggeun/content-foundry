# 확정 에셋의 사용처 조회 (#178)

`AssetRetentionCheck.inspect(actor, channelId, assetId)`는 같은 채널의 `READY` 에셋을 읽는다.
별도 삭제 권한이 정의되기 전까지 내부 조회에 기존 `IMPORT_ASSET` 권한(EDITOR 이상)을 적용한다.
비회원은 리소스 없음, VIEWER는 권한 부족으로 에셋 조회 전에 거절한다.
타 채널 파일, 누락된 파일 행, PENDING·EXPIRED 행은 모두 리소스 없음으로 처리한다. 저장소의 실물 존재 여부는 검사하지 않는다.

## 결과 해석

- `REFERENCED`는 아래 사용처가 하나 이상 있다는 뜻이다. 종류와 ID가 같은 항목만 합친다.
- `UNVERIFIED`는 조회 범위 안에서 연결을 찾지 못했다는 뜻이다. 조회 실패는 오류로 전파한다.
- 두 결과 모두 삭제를 허용하지 않는다. `unverified`에는 근거 자료, 렌더, 최종 승인, 공개 결과와의 미확인 연결이 항상 남는다.

## PostgreSQL 조회 범위 (V27 기준)

| 종류 | 확인 경로와 반환 ID |
| --- | --- |
| SCENE_VIDEO | #151의 scene_videos.asset_id에 연결된 장면 ID. 이전 대본과 보관한 콘텐츠도 포함한다. |
| MUSIC, EFFECT | audio_tracks.asset_id로 등록한 트랙 ID |
| RIGHTS_EVIDENCE | audio_track_rights.evidence_asset_id가 가리키는 파일을 증빙으로 쓴 권리 판정 ID. 과거 판정도 포함한다. |
| SOUND_PLAN | 해당 트랙을 sound_plan_items에서 사용한 계획 ID. 반복 재생은 한 계획으로 센다. |
| SCRIPT_APPROVAL_CONTEXT | 연결된 장면이나 소리 계획과 같은 revision의 SCRIPT 승인(APPROVE) ID |
| APPROVED_CONTENT_CONTEXT, PUBLISHED_CONTENT_CONTEXT | 연결된 revision이 현재 대본인 경우 APPROVED 또는 PUBLISHED 상태의 콘텐츠 ID |

승인과 공개 상태는 참고 정보다. 대본 승인 시점의 파일 목록, 교체·해제된 장면 연결, 실제 공개본의 구성은 이 관계만으로 복원할 수 없다.
`contracts/timeline.schema.json`의 에셋 ID는 타임라인 내부 식별자다. DB 파일 UUID로 간주하거나 해시로 역추정하지 않는다.
오디오 권리 증빙과 별개인 주장 근거도 파일 연결을 확인할 수 없다.

읽기 전용 트랜잭션의 스냅샷은 후속 연결을 차단하지 않는다. 삭제 구현 전에는 미확인 사용처를 식별할 영속 계약을 마련하고,
연결 요청과 삭제 요청을 동기화한 뒤 같은 트랜잭션에서 재검사해야 한다. 이 단계에는 DELETE API, DB 변경, 용량 조정, 오브젝트 제거가 없다.

## 검증

`backend`에서 Docker 실행 후 다음 명령으로 가짜 조회 포트와 임시 PostgreSQL을 검증한다.

```sh
./gradlew :apps:api:test --tests '*AssetRetention*' --tests '*ArchitectureTest'
```

승인·공개 보존 테스트는 대본 승인을 생성하고 콘텐츠 상태를 시험 데이터로 설정한 뒤 조회 전후의 행을 비교한다. 실제 렌더나 공개는 수행하지 않는다.

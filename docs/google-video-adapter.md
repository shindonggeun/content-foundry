# Google 장면 영상 어댑터의 가짜 서버 검증

#50의 첫 단계는 이미지 한 장을 입력으로 받는 Gemini 영상 요청과 상태 조회다.
`GoogleVideoAdapter`에는 Spring 등록, 운영 전송 구현, 키, 계정, 가격 설정이 없다.
`VideoTransport`의 유일한 구현은 테스트의 `FakeVideoServer`다. 임시 루프백 포트만 쓰며 프록시와 리디렉션을 끈다.

## 입력과 접수

[Gemini Omni 영상 생성](https://aistudio.google.com/docs/omni)과
[백그라운드 실행](https://aistudio.google.com/docs/background-execution)의 REST 예를 기준으로 삼았다.
모델명 `gemini-omni-1.2-flash`는 이 시험 계약에만 쓰며 계정별 지원 여부는 확인하지 않았다.

- `VideoSubmission`은 비어 있지 않은 PNG 또는 JPEG 입력 바이트와 해당 MIME 선언, 프롬프트, 9:16, 720p, 3~15초를 받는다. 길이는 밀리초로 받아 정수 초만 허용한다. 3.5초를 4초로 바꾸지 않는다. 이 단계에서 이미지 디코딩이나 실제 영상 규격을 검사하지 않는다.
- 이미지와 텍스트를 순서대로 넣는다. 한 장의 참조 이미지가 실제 첫 프레임과 일치하는지는 생성물 검증 대상이다. `response_format`은 video, uri, 지정한 비율과 해상도, 초 단위 길이를 담는다. 비동기 조회를 위해 `background`와 `store`를 켠 요청을 가짜 서버로만 보낸다.
- 입력 생성 시 요청 본문을 고정하고 버전과 본문 해시로 입력 해시를 만든다. 요청 키는 내부 대조용이다. 제출은 트랜잭션 밖에서 준비 객체당 한 번만 허용한다. 영속적인 중복 방지는 후속 작업이다.

## 상태와 후속 행동

| 관찰 | 어댑터 결과 | 다음 행동 |
| --- | --- | --- |
| POST /v1beta/interactions 성공과 안전한 ID | Submission | 요청 키, 입력 해시와 ID를 보존한다 |
| 명시적 제출 거절 400, 401, 403, 422, 429 | ProviderRejectedException | 자동 재제출하지 않는다 |
| 응답 유실, 5xx, ID 누락·형식 오류 | ProviderResponseLostException | 예약을 유지하고 대조한다. 다른 공급사로 바꾸지 않는다 |
| GET /v1beta/interactions/{id}에서 in_progress | Generating · ACCEPTED | 같은 ID로 나중에 조회한다 |
| failed 또는 cancelled | Failed · FAILED | 정책, 한도, 취소, 기타 생성 실패를 구분한다. 자동 프롬프트 변경은 없다 |
| completed와 파일 참조 | Processing · ACCEPTED | 모델 출력의 영상 또는 output_video에서 얻은 files/{id}만 조회한다 |
| GET /v1beta/files/{id}에서 PROCESSING | Processing · ACCEPTED | 같은 파일을 나중에 조회한다 |
| ACTIVE이며 MIME이 video/mp4 | Ready · SUCCEEDED | 파일이 준비됐다. 내용 검증, 저장과 장면 연결은 아직 하지 않는다 |
| FAILED 또는 ACTIVE에서 다른 MIME | Failed · FAILED | 파일을 사용하지 않는다 |
| interaction 조회 404 | UnknownProviderRequestException | 미제출의 증거로 쓰지 않는다 |
| 조회 장애, 식별자 불일치, 미지 상태나 잘못된 파일 참조 | ProviderUnavailableException | 조회만 다시 시도할 수 있다 |

응답 본문이나 URL을 예외에 넣지 않는다. 파일 이름은 상대 참조만 허용한다.
가짜 서버의 정책 오류 코드와 응답 예시는 실제 과금 여부를 판단하는 근거가 아니다.

## 검증과 연결 조건

```sh
cd backend
./gradlew :apps:api:test --tests '*GoogleVideoAdapterTest' --tests '*ArchitectureTest'
```

테스트는 합성 PNG로 요청을 확인한다. 새 어댑터에 접수 ID를 넘긴 뒤 파일이 준비될 때까지 POST가 한 번인지 검사한다. 실제 워커 재시작과 청구 내역은 검증하지 않는다.

이 어댑터는 아직 공통 `ProviderPort`를 구현하지 않는다. 포트의 영상 입력(`VideoInput`)은 가짜 공급사만 받는다. 이 어댑터는 별도 입력을 쓰고 기존 Submission, ProviderRequestRef, ProviderStatus와 예외를 재사용한다. 다음 조건을 갖춘 뒤 공통 포트 연결을 검토한다.

1. #46의 승인된 계획에 모델, 단가, 장면 입력, 채널과 revision을 묶는다. 만료·잔액 불명·상한 초과 시 중단한다. Google 크레딧 예약, 요청 키와 제출 상태를 먼저 영속화한다. 재기동 시 접수 ID로만 조회하고 결과 불명은 NEEDS_RECONCILIATION으로 남긴다. 실패 과금과 원래 기간 정산 규칙을 확인한다.
2. #42와 함께 파일 보관 기한, 다운로드 경계, 실제 길이·비율·포맷 검증과 MinIO 저장을 구현한다. 렌더에서 공급사 음성은 기본 제외한다. 시험 파일은 발행에 사용하지 않는다.
3. 운영자 승인 전에는 실제 전송, 계정 연결, 유료 호출과 설정 활성화를 하지 않는다. 요청 보존 정책과 입력 이미지 권리도 먼저 확인한다.

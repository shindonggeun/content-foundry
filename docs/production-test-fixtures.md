# 로컬 제작 초안과 영상 미리보기 시험 (#78)

기본 명령은 임시 계정으로 소재를 고르고 두 장면짜리 대본을 저장한다. 실행이 끝나면 데이터를 지운다.
기본 명령의 확인 범위는 첫 대본 revision과 출처까지다. 승인, 영상 제작, 업로드, 예약 공개는 실행하지 않는다.

## 초안 시험 준비

Linux의 로컬 Docker 소켓(`/var/run/docker.sock`), Python 3.10 이상, JDK 21, Node.js 24.15 이상 또는 26을 준비한다.
저장소 루트에서 아래 명령으로 도구와 의존성을 준비한다. 처음에는 패키지와 이미지 다운로드에 네트워크가 필요하다.

```sh
docker pull postgres:17.9-alpine
(cd backend && ./gradlew :apps:api:bootJar)
npm --prefix frontend ci
```

## 초안 시험 실행

```sh
python3 scripts/fixtures/production.py
```

API 코드를 바꾼 뒤에는 먼저 bootJar를 다시 만든다. 시험은 로컬 이미지와 설치된 Playwright의 HTTP 클라이언트를 사용한다.
브라우저 설치, 화면 빌드, 실제 계정, 외부 공급사 키는 필요 없다. 일반 화면 E2E에서는 전용 포트가 없으면 이 시험을 건너뛴다.

1. 실행기가 임의의 비밀번호로 PostgreSQL 컨테이너 하나와 개발용 관리자 한 명을 만든다. DB와 API는 루프백의 임의 포트를 쓴다. API는 임시 디렉터리에서 실행하고 기존 환경의 DB 주소, 계정, 공급사 설정을 넘기지 않는다.
2. `frontend/e2e/fixtures/production.ts`가 기존 로그인 설정과 `newSlug`를 사용한다. 채널을 등록하고 직접 입력한 후보를 선택해 주제와 콘텐츠를 만든다.
3. 콘텐츠에 연결한 대화에서 가짜 글 공급사에 검색을 요청한다. 검색과 원문 읽기 기록에 `FAKE`가 남고 원문 버전이 생겼는지 검사한다. 가짜 원문은 실제 사실 확인 자료로 쓸 수 없다.
4. 가짜 답변은 대본 형식이 아니므로 이 시험을 위해 작성한 [합성 대본](../scripts/fixtures/draft.json)을 별도로 가져온다. `OTHER` 출처와 장면 순서를 다시 읽고, 같은 멱등 키로 저장을 반복해 같은 revision을 받는지 검사한다.
5. 성공하면 Playwright가 `1 passed`를 출력한다. 실패 시 종료 코드는 0이 아니다. 정상 종료와 예외 처리 시 API와 전용 컨테이너를 종료하고 임시 로그와 시험 결과를 지운다. 다른 컨테이너는 정리하지 않는다.

## 오프라인 영상 미리보기

초안 시험과 독립적으로 같은 [합성 대본](../scripts/fixtures/draft.json)을 읽는다. Docker, API, 계정, 저장된 revision은 사용하지 않는다.
로컬에 Python 3.10 이상, Node.js 22.18 이상, 잠금 파일에 맞는 `workers/render/node_modules`, Chromium, FFmpeg와 FFprobe가 있어야 한다.
Chromium은 PATH에서 `chromium`을 찾는다. 다른 위치라면 실행 전에 `REMOTION_BROWSER_EXECUTABLE`에 절대 경로를 지정한다. 실행기가 브라우저나 자료를 내려받지 않는다.

저장소 루트에서 같은 명령을 두 번 실행해 각각의 결과를 비교할 수 있다.

```sh
python3 scripts/fixtures/production.py --render-preview workers/render/out/fixtures
python3 scripts/fixtures/production.py --render-preview workers/render/out/fixtures
python3 -B -m unittest discover -s scripts/fixtures -p test_render_preview.py
```

각 실행은 지정한 폴더 아래에 새 `preview-*` 폴더를 만들고 `report.json` 경로를 출력한다. 이전 결과를 덮어쓰지 않는다.
성공하면 종료 코드 0과 `status: passed`가 남는다. 같은 폴더의 파일로 다음을 확인한다.

- `preview.mp4`를 재생한다. 렌더 스파이크의 합성 도형과 한글 자막이 5초에 원과 ‘파란 종이배’에서 사각형과 ‘다리 아래로’로 바뀐다. 그림은 장면 구분용이다. 두 장면의 가짜 음성은 각각 5초와 6초의 무음 WAV다.
- `ffprobe.json`은 실제 측정값이다. H.264 yuv420p 1080×1920, 평균 30fps, 330프레임과 AAC 48kHz가 각각 한 트랙이어야 한다. 영상·오디오·파일 길이는 대본 합계 11초에서 각각 ±50ms까지 허용한다. FFmpeg로 두 트랙을 끝까지 디코딩하고 PCM 길이가 같은 허용 범위를 벗어나거나 0이 아닌 표본이 있으면 실패한다.
- 실패하면 종료 코드 1과 함께 `report.json`에 단계(`stage`), MP4 예정 경로(`output`), 원인(`error`)이 남는다. 예를 들어 `REMOTION_BROWSER_EXECUTABLE=/missing/chromium`을 앞에 붙이면 준비 단계 실패를 확인할 수 있다. 출력 폴더에 쓸 수 없는 경우에는 표준 오류를 확인한다.

타임라인 스키마와 입력 해시 검사, 장면 렌더러를 재사용한다. 모든 합성 자산은 `NOT_PUBLISHABLE`이다. 전체 무음을 거부하는 발행용 품질 검사는 변경하지 않는다. 이 시험은 승인이나 공개 가능 여부를 판정하지 않는다.

## 후속 연결 조건

- #53이 제공하는 승인된 revision 기반 제작 경로에 `prepareProduction` 결과의 채널·콘텐츠·revision ID와 해시를 같은 실행 안에서 전달한다. 승인 전후 대본 변경 차단, 가짜 미디어 생성, 워커 재시작과 중복 방지를 검증한다.
- #55의 확인 화면에서 승인을 진행하고 #54의 가짜 공개 어댑터로만 예약 결과를 확인한다. 이때 임시 Kafka와 MinIO, 워커, 웹을 CI 안에 추가한다.
- 승인된 대본부터 MP4와 예약 결과까지 연속 10회 실행, 중복 제작·공개와 잔여 작업 검사, 실패 자료 수집은 전체 흐름을 연결한 뒤 별도로 검증한다.

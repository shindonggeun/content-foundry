# 로컬 제작 흐름 시험 (#78)

기본 명령은 임시 계정으로 소재를 고르고 두 장면짜리 대본을 저장한다. 실행이 끝나면 데이터를 지운다.
기본 명령의 확인 범위는 첫 대본 revision과 출처까지다. 1차 확인부터 완성본까지는 [전체 흐름 시험](#1차-확인부터-완성본까지)이 이어서 확인한다. 업로드와 예약 공개는 실행하지 않는다.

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

## 1차 확인부터 완성본까지

API, orchestrator, worker를 실제 프로세스로 따로 띄우고, 1차 확인을 접수해 완성본 MP4가 저장될 때까지 확인한다([P3-62](verification-plan.md)).
PostgreSQL, Kafka, MinIO는 이 실행만 쓰는 임시 컨테이너다. 공유 서버에 접속하지 않고 외부 공급사를 부르지 않는다. 렌더는 실제 `workers/render`가 한다.

Linux의 로컬 Docker 소켓, Python 3.10 이상, JDK 21, Node.js 22.18 이상, FFmpeg와 FFprobe, Chromium을 준비한다. `/var/tmp`에 4GiB 이상 비어 있어야 한다.
Chromium은 영상 미리보기와 같은 방법으로 찾는다. 저장소 루트에서 아래 명령을 한 번 실행한다.

```sh
docker pull postgres:17.9-alpine
docker pull apache/kafka:4.3.1
docker pull bitnamilegacy/minio@sha256:6dabb4a2088c9a79908de3bc05f4586c23ad2182c8908e7e3acbf61c1467fb20
(cd backend && ./gradlew :apps:api:bootJar)
npm --prefix workers/render ci
```

`--repeat`은 되풀이할 횟수이고 적지 않으면 한 번이다. 프로세스와 컨테이너는 한 번만 띄우고 되풀이할 때마다 새 채널을 쓴다. 한 번에 약 4분 걸린다.

```sh
python3 scripts/fixtures/production.py --produce workers/render/out/fixtures --repeat 10
python3 -B -m unittest discover -s scripts/fixtures
```

콘텐츠는 화면이 쓰는 API로만 만든다. 근거 묶음에는 출처가 없어도 승인할 수 있는 의견 하나를 담는다. 가짜 원문은 사실의 근거로 저장되지 않기 때문이다. 장면에는 말소리를 흉내 낸 합성음이 든 9:16 영상을 올려 연결한다.
되풀이할 때마다 아래를 차례로 확인하고, 다르면 그 자리에서 멈춘다.

| 확인 | 하는 일 | 맞아야 하는 것 |
| --- | --- | --- |
| `once` | 같은 키로 동시에 두 번, 진행 중과 완성한 뒤 새 키로 다시 접수한다 | 제작, 작업, 완성본이 하나씩이고 모든 응답이 같은 제작을 가리킨다 |
| `restart` | 렌더하는 worker를 SIGKILL로 끝내고 lease가 끝나기를 기다리지 않고 새 worker를 띄운다 | 첫 시도는 `LEASE_EXPIRED`, 두 번째가 `SUCCEEDED`이고 완성본은 하나다. 죽은 worker의 실행기, Chromium, FFmpeg는 30초 안에 끝난다 |
| `restart` | worker가 없는 동안 다른 제작을 접수하고 대본을 고친다 | 앞의 접수를 다시 보내면 409 `CONTENT_STATE_CONFLICT`다. 작업은 실행되지 않고 `BLOCKED` `APPROVAL_STALE`이 되며 완성본이 없다 |
| `replaced` | 렌더하는 동안 장면 영상을 바꾼다 | 앞의 접수를 다시 보내면 409 `APPROVAL_STALE`이다. 작업은 `FAILED` `PRODUCTION_SUPERSEDED`로 끝나고 완성본이 없다 |
| `settled` | 남은 것을 세고, 작업마다 오간 명령과 결과 이벤트를 대조한다 | 끝나지 않은 시도, 보내지 않은 이벤트, Kafka에서 읽지 않은 레코드와 DLT로 옮긴 레코드, 렌더의 프로세스와 폴더, 제작 정지가 없다. 작업은 접수한 넷뿐이고 명령과 결과는 정해진 수만큼 한 번씩 수락됐다. 기록된 완성본 파일은 둘이다 |

- 완성본은 API로 내려받아 SHA-256을 대조한다. 형식과 길이는 영상 미리보기와 같은 기준으로 보고, 두 트랙을 끝까지 디코딩해 장면마다 말소리가 있는지 확인한다. 자막의 문구와 말의 시각은 이 시험이 보지 않는다. [P3-33](verification-plan.md)이 확인한다.
- 강제로 끝낸 작업의 렌더 폴더는 남는 것이 맞다. 다른 worker가 쓰는 폴더일 수 있어, 24시간이 지난 뒤에 뜨는 worker가 지운다. 그 폴더만 세지 않는다.
- `BLOCKED`인 작업은 저절로 다시 실행되지 않지만, 사람이 취소하거나 다시 접수할 때까지 목록에 남는다. 렌더 중에 영상을 바꾼 제작의 MP4는 저장소에 올라간 뒤 기록이 거절될 수 있어, 기록 없는 파일로 남는다. 둘 다 정해진 동작이다.
- 일시 장애로 제품이 다시 시도해 성공해도 이 시험은 실패한다. 시도 수가 늘면 중복 실행과 구분할 수 없기 때문이다. `error`에 시도마다의 오류 코드가 나온다.
- 실행마다 `flow-*` 폴더를 새로 만들고 `report.json` 경로를 출력한다. 성공하면 종료 코드 0과 `status: passed`이고 완성본 MP4가 함께 남는다. 실패하면 종료 코드 1이다. 멈춘 단계(`stage`)와 원인(`error`) 외에 작업·시도·이벤트의 상태(`state.json`), consumer group의 위치(`kafka-groups.txt`), 세 프로세스의 로그가 같은 폴더에 남는다. 비밀번호, 저장소 키, 세션 값은 `[가림]`으로 바꾼다.
- 끝나거나 `Ctrl+C`로 멈추면 상태를 모은 뒤 이 실행이 띄운 프로세스와 컨테이너, 임시 폴더만 지운다. 수십 초 걸리고 그동안의 `Ctrl+C`는 받지 않는다. 실행기를 SIGKILL로 끝내면 치우지 못한다. 이때는 이름이 `content-foundry-fixture-`로 시작하는 컨테이너와 `/var/tmp/cf-*` 폴더, 남은 프로세스를 직접 정리한다.

## 후속 연결 조건

- 앱이 음성과 장면을 만드는 흐름은 #415가 들어온 뒤 같은 명령에 더한다.
- #55의 확인 화면에서 승인을 진행하고 #54의 가짜 공개 어댑터로만 예약 결과를 확인한다. 이때 웹과 Playwright를 더한다.
- 지금은 CI에서 돌지 않는다. 넣을 때는 `backend-ci`의 시험과 나눠 따로 돌린다.

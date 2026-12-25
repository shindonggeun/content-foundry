# Content Foundry

검증한 출처와 주장에 기반해 콘텐츠를 제작하고, 사람의 검수를 거쳐 발행하는 파이프라인입니다. P0(로컬 기반과 계약)를 마치고 P1을 구현하고 있습니다. 지금 API는 상태 확인, 로그인, 채널 등록과 목록, 주제 발굴 접수와 작업 조회까지 동작합니다. 접수한 작업은 DB에 `READY`로 남고, 실제 실행은 이어서 추가합니다.

## 준비물

| 도구 | 버전 | 용도 |
| --- | --- | --- |
| JDK | 21 | 백엔드. Gradle은 저장소의 wrapper를 사용 |
| Node.js | 22.18 이상(CI는 26) | 한글 자막 렌더 |
| Docker | 선택 | PostgreSQL, Kafka 테스트. 없으면 건너뛰고 CI에서 실행 |

PostgreSQL, Kafka, MinIO의 설치와 설정은 별도 Infra 레포에서 관리합니다. 테스트와 렌더는 계정이나 비밀번호 없이 실행할 수 있습니다.

## 실행

저장소 루트에서 실행합니다. 전체 테스트와 렌더 명령은 처음 한 번 `npm --prefix workers/render ci`가 필요합니다.

| 목적 | `make`가 있을 때 | Windows PowerShell |
| --- | --- | --- |
| 전체 테스트 | `make test` | `.\backend\gradlew.bat -p backend test`<br>`npm --prefix workers/render run typecheck`<br>`npm --prefix workers/render test` |
| 한글 자막 5초 영상과 45초 장면 합성 영상 | `make render-spike` | `npm --prefix workers/render run render-spike` |
| 45초 장면 합성 영상만 | `make render-scenes` | `npm --prefix workers/render run render-scenes` |
| API 실행 | `make dev` | `.\backend\gradlew.bat -p backend :apps:api:bootRun` |

- 영상, 캡처, 결과 기록은 `workers/render/out/`에 만들어집니다. 렌더용 Chromium은 처음 실행할 때 내려받습니다.
- API를 실행하려면 `backend/.env.example`을 `backend/.env`로 복사하고 이 프로젝트 전용 DB의 접속 정보를 채웁니다. 시작할 때 DB migration이 적용됩니다. `.env`는 커밋하지 않습니다.
- API가 뜨면 `http://127.0.0.1:18080/actuator/health`가 `UP`을 반환합니다. `Ctrl+C`로 종료합니다.
- 로그인하려면 아래 [로컬 관리자와 로그인](#로컬-관리자와-로그인)을 따릅니다. 상태 확인과 로그인 외의 경로는 세션이 없으면 401입니다.
- `orchestrator`와 `worker` 역할은 아직 할 일이 없어 기동한 뒤 바로 끝납니다. 역할을 고르는 방법은 `backend/.env.example`에 있습니다.

### 로컬 관리자와 로그인

1. `backend/.env`에 `spring.profiles.active=api,dev`, `BOOTSTRAP_ADMIN_LOGIN_ID`, `BOOTSTRAP_ADMIN_PASSWORD`(12자 이상), `AUTH_COOKIE_SECURE=false`를 적고 API를 실행합니다. 그 로그인 ID가 없을 때만 만들고, 이미 있으면 비밀번호와 권한을 바꾸지 않습니다.
2. 만든 뒤에는 `BOOTSTRAP_ADMIN_*` 값을 지워도 됩니다. `dev`나 `test` 프로필이 아닌데 값이 남아 있으면 API가 기동하지 않습니다.
3. 로그인하면 세션 쿠키와 `csrfToken`을 받습니다. 조회는 쿠키만, 변경은 `X-CSRF-Token`과 `Idempotency-Key`도 보냅니다. PowerShell에서는 다음과 같이 확인합니다.

```powershell
$api = "http://127.0.0.1:18080/api/v1"
$body = @{ loginId = "<로그인 ID>"; password = (Read-Host "비밀번호") } | ConvertTo-Json
$login = Invoke-RestMethod "$api/auth/login" -Method Post -ContentType "application/json" -Body $body -SessionVariable web
$headers = @{ "X-CSRF-Token" = $login.csrfToken; "Idempotency-Key" = [guid]::NewGuid().ToString() }
$channel = '{"slug":"it-science","locale":"ko-KR","zoneId":"Asia/Seoul"}'
$created = Invoke-RestMethod "$api/channels" -Method Post -ContentType "application/json" -Headers $headers -Body $channel -WebSession $web
Invoke-RestMethod "$api/channels" -WebSession $web
$headers["Idempotency-Key"] = [guid]::NewGuid().ToString()
$job = Invoke-RestMethod "$api/channels/$($created.channelId)/discovery-runs" -Method Post -Headers $headers -WebSession $web
Invoke-RestMethod "$api/jobs/$($job.jobId)" -WebSession $web
```

`Secure` 쿠키는 HTTPS 전용이라 로컬 HTTP에서만 끕니다. `dev`나 `test` 프로필이 아니거나 `prod`가 함께 있으면 `AUTH_COOKIE_SECURE=false`로 기동하지 않습니다.

## 자막 폰트와 스타일

자막 모양은 렌더 입력의 `captionPresetId`로 고릅니다. 적지 않으면 `default`를 씁니다. `test-outline`은 전환을 확인하는 시험용입니다.

| 바꿀 것 | 파일 |
| --- | --- |
| 프리셋(크기, 줄 간격, 색, 외곽선, 배경, 정렬, 위치, 안전 영역) | `workers/render/src/caption-presets.json` |
| 쓸 수 있는 폰트 목록 | `workers/render/fonts/fonts.json` |

새 폰트는 이렇게 추가합니다.

1. 영상 사용과 저장소 포함이 모두 허용되는 라이선스인지 확인합니다. 확인하지 못한 폰트는 커밋하지 않습니다.
2. `workers/render/fonts/<폰트 ID>/`에 폰트 파일(`.ttf`, `.otf`)과 라이선스 원문(`.txt`, `.md`)을 넣습니다. 굵기마다 파일과 ID를 따로 둡니다.
3. `fonts.json`에 ID, 폰트 이름(`family`), 굵기(`weight`), 폰트 파일과 라이선스 파일 경로, 출처, SHA-256을 적습니다. 굵기는 폰트 파일에 기록된 값(OS/2 `usWeightClass`)과 같아야 합니다. SHA-256은 `sha256sum <파일>`이나 PowerShell의 `Get-FileHash <파일>`로 구하고 소문자로 적습니다.
4. `caption-presets.json`에 프리셋을 추가하고 `fontId`로 폰트를 고릅니다. 이미 쓰는 프리셋의 모양이나 폰트를 바꿀 때는 `version`을 올립니다. `default`를 바꾸면 모양을 고정한 `caption-style.test.ts`도 함께 고칩니다.
5. `npm --prefix workers/render test`와 `npm --prefix workers/render run render-spike`를 실행하고 `workers/render/out/`의 프리셋별 캡처를 눈으로 확인합니다.

목록에 없는 폰트, SHA-256이 다른 파일, 자막 글자가 없는 폰트는 다른 폰트로 바꾸지 않고 렌더 전에 거절합니다. 자막이 안전 영역을 벗어나도 거절합니다. 크기와 여백은 px 그대로 쓰므로 1080×1920이 아닌 영상에는 맞는 프리셋을 따로 만듭니다.

## 장면 합성

이미지, 영상, 음성, 음악, 자막을 타임라인 하나로 합칩니다. 필드와 거절 조건은 [계약 문서](docs/contracts.md#렌더-타임라인의-장면--음성--음악)에 있습니다.

- 입력 파일은 이름과 SHA-256으로만 받고 외부 네트워크를 쓰지 않습니다. 음악은 권리가 확인된(`CLEARED`) 파일만 받습니다.
- 렌더가 끝나면 해상도, 길이, 무음, 음량 초과, 검은 화면, 자막 범위를 검사합니다. 하나라도 어긋나면 이유를 적고 결과를 내보내지 않습니다.
- 결과 기록(JSON)에 타임라인과 입력 파일의 SHA-256, 권리 상태, 검사에서 잰 값이 남습니다.
- 시험용 그림, 영상, 소리는 `render-scenes`가 실행할 때 코드로 만들며 저장소에 넣지 않습니다. `npm run render-scenes -- scenes-8-images`처럼 이름을 주면 그 구성만 렌더합니다.

## CI

| 워크플로 | 확인하는 것 | 실패했을 때 |
| --- | --- | --- |
| `backend-ci` | 빌드, 의존성 잠금, 전체 테스트, 임시 PostgreSQL에서 API 기동·종료·재기동 | Actions 로그. 테스트나 기동 단계면 `backend-test-reports`에 보고서와 로그 |
| `render-ci` | 타입 검사, 테스트, 5초 영상과 45초 장면 합성 영상 두 개 렌더 | Actions 로그. 렌더 단계면 `render-result`에도 로그. 성공하면 영상과 캡처를 보관 |

관련 파일이 바뀐 PR과 `main`에서 실행하고, 보관한 파일은 7일 뒤 지워집니다.

## 설계 문서

- [문서 지도와 현재 상태](docs/README.md)
- [통합 아키텍처 명세 v4.0](docs/architecture.md) · [아키텍처 이미지](docs/architecture-diagram.png) · [구현 프롬프트](docs/implementation-prompt.md)
- [P0 · P1 구현 계획](docs/implementation-plan.md) · [단계별 인수 테스트](docs/verification-plan.md)
- [공유 인프라 재사용 설계](docs/infra-integration.md) · [장애 복구 절차](docs/recovery-runbook.md)
- [기술 결정 기록](docs/decisions.md) · [검증 기록과 남은 작업](docs/project-log.md)

작업 이슈와 PR 작성 방법은 [기여 가이드](CONTRIBUTING.md)를 참고하세요.

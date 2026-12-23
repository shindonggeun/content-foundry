# Content Foundry

검증한 출처와 주장에 기반해 콘텐츠를 제작하고, 사람의 검수를 거쳐 발행하는 파이프라인입니다. 현재 P0(로컬 기반과 계약)까지 구현했습니다. 로그인과 작업 처리는 P1에서 추가하므로 지금 API는 health 외의 요청을 모두 401로 거절합니다.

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
| 한글 자막 5초 영상 | `make render-spike` | `npm --prefix workers/render run render-spike` |
| API 실행 | `make dev` | `.\backend\gradlew.bat -p backend :apps:api:bootRun` |

- 영상과 캡처는 `workers/render/out/`에 만들어집니다. 렌더용 Chromium은 처음 실행할 때 내려받습니다.
- API를 실행하려면 `backend/.env.example`을 `backend/.env`로 복사하고 이 프로젝트 전용 DB의 접속 정보를 채웁니다. 시작할 때 DB migration이 적용됩니다. `.env`는 커밋하지 않습니다.
- API가 뜨면 `http://127.0.0.1:18080/actuator/health`가 `UP`을 반환합니다. `Ctrl+C`로 종료합니다.
- `orchestrator`와 `worker` 역할은 아직 할 일이 없어 기동한 뒤 바로 끝납니다. 역할을 고르는 방법은 `backend/.env.example`에 있습니다.

## CI

| 워크플로 | 확인하는 것 | 실패했을 때 |
| --- | --- | --- |
| `backend-ci` | 빌드, 의존성 잠금, 전체 테스트, 임시 PostgreSQL에서 API 기동·종료·재기동 | Actions 로그. 테스트나 기동 단계면 `backend-test-reports`에 보고서와 로그 |
| `render-ci` | 타입 검사, 테스트, 5초 영상 렌더 | Actions 로그. 렌더 단계면 `render-result`에도 로그. 성공하면 영상과 캡처를 보관 |

관련 파일이 바뀐 PR과 `main`에서 실행하고, 보관한 파일은 7일 뒤 지워집니다.

## 설계 문서

- [문서 지도와 현재 상태](docs/README.md)
- [통합 아키텍처 명세 v4.0](docs/architecture.md) · [아키텍처 이미지](docs/architecture-diagram.png) · [구현 프롬프트](docs/implementation-prompt.md)
- [P0 · P1 구현 계획](docs/implementation-plan.md) · [단계별 인수 테스트](docs/verification-plan.md)
- [공유 인프라 재사용 설계](docs/infra-integration.md) · [장애 복구 절차](docs/recovery-runbook.md)
- [기술 결정 기록](docs/decisions.md) · [검증 기록과 남은 작업](docs/project-log.md)

작업 이슈와 PR 작성 방법은 [기여 가이드](CONTRIBUTING.md)를 참고하세요.

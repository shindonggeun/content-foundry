# 시스템 설계

Content Foundry는 채널별 콘텐츠 제작을 추적한다. 주제, 근거 묶음, 대본·장면, 최종 영상, 공개 여부를 각각 사람이 검수한다. PostgreSQL에 기록된 승인과 버전이 다음 작업의 생성 조건이다. Kafka는 실행 지시와 결과 이벤트를 비동기로 전달한다.

## 실행 단위와 데이터 소유권

| 실행 단위 | 책임 | 상태와 자원 |
| --- | --- | --- |
| Admin Web | 후보 비교, 근거·장면·최종 영상 검수, 작업 진행 및 오류 표시 | Next.js 서버가 정적 페이지를 주고 `/api/v1`을 API로 넘김. REST 변경, SSE로 진행 갱신 |
| API | 인증, 채널 권한, 요청 검증, 상태와 승인 기록, 에셋 import | Spring MVC/Security, PostgreSQL의 상태·감사 원본 |
| Orchestrator | 업무 상태 전이, 의존 작업 fan-out/join, relay, 만료 lease와 예정 retry 복구 | PostgreSQL 트랜잭션, Kafka 결과 수신 및 명령 발행 |
| Role Worker | Discovery, Research, Verify, Text, Asset, Speech, Caption, Visual QA, Render, Publish, Analytics 역할별 실행 | Kafka group 및 제한된 executor, 긴 작업은 DB 트랜잭션 밖에서 실행 |
| PostgreSQL | 버전, 승인, 상태 전이, 멱등 요청, 비용 기록, outbox/inbox·lease·감사 | Flyway로 스키마 관리, UTC 기록 |
| MinIO | 권리 확인 출처 사본, 에셋, 미리보기, 결과 파일 | 비공개 immutable object, SHA-256와 메타데이터는 DB에 저장 |

하나의 코드베이스에서 API, Orchestrator, Worker를 구성별 프로세스로 실행한다. 렌더 이미지는 Node, Chromium, FFmpeg/FFprobe와 폰트를 포함하고 범용 Worker와 자원 한도를 분리한다. Kotlin render worker가 작업, lease, 승인, 저장을 맡고 `workers/render`의 Remotion 실행기를 하위 프로세스로 부른다. Remotion 실행기는 DB와 Kafka에 연결하지 않는다. Python 음성 실행기는 파일과 구조화된 결과를 반환하는 어댑터로 둔다.

```mermaid
flowchart LR
    Web["Admin Web"] -->|REST| API
    API -->|SSE| Web
    API -->|승인 · 상태 · outbox| DB[("PostgreSQL")]
    DB <-->|전이 · 조인 · 복구| Orch["Orchestrator · relay"]
    Orch -->|명령| Kafka["Kafka"]
    Kafka -->|역할별 명령| Worker["Role Worker"]
    Worker -->|inbox · lease · 결과 outbox| DB
    Worker -->|비공개 파일| Store[("MinIO")]
    Orch -->|결과 이벤트| Kafka
    Kafka -->|결과 소비| Orch
```

## 콘텐츠 파이프라인

| 단계 | 입력과 산출물 | 다음 단계 진입 조건 |
| --- | --- | --- |
| Discovery | 수동 seed/CSV, 허용 RSS·공개 데이터 신호 → 채널별 후보, 점수와 근거가 된 신호 | 사람이 주제를 승인 |
| Research / Verify | 승인 주제 → 원문 버전, 주장, 지지·반박 근거 및 검증 이력 | 현재 근거 묶음 승인, 사용 주장 모두 `SUPPORTED` |
| Script / Storyboard | 승인 근거 묶음 → 장면, 내레이션, 캡션, 시각화, 주장 연결 | 사실 변경 검수 및 대본·장면 승인 |
| Media / Render | 승인 revision → 장면별 에셋·음성 병렬 처리, 자막 정렬, 시각 검수, 최종 MP4와 QC | 최종 영상·제작물 해시 및 권리·공개 표시 승인 |
| Private Upload / Publish | 승인 영상 → 비공개 업로드 및 처리 결과 | 채널 확인과 별도 공개 승인, 실행 직전 가드 재검증 |
| Analytics / Correction | 성과 스냅샷, 정정 요청 → 추천 주제, 재조사 또는 새 revision | 추천은 후보로 검수, 정정 승인은 해당 단계에서 다시 진행 |

## 기술 스택과 모듈

| 영역 | 설계 |
| --- | --- |
| JVM | Kotlin/JVM, JDK 21, 호환성 검증 후 Spring Boot 4.x 지원 patch 고정, Gradle Kotlin DSL 및 lock |
| 영속성 | JDBC(`JdbcClient`), HikariCP, Flyway. 업무 CRUD의 Spring Data JPA와 `ddl-auto=validate`는 필요해질 때 추가([ADR-023](decisions.md)) |
| API·메시지 | Spring MVC, Spring Security, OpenAPI 3.x, SSE, Spring Kafka, JSON Schema |
| 웹 | Next.js(App Router), React, TypeScript, TanStack Query와 Tailwind([ADR-030](decisions.md)) |
| 스토리지·미디어 | S3 SDK와 MinIO, Remotion(React/TypeScript, Node LTS, Chromium), FFmpeg/FFprobe와 ASS/SRT, Python/uv 음성 도구(선택) |
| 검증·관측 | JUnit 5, MockK, Testcontainers, Vitest, Playwright, Actuator/Micrometer, 구조화 로그 |
| 환경 | 로컬 Docker Compose, 승인 후 Jenkins/Vault 및 홈랩 관측 재사용 |

명세의 디렉터리 구조를 따른다. `backend/domain/**`은 업무 규칙, `backend/application/**`은 유스케이스와 포트, `backend/adapters/**`는 PostgreSQL·Kafka·S3·공급사·미디어 어댑터, `backend/apps/**`는 부팅 및 역할 구성을 소유한다. `backend/integration-tests/`는 실제 로컬 브로커·DB·스토리지 다자간 계약을 검증한다. `frontend/`는 API 클라이언트와 검수 흐름을 관리하고, `contracts/`와 `deploy/`는 명세의 계약과 배치 자료를 둔다. P0에서 실제 Gradle 모듈과 경로를 결정할 때 [기준 명세](architecture.md)의 repository layout과 대조한다.

기본 프로필의 공급사는 고정 fixture와 mock으로 동작한다. 수동 import를 우선하고, Ollama 등 선택형 로컬 기능은 자원 검증 이후 켠다. 유료 공급사·운영 계정·외부 발행은 승인과 환경별 설정을 함께 요구한다. 유료 호출은 P1에서 만드는 예산 예약을 거치며, 한도를 넘거나 사용량이 불명확하면 막는다.

## 검수 화면과 역할

| 화면 | 운영자가 확인하는 정보 | 변경 권한 |
| --- | --- | --- |
| 후보·리서치 | 중복 후보, 점수와 누락 신호, 원문 버전·locator와 반박 증거 | 채널 내 후보 추가, 승인 권한자의 주제 및 근거 결정 |
| Content Studio | revision 차이, 제목·장면·자막의 claim trace, 누락된 역할·에셋 | 편집 권한자의 새 revision 작성, 검수 권한자의 대본 승인 |
| 작업·오류 | 실제 진행 단계, blocked 이유, 시도 이력, `traceId`, 재시도 조건 | 허용된 범위에서 retry/cancel, 채널 OWNER만 대조와 DLT 복구 요청 |
| 에셋·최종 검수 | 출처, 권리, 렌더 레시피, 미리보기와 QC, 최종 영상 해시 | 편집 권한자의 import, 검수 권한자의 최종 승인 |
| 발행·성과 | 채널명/ID, 실제 원격 상태, 공개 일정·승인, 지표 수집 시각 | 승인된 관리자만 별도 공개 승인, 분석과 추천은 채널 범위 내에서 조회 |

P1의 로컬 단일 관리자 fixture로 API 권한과 작업 상태를 먼저 검증하고, P2부터 근거 검수 UI를 연결한다. 역할 이름과 행동별 최소 역할은 [API 계약의 채널 역할](contracts.md#채널-역할)을 따른다. 버튼 비활성화와 오류 표시는 서버가 반환한 권한·현재 버전·차단 사유를 반영한다.

# 설계 문서 지도

- [Codex 스킬과 역할](codex-agents.md) 및 [Cloud 감독 인계·복구](codex-cloud-supervisor.md)
- [Antigravity 스킬·모델 라우팅](antigravity-agents.md), [Remote Agents 환경 초기화](antigravity-environment.md) 및 [Antigravity 감독·사용량·플러그인 운영](antigravity-cloud-supervisor.md)

## 기준 자료

| 파일 | 용도 |
| --- | --- |
| [architecture.md](architecture.md) | v4.0의 제품 범위, 기술 스택, 데이터 모델, REST·Kafka 계약 및 인수 기준 |
| [architecture-diagram.png](architecture-diagram.png) | 제어 계층, 승인 기반 파이프라인, 홈랩 배치 후보 |
| [implementation-prompt.md](implementation-prompt.md) | 구현 단계별 지시 및 작업 보고 형식 |

기준 자료는 사용자가 지정한 D 드라이브 파일 3종을 원본 그대로 보존한 것이다. 현재 판은 2026-12-21 개정한 v4.0이며, 하위 문서와 어긋나면 [기술 결정 기록](decisions.md)에 남긴 결정을 먼저 확인한다. 현재 작업에는 설계 문서와 저장소 템플릿을 먼저 준비하라는 사용자 지시를 적용한다. 구현을 시작할 때 세 파일을 함께 읽고, 외부 계약과 기술 선택이 달라지면 [기술 결정 기록](decisions.md)에 근거와 적용 범위를 남긴다. 문서에 인용된 과거 공급사 가격·쿼터·정책은 승인된 외부 연동 시점에 다시 확인한다.

## 구현할 때 읽을 순서

| 작업 | 문서 | 기록할 결과 |
| --- | --- | --- |
| 전체 시스템 이해 | [시스템 설계](system-design.md) | 실행 단위, 데이터 소유권, 콘텐츠 단계 |
| P0 · P1 범위 확정 | [구현 계획](implementation-plan.md) | 의존 순서, 납품 단위와 단계 종료 조건 |
| Kafka · PostgreSQL 구현 | [비동기 워크플로 설계](workflow-design.md) | 트랜잭션, ACK, lease, retry, DLT |
| REST · DB · 이벤트 구현 | [인터페이스와 데이터 계약](contracts.md) | 권한, 상태 전이, 데이터 무결성 |
| 리서치 · 검수 설계 | [팩트체크와 검수](editorial-review.md) | 근거 계보, 승인 해시, 발행·정정 조건 |
| 에셋 · 렌더 · 발행 설계 | [미디어 제작과 발행](media-and-publication.md) | 어댑터, 안전한 import, 파일 QC, 비공개 업로드 |
| 자동 제작과 비용 한도 | [크레딧과 무료 한도 안의 자동 제작](free-tier-automation.md) | 단계별 한도, 확인 두 번, 멈추는 조건 |
| 음성 선택 | [무료 한국어 음성 후보](voice-options.md) · [Google Chirp 어댑터](speech-google-chirp.md) | 상업 이용 조건, 한도, 청취 시험, 실제 연결 전 조건 |
| 줄 음성과 발음 사전 저장 | [내레이션 저장](speech-narration.md) | 장면을 줄로 나누는 규칙과 거절 사유, 줄을 다시 쓰는 조건, 음성을 만드는 순서와 멈춘 지점마다의 동작, 제약이 막는 실패, 적용과 되돌리기 |
| 1차 확인부터 완성본까지 | [첫 승인과 제작](first-approval-production-plan.md) | 승인 넷을 함께 적는 규칙, 장면 작업과 합성 작업이 멈춘 지점마다의 동작 |
| 자막 시각과 상업 이용 판정 | [음성 길이로 자막 시각 맞추기](speech-caption-timing.md) | 음성 길이로 자막과 장면을 잇는 계산, 렌더 전 거절 사유, 최종 승인이 부를 판정 |
| ChatGPT 연결 운영 | [ChatGPT 연결](chatgpt-connection.md) | 앱에서 로그인하는 순서, 로그인·해제 명령, 토큰 폴더, 재로그인 조건 |
| ChatGPT 구독 연결 시험 | [시험과 문의 초안](chatgpt-plan-spike.md) | 시험 항목별 성공·실패·미확인, 사용 방식 확정 |
| 공유 자원 연결 검토 | [인프라 통합](infra-integration.md) | 환경별 경계와 운영 서비스 보호 |
| API · 웹 운영 배포 | [배포 절차](infra-integration.md#api와-웹-배포) | 공개 조건, 배포 전후 확인, 백업 복원과 되돌리기 결과 |
| orchestrator · worker 배포 | [배포 절차](infra-integration.md#orchestrator와-worker-배포) | 역할별 한도와 권한, 올리는 순서, 기동 확인 결과 |
| 지표 · 로그 · 경고 | [운영 지표](observability.md) | 지표 이름과 라벨, 로그 식별자, 경고 기준 |
| 장애 대응 검토 | [복구 절차](recovery-runbook.md) | 중지 조건, 재개 기준, 복원 후 대조 |
| 단계 종료 | [인수 테스트](verification-plan.md) · [작업 기록](project-log.md) | 실제 실행 증거와 미해결 작업 |
| 리뷰 및 변경 제안 | [기술 결정](decisions.md) · [기여 가이드](../CONTRIBUTING.md) | 결정 근거와 이슈·PR 연결 |
| Claude Code 스킬과 역할 사용 | [스킬 · 역할 운영](claude-agents.md) | 사용한 역할과 등급, 실행한 검증 |

## 기준 도식

![Content Foundry 제어 계층, Kafka 파이프라인 및 홈랩 배치 후보](architecture-diagram.png)

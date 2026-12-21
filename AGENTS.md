# Content Foundry 작업 지침

## 작업 시작

1. [통합 아키텍처](docs/architecture.md), [아키텍처 도식](docs/architecture-diagram.png), [구현 프롬프트](docs/implementation-prompt.md)를 먼저 읽는다.
2. [설계 문서 지도](docs/README.md)와 [검증 기록](docs/project-log.md)에서 현재 단계, 계약, 미해결 범위를 확인한다.
3. 구현 작업은 [단계별 계획](docs/implementation-plan.md)의 인수 순서를 따른다. 실제 실행한 명령과 결과를 기록한 후 해당 단계 종료 여부를 판단한다.

## 변경 기록

- 설계 변경은 [기술 결정 기록](docs/decisions.md), 테스트 근거는 [작업 기록](docs/project-log.md)에 남긴다.
- P0·P1은 로컬 PostgreSQL/Kafka/MinIO와 mock 공급사를 사용한다. 외부 유료 호출, 실제 인프라 변경, 실제 업로드는 해당 작업의 승인을 먼저 확인한다.
- 저장소 협업 규칙과 양식은 [기여 가이드](CONTRIBUTING.md)에 있다.

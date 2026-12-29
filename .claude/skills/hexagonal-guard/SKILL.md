---
name: hexagonal-guard
description: content-foundry 백엔드의 도메인·global·계층(domain·application·adapter) 경계 누수를 점검한다. 새 모듈·유스케이스·포트를 추가했거나, 계층이 흐릿하거나, 공급사·Kafka·S3·JPA 타입이 application 으로 새어나갈 조짐이 보이면 사용한다.
---

# Hexagonal Guard

백엔드의 계층 누수와 헥사고날 경계 파손을 막는다. 코드를 고치지 않고 보고한다.

## When to Use

- 아키텍처 리뷰나 헥사고날 리팩토링 요청이 있을 때
- 새 모듈·컨텍스트·공급사 어댑터를 추가할 때
- 포트 반환 타입이나 adapter import 가 상위 계층으로 새기 시작했을 때

## Read First

1. [docs/system-design.md](../../../docs/system-design.md) "백엔드 패키지" — 도메인 목록, 소유 테이블, 참조 규칙
2. [docs/decisions.md](../../../docs/decisions.md) ADR-063 — `global` 에 둘 수 있는 것과 이유
3. [docs/media-and-publication.md](../../../docs/media-and-publication.md) "공급사 계약 및 import"

옮기는 중이라 아직 옮기지 않은 도메인은 `foundry/{application,api,adapter,cli}` 에 있다. 두 위치 모두 같은 규칙으로 본다.

## 빠른 탐지

아직 없는 패키지는 결과가 비어 있다. 빈 결과를 통과로 읽지 말고 대상 경로가 있는지 먼저 본다.

```bash
find backend/apps/api/src/main/kotlin/foundry -maxdepth 2 -type d

# domain 이 프레임워크를 import 하는 곳
git grep -nE --untracked "^import (org\.springframework|jakarta\.persistence|org\.apache\.kafka|com\.fasterxml|tools\.jackson|software\.amazon|io\.minio)" -- 'backend/**/domain/**/*.kt'

# application 이 adapter·전송 타입을 import 하는 곳
git grep -nE --untracked "^import .*(\.adapters?\.|\.infra\.|jakarta\.persistence|org\.apache\.kafka|software\.amazon|io\.minio)" -- 'backend/**/application/**/*.kt'

# 진입점이 Repository 를 직접 주입하는 곳
git grep -nE --untracked "val \w+: \w*(Repository|JdbcClient|KafkaTemplate)" -- 'backend/**/*Controller.kt' 'backend/**/*Listener.kt'
```

`ArchitectureTest`(ArchUnit)를 먼저 돌리고, 그 규칙이 보는 항목은 다시 보지 않는다.

```bash
cd backend && ./gradlew :apps:api:test --tests '*ArchitectureTest'
```

- 보는 것: 모든 운영 클래스가 정해진 자리에 있는지, `global` 이 도메인과 루트를 참조하지 않는지, 도메인이 표에 있는 도메인만 참조하고 순환하지 않는지, `application` · `domain` 과 `global` 의 공통 코드가 허용한 타입에만 의존하고 DB · HTTP · 파일 · 외부 프로세스를 직접 쓰지 않는지, 나가는 어댑터가 진입점에 의존하지 않는지, `web` · `cli` 진입점이 나가는 어댑터와 서로에, JDBC · Kafka · S3 · HTTP 클라이언트에 의존하지 않는지, 다른 도메인의 어댑터를 쓰는 곳이 늘지 않았는지
- 보지 않는 것: 다른 도메인의 저장소 포트 주입, 진입점의 포트 직접 주입, SQL 이 건드리는 테이블, 아직 옮기지 않은 `foundry.adapter` 의 도메인 참조, `const val` 참조, 포트 이름과 반환 타입의 책임, 모델 분리, 트랜잭션 안의 외부 I/O

## What to Check

1. **의존 방향** — 도메인 안에서는 `domain/model ← application/port ← application/service ← adapter`, 바깥으로는 도메인 → `global`
   - `global` 은 도메인을 모른다. 한 도메인만 쓰는 것이나 업무 용어가 든 것이 `global` 에 들어오면 지적한다
   - 다른 도메인은 `system-design.md` 의 표에 있는 것만, 서비스와 모델로 부른다. 다른 도메인의 저장소 포트나 어댑터를 새로 주입하면 지적한다
   - domain 은 순수 Kotlin, application 은 유스케이스와 포트만 가진다
   - Controller·listener·scheduler 는 요청 해석과 유스케이스 호출까지만 한다

2. **Port / Adapter 경계**
   - 공급사 응답 DTO, Kafka record, S3 객체, JPA entity 가 application·domain 에 나타나지 않는다
   - out-port 이름이 전송 기술이 아니라 책임이다 (`RenderPort` ○, `FfmpegClientPort` ✕)
   - 공급사를 바꿔도 `ContentRevision`·`Scene`·`AssetRef`·render recipe 계약이 유지되는가

3. **모델 분리** — HTTP DTO · JPA entity · domain 이 한 클래스를 겸하지 않는다

4. **쓰기 흐름**
   - 상태 전이 규칙이 domain 에 있고, JDBC CAS 의 조건이 그 규칙과 같은가
   - 다른 도메인의 테이블에 INSERT · UPDATE · DELETE 하지 않는가 (`inbox_events` 만 예외). 조회 · 조인 · 행 잠금은 영속성 어댑터의 SQL 안에 있고 PR 에 적혔는가

5. **트랜잭션 경계**
   - **공급사·S3·Kafka·FFmpeg 호출이 `@Transactional` 안에 있으면 HIGH** — 외부는 성공했는데 롤백되면 기록과 효과가 갈라진다

6. **프로세스 경계**
   - Node·Python helper 는 파일과 구조화된 결과만 주고받고 DB·Kafka 에 직접 붙지 않는다
   - 루트 `foundry` 에는 기동 클래스 · `RoleGuard` · `ApiExceptionHandler` 만 둔다

7. **과한 구조** — 쓰는 곳 없는 빈 모듈, 구현 하나뿐인 불필요한 추상화

## Output Format

```text
HEXAGONAL GUARD REPORT
======================

Scope: [module or context]

Boundary Issues:
1. [CRITICAL|HIGH|MEDIUM|LOW] [file:line]
   - current leak
   - expected boundary (doc 절)
   - recommended refactor

Healthy Patterns:
- [유지할 가치가 있는 패턴]

Next Fix Order:
1. ...
```

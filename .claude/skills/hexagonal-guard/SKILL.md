---
name: hexagonal-guard
description: content-foundry 백엔드의 domain·application·adapter·app 경계 누수를 점검한다. 새 모듈·유스케이스·포트를 추가했거나, 계층이 흐릿하거나, 공급사·Kafka·S3·JPA 타입이 application 으로 새어나갈 조짐이 보이면 사용한다.
---

# Hexagonal Guard

백엔드의 계층 누수와 헥사고날 경계 파손을 막는다. 코드를 고치지 않고 보고한다.

## When to Use

- 아키텍처 리뷰나 헥사고날 리팩토링 요청이 있을 때
- 새 모듈·컨텍스트·공급사 어댑터를 추가할 때
- 포트 반환 타입이나 adapter import 가 상위 계층으로 새기 시작했을 때

## Read First

1. [docs/architecture.md](../../../docs/architecture.md) §12 — 목표 구조와 의존 방향 (큰 파일이므로 해당 절만)
2. [docs/system-design.md](../../../docs/system-design.md) "기술 스택과 모듈"
3. [docs/media-and-publication.md](../../../docs/media-and-publication.md) "공급사 계약 및 import"

`system-design.md` 의 `backend/infra` 와 `architecture.md` §12 의 `backend/adapters` 는 같은 계층을 가리킨다. 실제 이름은 `backend/settings.gradle.kts` 를 따른다.

## 빠른 탐지

아직 없는 모듈은 결과가 비어 있다. 빈 결과를 통과로 읽지 말고 대상 경로가 있는지 먼저 본다.

```bash
cat backend/settings.gradle.kts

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

- 보는 것: 모든 운영 클래스가 정해진 계층에 있는지, `application` 이 허용한 타입에만 의존하고 DB · HTTP · 파일 · 외부 프로세스를 직접 쓰지 않는지, `adapter` 가 `api` · `cli` 에 의존하지 않는지, `api` · `cli` 가 `adapter` 와 서로에, JDBC · Kafka · S3 · HTTP 클라이언트에 의존하지 않는지
- 보지 않는 것: 진입점의 포트 직접 주입, `const val` 참조, `adapter` 끼리의 의존, 포트 이름과 반환 타입의 책임, 모델 분리, 트랜잭션 안의 외부 I/O, 도메인 사이의 참조

## What to Check

1. **의존 방향** — `domain ← application ← adapter/app`
   - domain 은 순수 Kotlin, application 은 유스케이스와 포트만 가진다
   - Controller·listener·scheduler 는 요청 해석과 유스케이스 호출까지만 한다
   - 모듈 의존(`build.gradle.kts`)도 같은 방향인가

2. **Port / Adapter 경계**
   - 공급사 응답 DTO, Kafka record, S3 객체, JPA entity 가 application·domain 에 나타나지 않는다
   - out-port 이름이 전송 기술이 아니라 책임이다 (`RenderPort` ○, `FfmpegClientPort` ✕)
   - 공급사를 바꿔도 `ContentRevision`·`Scene`·`AssetRef`·render recipe 계약이 유지되는가

3. **모델 분리** — HTTP DTO · JPA entity · domain 이 한 클래스를 겸하지 않는다

4. **쓰기 흐름**
   - 상태 전이 규칙이 domain 에 있고, JDBC CAS 의 조건이 그 규칙과 같은가
   - 다른 모듈의 테이블에 직접 SQL 을 쓰지 않는가

5. **트랜잭션 경계**
   - **공급사·S3·Kafka·FFmpeg 호출이 `@Transactional` 안에 있으면 HIGH** — 외부는 성공했는데 롤백되면 기록과 효과가 갈라진다

6. **프로세스 경계**
   - Node·Python helper 는 파일과 구조화된 결과만 주고받고 DB·Kafka 에 직접 붙지 않는다
   - `apps/*` 는 부팅과 역할 구성만 가진다. 업무 규칙이 있으면 옮긴다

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

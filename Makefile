.PHONY: dev test test-integration

# API 실행. PostgreSQL 은 Infra 레포가 관리하고 접속 정보는 backend/.env 에 둔다
dev:
	cd backend && sh gradlew :apps:api:bootRun

# Docker 가 없으면 컨테이너 테스트는 건너뛴다. CI 에서는 모두 실행된다
test:
	cd backend && sh gradlew test

# 컨테이너 테스트를 건너뛰지 않는다. Docker 가 없으면 실패한다
test-integration:
	cd backend && CI=true sh gradlew test --rerun

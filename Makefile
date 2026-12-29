.PHONY: dev dev-web test test-integration render-spike render-scenes

# API 실행. PostgreSQL 은 Infra 레포가 관리하고 접속 정보는 backend/.env 에 둔다
dev:
	cd backend && sh gradlew :apps:api:bootRun

# 관리 화면 실행(http://127.0.0.1:3000). API 는 make dev 로 따로 띄운다
dev-web:
	npm --prefix frontend run dev

# Docker 가 없으면 컨테이너 테스트는 건너뛴다. CI 에서는 모두 실행된다
test:
	cd backend && sh gradlew test
	npm --prefix workers/render run typecheck
	npm --prefix workers/render test
	npm --prefix frontend run typecheck
	npm --prefix frontend test

# 컨테이너 테스트를 건너뛰지 않는다. Docker 가 없으면 실패한다
test-integration:
	cd backend && CI=true sh gradlew test --rerun

# 5초 한글 자막과 45초 장면 합성 MP4, 검사 결과를 workers/render/out 에 만든다. 고정된 Chromium 은 처음 실행할 때 받는다
render-spike:
	npm --prefix workers/render run render-spike

# 45초 장면 합성 MP4 두 개만 만든다
render-scenes:
	npm --prefix workers/render run render-scenes

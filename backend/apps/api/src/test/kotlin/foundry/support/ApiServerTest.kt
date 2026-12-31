package foundry.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * Docker 없이 H2 로 API 서버를 띄운다. 테이블이 없으므로 인증은 [FakeAuthStore], 감사는 [FakeAuditStore] 가 메모리에 둔다.
 * 역할과 인증 설정, 저장소를 고정해 backend/.env 의 영향을 받지 않는다.
 */
@Target(AnnotationTarget.CLASS)
@ActiveProfiles("api")
@Import(FakeAuthStore::class, FakeAuditStore::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "DB_URL=jdbc:h2:mem:startup;MODE=PostgreSQL",
        "DB_USERNAME=sa",
        "DB_PASSWORD=",
        "BOOTSTRAP_ADMIN_LOGIN_ID=",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "AUTH_COOKIE_SECURE=true",
        "STORAGE_ENDPOINT=",
        "STORAGE_BUCKET=",
        "STORAGE_ACCESS_KEY=",
        "STORAGE_SECRET_KEY=",
        "AUTH_MFA_REQUIRED=false",
        "AUTH_MFA_ENCRYPTION_KEY=",
        "AUTH_TRUSTED_PROXIES=",
        "PUSH_VAPID_PUBLIC_KEY=",
        "PUSH_VAPID_PRIVATE_KEY=",
        "PUSH_VAPID_SUBJECT=",
        "YOUTUBE_OAUTH_CLIENT_ID=",
        "YOUTUBE_OAUTH_CLIENT_SECRET=",
        "YOUTUBE_OAUTH_REDIRECT_URI=",
        "YOUTUBE_TOKEN_ENCRYPTION_KEY=",
        "YOUTUBE_TOKEN_PREVIOUS_KEYS=",
        "TEXT_PROVIDER=fake",
        "CHATGPT_MODEL=",
        "SEARCH_PROVIDER=fake",
        "SEARXNG_URL=",
        "spring.flyway.enabled=false",
    ],
)
annotation class ApiServerTest

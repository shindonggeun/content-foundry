package foundry.support

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * Docker 없이 H2 로 API 서버를 띄운다. 테이블이 없으므로 사용자와 세션은 [FakeAuthStore] 가 메모리에 둔다.
 * 역할과 부트스트랩 관리자, 저장소를 고정해 backend/.env 의 영향을 받지 않는다.
 */
@Target(AnnotationTarget.CLASS)
@ActiveProfiles("api")
@Import(FakeAuthStore::class)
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
        "spring.flyway.enabled=false",
    ],
)
annotation class ApiServerTest

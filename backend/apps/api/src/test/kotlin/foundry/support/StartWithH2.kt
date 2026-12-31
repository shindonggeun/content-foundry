package foundry.support

import foundry.ContentFoundryApplication
import foundry.domainlayer.job.application.port.out.JobHandler
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext

/** Docker 없이 [profiles] 역할로 앱을 띄운다. 테이블과 브로커가 없다. [handler] 는 운영의 handler 에 더한다. */
fun startWithH2(profiles: String, vararg args: String, handler: JobHandler? = null): ConfigurableApplicationContext {
    val defaults = listOf(
        "--DB_URL=jdbc:h2:mem:role;MODE=PostgreSQL",
        "--DB_USERNAME=sa",
        "--DB_PASSWORD=",
        "--server.port=0",
        // 빈 값도 넘겨야 backend/.env 의 값을 덮는다. 프로필이 비면 기본 프로필로 뜬다
        "--spring.profiles.active=$profiles",
        "--BOOTSTRAP_ADMIN_LOGIN_ID=",
        "--BOOTSTRAP_ADMIN_PASSWORD=",
        "--AUTH_COOKIE_SECURE=true",
        // 연결할 브로커가 없고 H2 에는 테이블이 없다. relay, 복구, 푸시, 소재 예약은 첫 주기를 기다리는 동안 끝난다
        "--KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:1",
        "--KAFKA_ENV=test",
        "--WORKER_TYPES=",
        "--RENDER_WORKER_DIR=",
        "--foundry.relay.poll-interval=1h",
        "--foundry.recovery.poll-interval=1h",
        "--foundry.recovery.join-interval=1h",
        "--foundry.push.poll-interval=1h",
        "--foundry.discovery.poll-interval=1h",
        "--STORAGE_ENDPOINT=",
        "--STORAGE_BUCKET=",
        "--STORAGE_ACCESS_KEY=",
        "--STORAGE_SECRET_KEY=",
        "--AUTH_MFA_REQUIRED=false",
        "--AUTH_MFA_ENCRYPTION_KEY=",
        "--AUTH_TRUSTED_PROXIES=",
        "--PUSH_VAPID_PUBLIC_KEY=",
        "--PUSH_VAPID_PRIVATE_KEY=",
        "--PUSH_VAPID_SUBJECT=",
        "--YOUTUBE_OAUTH_CLIENT_ID=",
        "--YOUTUBE_OAUTH_CLIENT_SECRET=",
        "--YOUTUBE_OAUTH_REDIRECT_URI=",
        "--YOUTUBE_TOKEN_ENCRYPTION_KEY=",
        "--YOUTUBE_TOKEN_PREVIOUS_KEYS=",
        "--TEXT_PROVIDER=fake",
        "--CHATGPT_MODEL=",
        "--SEARCH_PROVIDER=fake",
        "--RESEARCH_RUN_ON=",
        "--SEARXNG_URL=",
        "--FIRST_REVIEW_GENERATE=",
        "--NARRATION_JOBS_ENABLED=",
    )
    // 같은 이름을 두 번 넘기면 쉼표로 합쳐지므로 뒤의 값만 남긴다
    val merged = (defaults + args).associateBy { it.substringBefore('=') }.values
    return SpringApplicationBuilder(ContentFoundryApplication::class.java)
        .initializers({ if (handler != null) it.beanFactory.registerSingleton("jobHandler", handler) })
        .run(*merged.toTypedArray())
}

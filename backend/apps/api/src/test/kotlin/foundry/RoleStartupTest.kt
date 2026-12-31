package foundry

import com.zaxxer.hikari.HikariDataSource
import foundry.domainlayer.asset.application.service.TempUploadSweeper
import foundry.domainlayer.auth.adapter.`in`.web.AuthProperties
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import foundry.domainlayer.connection.adapter.out.youtube.GoogleEndpoints
import foundry.domainlayer.connection.adapter.out.youtube.YouTubeProperties
import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.application.service.ChatGptAppSignIn
import foundry.domainlayer.connection.application.service.ChatGptLogin
import foundry.domainlayer.connection.application.service.ChatGptOperator
import foundry.domainlayer.conversation.application.service.AnswerService
import foundry.domainlayer.conversation.application.service.AnswerStreamer
import foundry.domainlayer.conversation.application.service.ResearchHandler
import foundry.domainlayer.discovery.adapter.`in`.schedule.DiscoveryScheduleLoop
import foundry.domainlayer.discovery.adapter.out.feed.FeedReader
import foundry.domainlayer.discovery.application.port.out.FeedPort
import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import foundry.domainlayer.discovery.application.service.ClaimLinkSettings
import foundry.domainlayer.discovery.application.service.DiscoveryHandler
import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandContainers
import foundry.domainlayer.job.adapter.`in`.kafka.JobHandlers
import foundry.domainlayer.job.adapter.`in`.schedule.JobRecoveryLoop
import foundry.domainlayer.job.adapter.out.kafka.DeadLetterPublisher
import foundry.domainlayer.job.adapter.out.kafka.OutboxRelayLoop
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.application.service.JobRunner
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.notification.adapter.`in`.schedule.PushLoop
import foundry.domainlayer.notification.application.port.out.PushKeys
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.production.application.port.out.GenerationSwitch
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.application.service.SceneAssetHandler
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.metrics.MeteredProvider
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.publishing.application.service.FinalReviews
import foundry.domainlayer.publishing.application.service.FinalVideos
import foundry.domainlayer.render.application.service.FinalRenderHandler
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.speech.application.service.NarrationJobSettings
import foundry.domainlayer.speech.application.service.NarrationLineHandler
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.text.adapter.out.fake.FakeText
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.global.role.StreamShutdown
import foundry.support.RecordingHandler
import foundry.support.TestTokenDir
import foundry.support.TestVapid
import foundry.support.offCurve
import foundry.support.randomMfaKey
import foundry.support.startWithH2 as start
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.StandardEnvironment
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.context.WebApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlin.reflect.KClass

/** 같은 코드가 프로필에 따라 다른 프로세스로 뜨고, 역할이 없으면 뜨지 않는다. */
class RoleStartupTest {
    @ParameterizedTest
    @ValueSource(strings = ["", "api", "api,orchestrator", "api,test"])
    fun `api serves http behind security without a provider`(profiles: String) =
        start(profiles, "--spring.flyway.enabled=false").use { context ->
            assertTrue(context is WebApplicationContext)
            assertEquals(1, context.count<SecurityFilterChain>())
            assertEquals(0, context.count<UserDetailsService>(), "임시 비밀번호 사용자가 없어야 한다")
            assertEquals(0, context.count<ProviderPort>())
            assertEquals(FakeText::class, context.getBean(TextPort::class.java)::class)
            assertEquals(false, context.getBean(ObjectStorage::class.java).enabled, "저장소 설정이 없어도 뜬다")
            assertEquals(1, context.count<JobIntake>())
        }

    @Test
    fun `api alone starts without kafka`() =
        start("api", "--KAFKA_BOOTSTRAP_SERVERS=", "--KAFKA_ENV=", "--spring.flyway.enabled=false").use { context ->
            val packages = context.beanDefinitionNames.mapNotNull { context.getType(it)?.packageName }
            assertEquals(emptyList<String>(), packages.filter { "kafka" in it })
        }

    @ParameterizedTest
    @CsvSource(
        "orchestrator, KAFKA_ENV", "orchestrator, KAFKA_BOOTSTRAP_SERVERS",
        "worker, KAFKA_ENV", "worker, KAFKA_BOOTSTRAP_SERVERS",
    )
    fun `background roles do not start without kafka settings`(role: String, name: String) {
        val failure = assertThrows(Exception::class.java) { start(role, "--PROVIDER_MODE=fake", "--$name=").close() }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { name in it.message.orEmpty() }, "$failure")
    }

    /** 브로커가 없어도 뜬다. */
    @Test
    fun `orchestrator has neither http nor a provider`() = start("orchestrator").use { context ->
        assertBackground(context)
        assertEquals(0, context.count<ProviderPort>())
        assertTrue(context.getBean(OutboxRelayLoop::class.java).isRunning)
        assertTrue(context.getBean(JobRecoveryLoop::class.java).isRunning)
        assertTrue(context.getBean(DiscoveryScheduleLoop::class.java).isRunning)
        // relay, 결과 구독, 알림 구독, 푸시, 복구, 상태 지표, 예약 소재 수집의 스레드가 하나씩 쓴다
        assertEquals(7, context.getBean(HikariDataSource::class.java).maximumPoolSize)
        val containers = context.getBeansOfType(KafkaMessageListenerContainer::class.java).values
        assertTrue(containers.all { it.isRunning && it.isInExpectedState })
        assertEquals(
            mapOf(
                "content-foundry.test.orchestrator-v1" to listOf("content-foundry.test.workflow.events.v1"),
                "content-foundry.test.notification-v1" to listOf("content-foundry.test.workflow.notifications.v1"),
            ),
            containers.associate { it.groupId to it.containerProperties.topics?.toList() },
        )
        assertEquals(0, context.count<JobRunner>())
        assertEquals(1, context.count<DeadLetterPublisher>())
        assertEquals(1, context.count<RecentMfa>(), "모든 역할의 유스케이스가 주입받을 수 있어야 한다")
    }

    @Test
    fun `worker has only the fake provider`() = start("worker", "--PROVIDER_MODE=fake").use { context ->
        assertBackground(context, storages = 1)
        assertEquals(
            0, context.count<OutboxRelayLoop>() + context.count<JobRecoveryLoop>() + context.count<DiscoveryScheduleLoop>(),
        )
        // 운영 구성에 가짜 작업이 없고, 저장소가 없으면 줄 음성과 장면을 받지 않는다
        assertEquals(false, context.getBean(ObjectStorage::class.java).enabled)
        assertHandles(context, DiscoveryHandler::class to "content-foundry.test.job.discovery.v1")
        assertEquals(0, context.count<JobIntake>(), "다른 도메인의 접수는 API 만 한다")
        assertEquals(FeedReader::class, context.getBean(FeedPort::class.java)::class)
        // 작업 종류 5 × (수락 1 + 자리 1 × 2) + 조사 1
        assertEquals(16, context.getBean(HikariDataSource::class.java).maximumPoolSize)
        assertEquals(
            0, context.count<JobJoin>() + context.count<KafkaMessageListenerContainer<*, *>>(), "orchestrator 의 구독이 없다",
        )
        assertEquals(1, context.count<NotificationRequests>(), "worker 가 알림을 요청할 수 있어야 한다")
        assertEquals(1, context.count<Productions>(), "worker 도 제작이 유효한지 판정할 수 있어야 한다")
        assertEquals(1 to 0, context.count<FinalVideos>() to context.count<FinalReviews>(), "worker 도 최종 영상 승인이 유효한지 보고, 결정은 API 만 받는다")
        assertEquals(1, context.count<DeadLetterPublisher>())
        assertEquals(
            listOf(FakeProvider::class),
            context.getBeansOfType(ProviderPort::class.java).values.map { (it as MeteredProvider).provider::class },
        )
    }

    /** 사람이 보낸 메시지에 답하는 것은 여전히 API 만 한다. */
    @Test
    fun `worker told to run research asks the text provider and search`() = start(
        "worker", "--PROVIDER_MODE=fake", "--RESEARCH_RUN_ON=worker", "--TEXT_PROVIDER=chatgpt", "--CHATGPT_MODEL=gpt-test-1",
        "--SEARCH_PROVIDER=searxng", "--SEARXNG_URL=http://127.0.0.1:1",
    ).use { context ->
        assertEquals(TextProvider.CHATGPT, context.getBean(TextPort::class.java).provider)
        assertEquals(1, context.count<AnswerStreamer>())
        assertEquals(SearchProvider.SEARXNG, context.getBean(SearchPort::class.java).provider)
        assertEquals(0, context.count<AnswerService>())
        assertTrue(context.getBean(StreamShutdown::class.java).isRunning, "종료할 때 받던 답변을 닫는다")
        assertHandles(
            context,
            DiscoveryHandler::class to "content-foundry.test.job.discovery.v1",
            ResearchHandler::class to "content-foundry.test.job.research.v1",
        )
    }

    /** 원문을 읽지 못하면 조사를 받지 않는다. 다른 작업은 그대로 받고, 조사만 하라고 적었으면 뜨지 않는다. */
    @Test
    fun `worker told to run research without a search only runs other jobs`() {
        val settings = arrayOf("--PROVIDER_MODE=fake", "--RESEARCH_RUN_ON=worker", "--SEARCH_PROVIDER=off")
        start("worker", *settings).use { assertHandles(it, DiscoveryHandler::class to "content-foundry.test.job.discovery.v1") }
        val failure = assertThrows(Exception::class.java) { start("worker", *settings, "--WORKER_TYPES=TOPIC_RESEARCH").close() }
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }.any { "foundry.worker.types" in it.message.orEmpty() }, "$failure",
        )
    }

    /** worker 의 설정이라 다른 역할은 읽지 않는다. */
    @ParameterizedTest
    @CsvSource("worker, off", "worker, ''", "orchestrator, worker", "orchestrator, server")
    fun `other roles never ask the text provider`(role: String, value: String) =
        start(role, "--PROVIDER_MODE=fake", "--RESEARCH_RUN_ON=$value", "--TEXT_PROVIDER=openai").use { context ->
            assertEquals(
                0,
                context.count<TextPort>() + context.count<SearchPort>() + context.count<AnswerStreamer>() +
                    context.count<ResearchHandler>() + context.count<StreamShutdown>(),
            )
        }

    /** 잘못 적은 값을 꺼진 것으로 읽지 않는다. 켰으면 API 와 같은 설정이 필요하다. */
    @ParameterizedTest
    @CsvSource("server, fake, foundry.research.run-on", "worker, chatgpt, foundry.text")
    fun `worker does not start when it cannot tell how to run research`(runOn: String, provider: String, setting: String) {
        val failure = assertThrows(Exception::class.java) {
            start("worker", "--PROVIDER_MODE=fake", "--RESEARCH_RUN_ON=$runOn", "--TEXT_PROVIDER=$provider", "--CHATGPT_MODEL=").close()
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { setting in it.message.orEmpty() }, "$failure")
    }

    /** 저장소가 답하지 않아도 뜬다. */
    @Test
    fun `worker with a storage also makes narration lines and scenes`() =
        start("worker", "--PROVIDER_MODE=fake", *STORAGE.toTypedArray()).use { context ->
            assertEquals(true, context.getBean(ObjectStorage::class.java).enabled)
            assertHandles(
                context,
                DiscoveryHandler::class to "content-foundry.test.job.discovery.v1",
                NarrationLineHandler::class to "content-foundry.test.job.speech.v1",
                SceneAssetHandler::class to "content-foundry.test.job.asset.v1",
            )
        }

    /** 저장소가 없으면 실행기가 있어도 받지 않는다. 명령을 받아 모두 실패로 끝내게 된다. */
    @Test
    fun `worker with a renderer and a storage also renders`(@TempDir renderer: Path) {
        val settings = arrayOf("--PROVIDER_MODE=fake", "--RENDER_WORKER_DIR=$renderer", "--RENDER_WORK_ROOT=${renderer.resolve("jobs")}")
        start("worker", *settings).use { assertHandles(it, DiscoveryHandler::class to "content-foundry.test.job.discovery.v1") }
        start("worker", *settings, *STORAGE.toTypedArray(), "--WORKER_TYPES=RENDER_FINAL").use { context ->
            val container = context.getBean(JobCommandContainers::class.java).containers.single()
            assertEquals(listOf("content-foundry.test.job.render.v1"), container.containerProperties.topics?.toList())
            assertEquals(FinalRenderHandler::class, context.getBean(JobHandlers::class.java).all.single()::class)
        }
    }

    /** 같은 연결로 Flyway 를 돌리는 api 에는 소켓 제한을 두지 않는다. */
    @ParameterizedTest
    @CsvSource("orchestrator, 15", "worker, 15", "api,", "'api,orchestrator',")
    fun `only roles without a migration limit how long a connection waits`(profiles: String, seconds: String?) =
        start(profiles, "--PROVIDER_MODE=fake", "--spring.flyway.enabled=false").use { context ->
            val database = context.getBean(HikariDataSource::class.java)
            assertEquals(seconds, database.dataSourceProperties["socketTimeout"]?.toString())
            assertEquals(seconds?.let { "true" }, database.dataSourceProperties["tcpKeepAlive"]?.toString())
            database.connection.close()
        }

    /** Detail 에는 저장하려던 행의 내용이 있다. 역할별 연결 속성을 더해도 남아 있어야 한다. */
    @ParameterizedTest
    @ValueSource(strings = ["api", "orchestrator", "worker", "cli"])
    fun `no role puts rows of the database into error messages`(role: String) =
        start(role, "--PROVIDER_MODE=fake", "--spring.flyway.enabled=false").use { context ->
            val database = context.getBean(HikariDataSource::class.java)
            assertEquals("false", database.dataSourceProperties["logServerErrorDetail"]?.toString())
        }

    @Test
    fun `cli starts without http, migration, a provider or a token folder`(@TempDir home: Path) {
        val tokenDir = home.resolve("chatgpt")
        start("cli", "--CHATGPT_TOKEN_DIR=$tokenDir").use { context ->
            assertBackground(context)
            assertEquals(0, context.count<ProviderPort>())
            val packages = context.beanDefinitionNames.mapNotNull { context.getType(it)?.packageName }
            assertEquals(emptyList<String>(), packages.filter { "kafka" in it }, "발행, 구독, 작업 실행을 켜지 않는다")
            assertEquals(0, context.count<JobRunner>() + context.count<JobJoin>())
            assertEquals(0, context.count<PushLoop>(), "푸시를 보내지 않는다")
            assertEquals(1, context.count<ChatGptLogin>())
            assertEquals(1, context.count<ChatGptOperator>())
            assertEquals(0, context.count<ChatGptAppSignIn>())
            // 테스트는 임시 폴더를 쓰는 빈으로 바꿔 두므로 앱의 빈을 이름으로 꺼낸다
            val file = context.getBean("credentialFile", CredentialFile::class.java)
            assertEquals(false, Files.exists(tokenDir), "명령을 실행하기 전에는 폴더를 만들지 않는다")
            file.locked(Duration.ofSeconds(5)) {}
            assertTrue(Files.exists(tokenDir))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["api", "orchestrator", "worker"])
    fun `only cli skips the admin check and only api signs in from the app`(role: String) =
        start(role, "--spring.flyway.enabled=false", "--PROVIDER_MODE=fake").use { context ->
            assertEquals(0, context.count<ChatGptLogin>())
            assertEquals(0, context.count<ChatGptOperator>())
            assertEquals(if (role == "api") 1 else 0, context.count<ChatGptAppSignIn>())
            assertEquals(1, context.count<ChatGptAccess>())
        }

    @ParameterizedTest
    @ValueSource(strings = ["api", "orchestrator", "worker", "cli"])
    fun `tests never use the real auth server or token folder`(role: String) =
        start(role, "--spring.flyway.enabled=false", "--PROVIDER_MODE=fake").use { context ->
            assertEquals("127.0.0.1", context.getBean(Endpoints::class.java).token.host)
            context.getBean(TokenFile::class.java).locked(Duration.ofSeconds(5)) {}
            assertTrue(Files.exists(context.getBean(TestTokenDir::class.java).path.resolve("credentials.lock")))
        }

    @Test
    fun `api can use the chatgpt subscription`() =
        start("api", "--TEXT_PROVIDER=chatgpt", "--CHATGPT_MODEL=gpt-test-1", "--spring.flyway.enabled=false").use { context ->
            assertEquals(TextProvider.CHATGPT, context.getBean(TextPort::class.java).provider)
        }

    @ParameterizedTest
    @CsvSource("openai, gpt-test-1", "chatgpt,", "chatgpt, not valid")
    fun `api does not start with an unknown text provider or without a model`(provider: String, model: String?) {
        val failure = assertThrows(Exception::class.java) {
            start("api", "--TEXT_PROVIDER=$provider", "--CHATGPT_MODEL=${model.orEmpty()}", "--spring.flyway.enabled=false").close()
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "foundry.text" in it.message.orEmpty() }, "$failure")
    }

    /** 조사할 handler 가 없는 동안 켜면 작업이 쌓인다. */
    @ParameterizedTest
    @CsvSource("'', false", "false, false", "true, true")
    fun `api accepts research only when it is told to`(value: String, accepted: Boolean) =
        start("api", "--RESEARCH_JOB_ACCEPT=$value", "--spring.flyway.enabled=false").use { context ->
            assertEquals(accepted, context.getBean(ResearchAcceptance::class.java).isOn())
            // backend/.env 에 적은 값과 관계없이, 아무 데도 적지 않으면 꺼져 있다
            val setting = "foundry.research.accept"
            val file = context.environment.propertySources.first { "application.yml" in it.name && it.containsProperty(setting) }
            assertEquals("false", StandardEnvironment().resolvePlaceholders("${file.getProperty(setting)}"))
        }

    /** 잘못 적은 값을 꺼진 것으로 읽지 않는다. */
    @Test
    fun `api does not start when it cannot read whether research is accepted`() {
        val failure = assertThrows(Exception::class.java) {
            start("api", "--RESEARCH_JOB_ACCEPT=yep", "--spring.flyway.enabled=false").close()
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "foundry.research" in it.message.orEmpty() }, "$failure")
    }

    /** 연결을 모르는 worker 가 남아 있을 때 켜면 승인을 잘못 판정한다. 값이 없거나 비어 있으면 꺼져 있다. */
    @ParameterizedTest
    @CsvSource("'', false", "false, false", "true, true")
    fun `api saves claim links only when it is told to`(value: String, enabled: Boolean) =
        start("api", "--CLAIM_LINKS_SAVE_ENABLED=$value", "--spring.flyway.enabled=false").use { context ->
            assertEquals(enabled, context.getBean(ClaimLinkSettings::class.java).saveEnabled)
            val setting = "foundry.claim-links.save-enabled"
            val file = context.environment.propertySources.first { "application.yml" in it.name && it.containsProperty(setting) }
            assertEquals("false", StandardEnvironment().resolvePlaceholders("${file.getProperty(setting)}"))
        }

    /** 접수를 켜는 것은 worker 를 준비한 사람뿐이다. 오타를 꺼짐이나 켜짐으로 읽지 않는다. 다른 역할은 읽지 않는다. */
    @Test
    fun `narration jobs are accepted only when api is told to`() {
        fun accepts(vararg args: String) = start("api", "--spring.flyway.enabled=false", *args).use { context ->
            // start 는 backend/.env 를 덮으려고 빈 값을 넘긴다. 이름이 아예 없을 때의 값은 application.yml 에서 본다
            val written = context.environment.propertySources.mapNotNull { it.getProperty("foundry.narration.jobs-enabled") }
            assertTrue("\${NARRATION_JOBS_ENABLED:false}" in written.map { "$it" }, "$written")
            context.getBean(NarrationJobSettings::class.java).acceptsNew
        }
        assertEquals(false, accepts())
        assertEquals(true, accepts("--NARRATION_JOBS_ENABLED=true"))
        val failure = assertThrows(Exception::class.java) { accepts("--NARRATION_JOBS_ENABLED=ture") }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "foundry.narration" in it.message.orEmpty() }, "$failure")
        start("worker", "--PROVIDER_MODE=fake", "--NARRATION_JOBS_ENABLED=ture").use {
            assertEquals(0, it.count<NarrationJobSettings>())
        }
    }

    /** 장면을 만들지는 접수하는 API 만 정한다. worker 는 접수한 작업을 이 값과 상관없이 실행한다(P3-58). */
    @Test
    fun `scenes are generated only when api is told to`() {
        fun generates(vararg args: String) = start("api", "--spring.flyway.enabled=false", *args).use { context ->
            val written = context.environment.propertySources.mapNotNull { it.getProperty("foundry.first-review.generate") }
            assertTrue("\${FIRST_REVIEW_GENERATE:false}" in written.map { "$it" }, "$written")
            context.getBean(GenerationSwitch::class.java).isOn()
        }
        assertEquals(false, generates())
        assertEquals(true, generates("--FIRST_REVIEW_GENERATE=true"))
        val failure = assertThrows(Exception::class.java) { generates("--FIRST_REVIEW_GENERATE=ture") }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "foundry.first-review" in it.message.orEmpty() }, "$failure")
        start("worker", "--PROVIDER_MODE=fake", "--FIRST_REVIEW_GENERATE=ture").use { assertEquals(0, it.count<GenerationSwitch>()) }
    }

    /** 로그인 설정이 빠졌거나 틀려도 연결을 해제할 수 있어야 한다. */
    @Test
    fun `cli does not need the login settings of the api`(@TempDir home: Path) =
        start("cli,prod", "--AUTH_MFA_REQUIRED=true", "--CHATGPT_TOKEN_DIR=${home.resolve("chatgpt")}").use { context ->
            assertEquals(1, context.count<ChatGptOperator>())
        }

    @Test
    fun `worker does not start with an unknown provider`() {
        assertThrows(Exception::class.java) { start("worker", "--PROVIDER_MODE=openai").close() }
    }

    /** 렌더 프로세스는 합성만 받는다. 비어 있으면 handler 가 있는 종류를 모두 받는다. */
    @ParameterizedTest
    @CsvSource(
        "'', job.discovery.v1=discovery-v1 job.render.v1=render-v1",
        "RENDER_FINAL, job.render.v1=render-v1",
        "'DISCOVERY_RUN,RENDER_FINAL', job.discovery.v1=discovery-v1 job.render.v1=render-v1",
    )
    fun `worker subscribes only to the types it was given`(types: String, subscriptions: String) = start(
        "worker", "--PROVIDER_MODE=fake", "--WORKER_TYPES=$types", handler = RecordingHandler(JobType.RENDER_FINAL),
    ).use { context ->
        val expected = subscriptions.split(' ').map { it.split('=') }
            .associate { (topic, group) -> "content-foundry.test.$group" to listOf("content-foundry.test.$topic") }
        val containers = context.getBean(JobCommandContainers::class.java).containers
        assertEquals(expected, containers.associate { it.groupId to it.containerProperties.topics?.toList() })
        assertEquals(expected.size, context.getBean(JobHandlers::class.java).all.size, "heartbeat 스레드도 이 수로 정한다")
    }

    /** 뜨기만 하고 아무 명령도 받지 않는 worker 를 막는다. */
    @ParameterizedTest
    @ValueSource(strings = ["RENDER_FINAL", "DISCOVERY_RUN,RENDER_FINAL", "TOPIC_RESEARCH", "RENDER", ","])
    fun `worker does not start with a type it cannot run`(types: String) {
        val failure = assertThrows(Exception::class.java) {
            start("worker", "--PROVIDER_MODE=fake", "--WORKER_TYPES=$types").close()
        }
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }.any { "foundry.worker.types" in it.message.orEmpty() }, "$failure",
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["slots=0", "heartbeat-interval=21s", "heartbeat-interval=0s", "lease-ttl=44s"])
    fun `worker does not start with settings that lose leases or commands`(setting: String) {
        val failure = assertThrows(Exception::class.java) {
            start("worker", "--PROVIDER_MODE=fake", "--foundry.worker.$setting").close()
        }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "foundry.worker." in it.message.orEmpty() }, "$failure")
    }

    @ParameterizedTest
    @CsvSource(
        "workr; 모르는 프로필",
        "api,workr; 모르는 프로필",
        "dev; 중 하나가 필요합니다",
        "api,worker; 함께 켤 수 없습니다",
        "orchestrator,worker; 함께 켤 수 없습니다",
        "api,cli; 함께 켤 수 없습니다",
        "worker,cli; 함께 켤 수 없습니다",
        delimiter = ';',
    )
    fun `wrong roles stop before anything else starts`(profiles: String, reason: String) {
        // DB 주소가 틀려도 역할 오류가 먼저 나온다
        val failure = assertThrows(IllegalStateException::class.java) {
            start(profiles, "--PROVIDER_MODE=fake", "--DB_URL=jdbc:h2:tcp://127.0.0.1:1/none").close()
        }
        assertTrue(reason in failure.message.orEmpty(), failure.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "api", "api,orchestrator", "api,prod", "api,dev,prod"])
    fun `bootstrap admin outside dev and test stops before the database`(profiles: String) =
        assertStops(
            "dev 나 test 프로필에서만", profiles,
            "--BOOTSTRAP_ADMIN_LOGIN_ID=local-admin", "--BOOTSTRAP_ADMIN_PASSWORD=${UUID.randomUUID()}",
        )

    @ParameterizedTest
    @ValueSource(strings = ["", "api", "api,prod", "api,dev,prod"])
    fun `insecure cookie outside dev and test stops before the database`(profiles: String) =
        assertStops("AUTH_COOKIE_SECURE", profiles, "--AUTH_COOKIE_SECURE=false")

    @Test
    fun `insecure cookie is allowed in dev`() =
        start("api,dev", "--AUTH_COOKIE_SECURE=false", "--spring.flyway.enabled=false").use {
            assertEquals(false, it.getBean(AuthProperties::class.java).cookieSecure)
        }

    @Test
    fun `incomplete bootstrap admin stops before the database`() {
        val password = "--BOOTSTRAP_ADMIN_PASSWORD=${UUID.randomUUID()}"
        val loginId = "--BOOTSTRAP_ADMIN_LOGIN_ID=local-admin"
        assertStops("BOOTSTRAP_ADMIN_LOGIN_ID", "api,dev", password)
        assertStops("BOOTSTRAP_ADMIN_PASSWORD", "api,dev", loginId)
        assertStops("BOOTSTRAP_ADMIN_PASSWORD", "api,test", loginId, "--BOOTSTRAP_ADMIN_PASSWORD=short")
    }

    @Test
    fun `api starts with a storage that does not answer`() =
        start("api", "--spring.flyway.enabled=false", *STORAGE.toTypedArray()).use {
            assertEquals(true, it.getBean(ObjectStorage::class.java).enabled)
        }

    @ParameterizedTest
    @ValueSource(strings = ["STORAGE_ENDPOINT", "STORAGE_BUCKET", "STORAGE_ACCESS_KEY", "STORAGE_SECRET_KEY"])
    fun `incomplete storage settings stop before the database`(name: String) = listOf("api", "worker").forEach { role ->
        val (one, others) = STORAGE.partition { it.startsWith("--$name=") }
        assertStops("빠진 이름: [$name]", role, "--PROVIDER_MODE=fake", *others.toTypedArray())
        val rest = others.map { it.substringBefore('=').removePrefix("--") }
        assertStops("빠진 이름: $rest", role, "--PROVIDER_MODE=fake", *one.toTypedArray())
    }

    @ParameterizedTest
    @ValueSource(strings = ["orchestrator", "api,orchestrator"])
    fun `push starts only with a complete key`(profiles: String) {
        start(profiles, "--spring.flyway.enabled=false").use { context ->
            assertTrue(context.getBean(PushLoop::class.java).isRunning, "푸시가 꺼져 있어도 정리는 돈다")
        }
        val vapid = TestVapid().settings.map { "--$it" }
        start(profiles, "--spring.flyway.enabled=false", *vapid.toTypedArray()).close()
        vapid.forEach { one ->
            val name = one.substringBefore('=').removePrefix("--")
            assertStops("빠진 이름: [$name]", profiles, *(vapid - one).toTypedArray())
            val rest = (vapid - one).map { it.substringBefore('=').removePrefix("--") }
            assertStops("빠진 이름: $rest", profiles, one)
        }
    }

    @Test
    fun `broken push keys stop before the database`() {
        val (vapid, other) = List(2) { TestVapid() }
        fun assertPushStops(reason: String, publicKey: String, privateKey: String, subject: String) = assertStops(
            reason, "orchestrator",
            "--PUSH_VAPID_PUBLIC_KEY=$publicKey", "--PUSH_VAPID_PRIVATE_KEY=$privateKey", "--PUSH_VAPID_SUBJECT=$subject",
        )
        assertPushStops("한 쌍이 아닙니다", vapid.publicKey, other.privateKey, vapid.subject)
        assertPushStops("PUSH_VAPID_PUBLIC_KEY 는", vapid.publicKey.dropLast(1), vapid.privateKey, vapid.subject)
        assertPushStops("PUSH_VAPID_PUBLIC_KEY 는", offCurve(vapid.publicKey), vapid.privateKey, vapid.subject)
        assertPushStops("PUSH_VAPID_PRIVATE_KEY 는", vapid.publicKey, "A".repeat(43), vapid.subject)
        assertPushStops("PUSH_VAPID_PRIVATE_KEY 는", vapid.publicKey, vapid.privateKey + "=", vapid.subject)
        assertPushStops("PUSH_VAPID_SUBJECT 는", vapid.publicKey, vapid.privateKey, "ops@example.invalid")
        // API 는 공개 키만 읽는다
        assertStops("PUSH_VAPID_PUBLIC_KEY 는", "api", "--PUSH_VAPID_PUBLIC_KEY=${offCurve(vapid.publicKey)}")
    }

    /** 전송이 겹치지 않게 하는 값이다. */
    @Test
    fun `push claim must outlast the request`() {
        val failure = assertThrows(Exception::class.java) { start("orchestrator", "--foundry.push.claim-ttl=29s").close() }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { "claim-ttl" in it.message.orEmpty() }, "$failure")
    }

    /** 자기를 가리키는 값은 읽기만 해도 실패한다. */
    @ParameterizedTest
    @ValueSource(strings = ["broken", "\${PUSH_VAPID_PRIVATE_KEY}"])
    fun `api does not read the private key`(privateKey: String) {
        val vapid = listOf("--PUSH_VAPID_PUBLIC_KEY=${TestVapid().publicKey}", "--PUSH_VAPID_PRIVATE_KEY=$privateKey")
        start("api", "--spring.flyway.enabled=false", *vapid.toTypedArray()).use {
            assertEquals(0, it.count<PushLoop>())
            assertNotNull(it.getBean(PushKeys::class.java).serverKey)
        }
    }

    @Test
    fun `worker does not read push keys`() {
        val broken = listOf("--PUSH_VAPID_PUBLIC_KEY=broken", "--PUSH_VAPID_PRIVATE_KEY=broken")
        start("worker", "--PROVIDER_MODE=fake", *broken.toTypedArray()).use { assertEquals(0, it.count<PushLoop>()) }
    }

    @Test
    fun `youtube connection is off until every setting is given`() {
        fun enabled(vararg args: String) = start("api", "--spring.flyway.enabled=false", *args).use { context ->
            context.getBean(YouTubeProperties::class.java).enabled
        }
        assertEquals(false, enabled())
        assertEquals(true, enabled(*YOUTUBE.toTypedArray()))
        assertEquals(true, enabled(*YOUTUBE.toTypedArray(), "--YOUTUBE_TOKEN_PREVIOUS_KEYS=${randomMfaKey()},${randomMfaKey()}"))
        YOUTUBE.forEach { one ->
            val name = one.substringBefore('=').removePrefix("--")
            assertStops("빠진 이름: [$name]", "api", *(YOUTUBE - one).toTypedArray())
            val rest = (YOUTUBE - one).map { it.substringBefore('=').removePrefix("--") }
            assertStops("빠진 이름: $rest", "api", one)
        }
    }

    @Test
    fun `tests never use the real google server`() =
        start("api", "--spring.flyway.enabled=false", *YOUTUBE.toTypedArray()).use { context ->
            val endpoints = context.getBean(GoogleEndpoints::class.java)
            listOf(endpoints.authorize, endpoints.token, endpoints.revoke, endpoints.myChannels)
                .forEach { assertEquals("127.0.0.1", it.host) }
        }

    @Test
    fun `broken youtube settings stop before the database`() {
        fun assertYouTubeStops(vararg changes: String) {
            val merged = (YOUTUBE + changes).associateBy { it.substringBefore('=') }.values.toTypedArray()
            assertStops(changes.single().substringBefore('=').removePrefix("--") + " ", "api", *merged)
        }
        listOf(
            "http://studio.example.test/api/v1/oauth/google/callback", "https://studio.example.test/api/v1/oauth/google/callback/",
            "https://studio.example.test/callback", "https://studio.example.test/api/v1/oauth/google/callback?next=1",
            "https://studio.example.test/api/v1/oauth/google/callback#x", "https://user@studio.example.test/api/v1/oauth/google/callback",
            "HTTPS://studio.example.test/api/v1/oauth/google/callback", "/api/v1/oauth/google/callback", "not a uri",
        ).forEach { assertYouTubeStops("--YOUTUBE_OAUTH_REDIRECT_URI=$it") }
        val short = Base64.getEncoder().encodeToString(ByteArray(31) { 7 })
        listOf("YOUTUBE_TOKEN_ENCRYPTION_KEY", "YOUTUBE_TOKEN_PREVIOUS_KEYS").forEach { name ->
            listOf(short, "not base64: ${UUID.randomUUID()}").forEach { assertYouTubeStops("--$name=$it") }
        }
        val current = YOUTUBE.single { "TOKEN_ENCRYPTION_KEY" in it }.substringAfter('=')
        assertYouTubeStops("--YOUTUBE_TOKEN_PREVIOUS_KEYS=${randomMfaKey()},$current")
        assertStops("YOUTUBE_TOKEN_PREVIOUS_KEYS 는", "api", "--YOUTUBE_TOKEN_PREVIOUS_KEYS=${randomMfaKey()}")
    }

    /** 부르는 곳이 없는 역할은 client secret 과 토큰 키를 읽지 않는다. 자기를 가리키는 값은 읽기만 해도 실패한다. */
    @ParameterizedTest
    @ValueSource(strings = ["orchestrator", "worker"])
    fun `only api reads youtube settings`(role: String) = start(
        role, "--PROVIDER_MODE=fake", "--YOUTUBE_OAUTH_CLIENT_SECRET=\${YOUTUBE_OAUTH_CLIENT_SECRET}",
        "--YOUTUBE_TOKEN_ENCRYPTION_KEY=\${YOUTUBE_TOKEN_ENCRYPTION_KEY}",
    ).use { assertEquals(0, it.count<YouTubeProperties>() + it.count<TokenCipher>()) }

    @ParameterizedTest
    @ValueSource(strings = ["api,prod", "api,dev,prod"])
    fun `prod needs two step login`(profiles: String) = assertStops("AUTH_MFA_REQUIRED", profiles)

    @ParameterizedTest
    @ValueSource(strings = ["", "api", "api,dev", "api,prod"])
    fun `required two step login needs a key`(profiles: String) =
        assertStops("AUTH_MFA_ENCRYPTION_KEY 가 필요", profiles, "--AUTH_MFA_REQUIRED=true")

    @Test
    fun `broken encryption key stops even when it is not required`() {
        val short = Base64.getEncoder().encodeToString(UUID.randomUUID().toString().toByteArray().copyOf(31))
        listOf("not base64: ${UUID.randomUUID()}", short, randomMfaKey().trimEnd('=') + "=x").forEach {
            assertStops("32바이트", "api,dev", "--AUTH_MFA_ENCRYPTION_KEY=$it")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["0.0.0.0/0", "::/0", "10.0.0.0", "10.0.0.0/33", "proxy.example/24", "10.0.0.0/8,x"])
    fun `trusted proxies must be narrow address ranges`(proxies: String) =
        assertStops("AUTH_TRUSTED_PROXIES", "api,dev", "--AUTH_TRUSTED_PROXIES=$proxies")

    @Test
    fun `prod starts with two step login and a key`() = start(
        "api,prod", "--AUTH_MFA_REQUIRED=true", "--AUTH_MFA_ENCRYPTION_KEY=${randomMfaKey()}",
        "--AUTH_TRUSTED_PROXIES=10.0.0.0/8, 2001:db8::/32", "--spring.flyway.enabled=false",
    ).use {
        val properties = it.getBean(AuthProperties::class.java)
        assertEquals(true, properties.mfa.required)
        assertEquals(listOf("10.0.0.0/8", "2001:db8::/32"), properties.trustedProxies)
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `prod can opt out of two step login only by name`(output: CapturedOutput) = start(
        "api,prod", "--AUTH_MFA_REQUIRED=false", "--AUTH_MFA_OPTIONAL_IN_PROD=true",
        "--AUTH_MFA_ENCRYPTION_KEY=${randomMfaKey()}", "--spring.flyway.enabled=false",
    ).use {
        assertEquals(false, it.getBean(AuthProperties::class.java).mfa.required)
        assertTrue("2단계 인증이 필수가 아닙니다" in output.out)
    }

    @ParameterizedTest
    @CsvSource("api, true", "'api,dev', false")
    @ExtendWith(OutputCaptureExtension::class)
    fun `optional two step login is warned about outside dev and test`(
        profiles: String,
        warned: Boolean,
        output: CapturedOutput,
    ) = start(profiles, "--spring.flyway.enabled=false").use {
        assertEquals(warned, "2단계 인증이 필수가 아닙니다" in output.out)
    }

    /** DB 주소가 틀려도 설정 오류가 먼저 나온다. 메시지에 비밀번호와 키가 없어야 한다. */
    private fun assertStops(reason: String, profiles: String, vararg args: String) {
        val failure = assertThrows(IllegalStateException::class.java) {
            start(profiles, "--DB_URL=jdbc:h2:tcp://127.0.0.1:1/none", *args).close()
        }
        assertTrue(reason in failure.message.orEmpty(), failure.message)
        args.filter { "PASSWORD" in it || "KEY" in it || "SECRET" in it }.map { it.substringAfter('=') }.forEach {
            assertEquals(false, it in failure.message.orEmpty())
        }
    }

    /** 등록된 작업 코드와 구독이 정확히 [expected] 다. */
    private fun assertHandles(context: ConfigurableApplicationContext, vararg expected: Pair<KClass<*>, String>) {
        assertEquals(expected.map { it.first }.toSet(), context.getBeansOfType(JobHandler::class.java).values.map { it::class }.toSet())
        assertEquals(
            expected.map { listOf(it.second) }.toSet(),
            context.getBean(JobCommandContainers::class.java).containers.map { it.containerProperties.topics?.toList() }.toSet(),
        )
        assertEquals(expected.size, context.getBean(JobCommandContainers::class.java).containers.size)
    }

    private fun assertBackground(context: ConfigurableApplicationContext, storages: Int = 0) {
        assertEquals(false, context is WebApplicationContext)
        assertEquals(0, context.count<SecurityFilterChain>())
        assertEquals(0, context.count<Flyway>(), "migration 은 API 만 실행한다")
        assertEquals(storages, context.count<ObjectStorage>())
        assertEquals(0, context.count<TempUploadSweeper>())
        assertEquals(0, context.count<TextPort>() + context.count<AnswerService>(), "GPT 대화는 API 만 한다")
        // 예약 작업이 있으면 할 일이 없는 역할이 끝나지 않는다
        assertEquals(0, context.count<ScheduledAnnotationBeanPostProcessor>())
    }

    private inline fun <reified T : Any> ConfigurableApplicationContext.count() =
        getBeanNamesForType(T::class.java).size

    private companion object {
        val STORAGE = listOf(
            "--STORAGE_ENDPOINT=http://127.0.0.1:1",
            "--STORAGE_BUCKET=content-foundry-test",
            "--STORAGE_ACCESS_KEY=${UUID.randomUUID()}",
            "--STORAGE_SECRET_KEY=${UUID.randomUUID()}",
        )
        val YOUTUBE = listOf(
            "--YOUTUBE_OAUTH_CLIENT_ID=client-${UUID.randomUUID()}",
            "--YOUTUBE_OAUTH_CLIENT_SECRET=${UUID.randomUUID()}",
            "--YOUTUBE_OAUTH_REDIRECT_URI=http://127.0.0.1:3000/api/v1/oauth/google/callback",
            "--YOUTUBE_TOKEN_ENCRYPTION_KEY=${randomMfaKey()}",
        )
    }
}

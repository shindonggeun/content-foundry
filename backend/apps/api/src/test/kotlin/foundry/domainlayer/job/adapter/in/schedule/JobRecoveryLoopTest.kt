package foundry.domainlayer.job.adapter.`in`.schedule

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import foundry.domainlayer.job.adapter.out.metrics.JobMetrics
import foundry.domainlayer.job.application.port.out.AutoPauseCauses
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.PauseTransition
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.AutoPause
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.domain.model.AutoPauseCause
import foundry.domainlayer.job.domain.model.AutoPauseReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.audit.AuditStore
import foundry.support.FakeAuditStore
import foundry.support.eventually
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.ClassPathResource
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val DUE = "releaseDueRetries"
private const val EXPIRED = "reclaimExpired"
private const val WAITING = "releaseWaiting"
private val OFTEN = Duration.ofMillis(10)
private val NEVER = Duration.ofDays(1)

/** 스캔을 부르는 주기와 순서. 스캔이 바꾸는 것은 JobRecoveryPostgresTest 가 본다. */
@ExtendWith(OutputCaptureExtension::class)
class JobRecoveryLoopTest {
    /** 부른 스캔의 이름. 순서대로다. */
    private val calls = CopyOnWriteArrayList<String>()
    private var grace: Duration? = null
    private var refusing = false
    private val paused = CopyOnWriteArrayList<UUID>()
    private val outbox = proxy<OutboxStore> { _, _ -> check(!refusing) { "outbox is down" } }
    private val registry = SimpleMeterRegistry()

    /** 하나가 계속 실패해도 나머지를 막지 않고, DB 가 끊겼다 돌아와도 계속 돈다. */
    @Test
    fun `a failed round ends neither the loop nor the other scans`() {
        val loop = started(pollInterval = OFTEN, joinInterval = OFTEN) { error("database is down") }
        eventually { listOf(DUE, EXPIRED, WAITING).all { scan -> calls.count { it == scan } >= 3 } }
        assertTrue(loop.isRunning)
        loop.stop()
        assertFalse(loop.isRunning)
    }

    /** 긴 제출을 기다리다 시간을 넘긴 채널이 있어도 복구는 돌고, 순서를 섞어 다른 채널도 정지한다. */
    @Test
    fun `a channel that cannot be paused holds back neither recovery nor other channels`(output: CapturedOutput) {
        val (stuck, other) = List(2) { AutoPauseCause(UUID.randomUUID(), AutoPauseReason.UNRESOLVED_RESULTS, 3) }
        val tried = CopyOnWriteArrayList<UUID>()
        val causes = proxy<AutoPauseCauses> { name, args ->
            if (name == "findAll") listOf(stuck, other).filterNot { it.channelId in paused } else listOf(stuck, other).find { it.channelId == args[0] }
        }
        val pauses = proxy<ProductionPauseStore> { name, args ->
            when (name) {
                "holdChannel" -> true
                "lockChange" -> {
                    val channel = (args[0] as ProductionPause.Channel).id
                    tried += channel
                    check(channel != stuck.channelId) { "lock timeout" }
                }
                else -> PauseTransition(UUID.randomUUID(), 1).also { paused += (args[0] as ProductionPause.Channel).id }
            }
        }
        val loop = started(OFTEN, NEVER, AutoPause(causes, pauses, FakeAuditStore()))
        eventually { tried.count { it == stuck.channelId } >= 5 && other.channelId in paused && calls.count { it == EXPIRED } >= 3 }
        loop.stop()
        assertEquals(1, tried.count { it == other.channelId })
        assertEquals(1, output.all.lines().count { "자동 제작을 정지했습니다 channelId=${other.channelId} reason=UNRESOLVED_RESULTS" in it })
    }

    /** 결합 스캔은 jobs 를 모두 읽는다. 주기가 뒤바뀌면 5초마다 읽고, 재시도는 1분씩 늦는다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `each scan follows its own interval`(polling: Boolean) {
        val loop = if (polling) started(OFTEN, NEVER) else started(NEVER, OFTEN)
        eventually { calls.size >= 10 }
        loop.stop()
        assertEquals(if (polling) setOf(DUE, EXPIRED) else setOf(WAITING), calls.toSet())
    }

    /** 두 스캔의 주기가 같아, 다음 주기를 기다렸다면 다른 스캔이 먼저 온다. */
    @Test
    fun `a full batch is followed by the next one without waiting`() {
        val full = List(JobRecovery.BATCH_SIZE) { job() }
        val loop = started(OFTEN, NEVER) { if (calls.size <= 2) full else full.drop(1) }
        eventually { calls.size >= 4 }
        loop.stop()
        assertEquals(listOf(DUE, DUE, DUE, EXPIRED), calls.take(4))
    }

    /** 작업을 바꾼 뒤 outbox 에서 실패하면 묶음이 되돌아가므로 세지 않는다. 열린 결합은 재시도가 아니다. */
    @Test
    fun `retries and reclaimed leases are counted where they are committed`() {
        // 출력의 모양은 먼저 돈 시험이 로그 설정을 바꿨는지에 따라 다르다
        val logger = LoggerFactory.getLogger(JobRecoveryLoop::class.java) as Logger
        val logs = ListAppender<ILoggingEvent>().apply { start() }.also(logger::addAppender)
        val loop = started(OFTEN, OFTEN) {
            refusing = calls.size in 4..6
            if (calls.size <= 6) listOf(job()) else emptyList()
        }
        eventually { calls.size >= 7 }
        loop.stop()
        logger.detachAppender(logs)
        val seen = calls.take(3)
        assertEquals(seen.count { it == DUE }.toDouble(), registry.get("foundry.job.retries").tag("job_type", "discovery_run").counter().count())
        assertEquals(
            seen.count { it == EXPIRED }.toDouble(),
            registry.get("foundry.job.lease.reclaimed").tags("job_type", "discovery_run", "result", "ready").counter().count(),
        )
        val lines = logs.list.filter { "을 처리했습니다" in it.formattedMessage }
        assertEquals(3, lines.size)
        assertTrue(lines.all { it.mdcPropertyMap["traceId"] == "trace" && "jobId" in it.mdcPropertyMap && "status=READY generation=2" in it.formattedMessage }, "$lines")
    }

    @Test
    fun `the application uses the documented intervals`() {
        // 개발자의 backend/.env 가 섞이지 않도록 application.yml 의 값만 꺼내 쓴다
        val settings = YamlPropertySourceLoader().load("application", ClassPathResource("application.yml"))
            .filterIsInstance<EnumerablePropertySource<*>>()
            .flatMap { source -> source.propertyNames.filter { it.startsWith("foundry.recovery.") }.map { "$it=${source.getProperty(it)}" } }
        ApplicationContextRunner()
            .withUserConfiguration(RecoveryConfig::class.java)
            .withPropertyValues("spring.profiles.active=orchestrator", *settings.toTypedArray())
            .withBean(JobStore::class.java, { jobs { emptyList() } })
            .withBean(OutboxStore::class.java, { outbox })
            .withBean(JobMetrics::class.java, { JobMetrics(registry) })
            .withBean(AutoPauseCauses::class.java, { noCauses })
            .withBean(ProductionPauseStore::class.java, { proxy { name, _ -> error(name) } })
            .withBean(AuditStore::class.java, { FakeAuditStore() })
            .run { context ->
                val used = context.getBean(RecoverySettings::class.java)
                assertEquals(
                    listOf(Duration.ofSeconds(5), Duration.ofSeconds(60), Duration.ofMinutes(5)),
                    listOf(used.pollInterval, used.joinInterval, used.joinGrace),
                )
                context.getBean(JobRecovery::class.java).releaseWaiting()
                assertEquals(Duration.ofMinutes(5), grace)
            }
    }

    private val noCauses = proxy<AutoPauseCauses> { _, _ -> emptyList<AutoPauseCause>() }

    private fun started(
        pollInterval: Duration, joinInterval: Duration,
        autoPause: AutoPause = AutoPause(noCauses, proxy { name, _ -> error(name) }, FakeAuditStore()),
        scan: () -> List<Job> = { emptyList() },
    ) = JobRecoveryLoop(
        JobRecovery(jobs(scan), outbox, Duration.ZERO),
        autoPause,
        RecoverySettings(pollInterval, joinInterval, Duration.ZERO),
        JobMetrics(registry),
    ).apply { start() }

    private fun jobs(scan: () -> List<Job>) = proxy<JobStore> { name, args ->
        calls += name
        if (name == WAITING) grace = args.first() as Duration
        scan()
    }

    private inline fun <reified T> proxy(crossinline call: (String, List<Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args.orEmpty().toList()).takeIf { it != Unit }
        } as T

    private fun job() = Job(
        UUID.randomUUID(), UUID.randomUUID(), subjectVersion = 0, JobType.DISCOVERY_RUN, JobStatus.READY,
        dispatchGeneration = 2, nextRunAt = Instant.EPOCH, lastErrorCode = null, traceId = "trace",
        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
    )
}

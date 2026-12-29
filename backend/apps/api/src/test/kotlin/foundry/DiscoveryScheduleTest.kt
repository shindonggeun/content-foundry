package foundry

import foundry.application.discovery.DiscoveryRunStore
import foundry.application.discovery.DiscoverySchedule
import foundry.application.discovery.dueDate
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.support.FakeConnectionStore
import foundry.support.defaultSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.transaction.support.TransactionOperations
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/** 예약 시각과 동의(ADR-039, ADR-060). 접수는 [DiscoveryRunPostgresTest] 가 본다. P2-20 */
class DiscoveryScheduleTest {
    @ParameterizedTest
    @CsvSource(
        // 서울. 정각부터 6시간까지다
        "07:00, Asia/Seoul, 2026-06-01T07:00:00+09:00, 2026-06-01",
        "07:00, Asia/Seoul, 2026-06-01T13:00:00+09:00, 2026-06-01",
        "07:00, Asia/Seoul, 2026-06-01T13:00:01+09:00,",
        "07:00, Asia/Seoul, 2026-06-01T06:59:59+09:00,",
        // 자정 앞의 예약은 다음 날에도 전날의 것이다
        "23:30, Asia/Seoul, 2026-06-02T01:00:00+09:00, 2026-06-01",
        "23:30, Asia/Seoul, 2026-06-02T06:00:00+09:00,",
        "00:00, Asia/Seoul, 2026-06-02T00:00:00+09:00, 2026-06-02",
        // 뉴욕. 02:30 이 없는 날에는 03:30 이고, 01:30 이 두 번 오는 날에는 앞의 것이다
        "02:30, America/New_York, 2026-03-08T03:29:59-04:00,",
        "02:30, America/New_York, 2026-03-08T03:30:00-04:00, 2026-03-08",
        "01:30, America/New_York, 2026-11-01T01:30:00-04:00, 2026-11-01",
        "01:30, America/New_York, 2026-11-01T06:30:00-05:00, 2026-11-01",
        "01:30, America/New_York, 2026-11-01T06:30:01-05:00,",
        // 자정이 없는 날에는 01:00 이다
        "00:00, America/Santiago, 2026-09-06T01:00:00-03:00, 2026-09-06",
    )
    fun `a run starts within six hours of its local time`(time: LocalTime, zone: ZoneId, now: String, date: LocalDate?) =
        assertEquals(date, dueDate(time, zone, Instant.parse(now)))

    /** 동의를 거두면 다음 주기부터 접수하지 않고, 채널과 날짜마다 한 번만 알린다. P2-20 */
    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `nothing starts without a connection whose owner agreed`(output: CapturedOutput) {
        val connections = FakeConnectionStore()
        val connection = UUID.randomUUID()
        val clock = MovableClock(Instant.parse("2026-06-01T07:00:00Z"))
        val claimed = mutableListOf<LocalDate>()
        val schedule = schedule(connections, clock, claimed)
        fun messages() = output.out.lines().count { "동의한 ChatGPT 연결이 없어" in it }

        repeat(3) { schedule.startDue() }
        connections.connect(connection, UUID.randomUUID())
        schedule.startDue()
        assertEquals(1, messages(), output.out)

        connections.consentToScheduledUse(connection)
        connections.ownerActive = false
        schedule.startDue()
        assertEquals(emptyList<LocalDate>(), claimed)

        connections.ownerActive = true
        schedule.startDue()
        assertEquals(listOf(LocalDate.parse("2026-06-01")), claimed)

        connections.disconnect(connection, RemoteRevocation.CONFIRMED)
        clock.now = Instant.parse("2026-06-02T07:00:00Z")
        repeat(2) { schedule.startDue() }
        assertEquals(1, claimed.size)
        assertEquals(2, messages(), output.out)
    }

    /** 다시 로그인해야 하는 연결은 동의가 남아 있어도 쓰지 않는다. */
    @Test
    fun `a connection that needs a new login starts nothing`() {
        val claimed = mutableListOf<LocalDate>()
        val stale = ProviderConnection(
            UUID.randomUUID(), ConnectionStatus.RELOGIN_REQUIRED, UUID.randomUUID(), ownerActive = true, Instant.EPOCH,
            lastRefreshedAt = null, scheduledUseConsentedAt = Instant.EPOCH, remoteRevocation = null,
        )
        val connections = proxy<ConnectionStore> { stale }
        schedule(connections, MovableClock(Instant.parse("2026-06-01T07:00:00Z")), claimed).startDue()
        assertEquals(emptyList<LocalDate>(), claimed)
    }

    /** 채널 하나가 매일 07:00(UTC)에 찾는다. 날짜를 잡으려 하면 [claimed] 에 적고 이미 잡힌 것으로 답한다. */
    private fun schedule(connections: ConnectionStore, clock: Clock, claimed: MutableList<LocalDate>): DiscoverySchedule {
        val values = defaultSettings.copy(discoveryTime = LocalTime.of(7, 0))
        val settings = ProductionSettings(UUID.randomUUID(), 1, values, "UTC", usingDefaults = false, Instant.EPOCH)
        val runs = proxy<DiscoveryRunStore> { args ->
            if (args.size == 3) claimed += args.last() as LocalDate
            false
        }
        return DiscoverySchedule(
            proxy<ProductionSettingsStore> { listOf(settings) }, connections, runs, proxy<JobStore> { error("쓰지 않는다") },
            proxy<OutboxStore> { error("쓰지 않는다") }, TransactionOperations.withoutTransaction(), clock,
        )
    }

    private inline fun <reified T> proxy(crossinline answer: (List<Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, _, args -> answer(args.orEmpty().toList()) } as T

    private class MovableClock(var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = error("쓰지 않는다")
    }
}

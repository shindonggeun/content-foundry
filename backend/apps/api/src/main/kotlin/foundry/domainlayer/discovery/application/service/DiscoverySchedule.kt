package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionSettings
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.appendCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

/** `jobs.input` 의 이름. 이 값이 있는 작업만 소재를 고른다. */
internal const val SCHEDULED_DATE = "scheduledDate"

private val LATEST_START = Duration.ofHours(6)

/** 시각이 지난 채널의 수집을 접수한다. 여러 프로세스가 함께 불러도 채널의 하루에 하나만 생긴다. */
class DiscoverySchedule(
    private val settings: ProductionSettingsStore,
    private val connections: ConnectionStore,
    private val runs: DiscoveryRunStore,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 동의가 없어 건너뛴 것을 이미 알린 채널과 날짜. */
    private val refused = mutableSetOf<Pair<UUID, LocalDate>>()

    fun startDue() {
        val now = clock.instant()
        val due = settings.findWithDiscoveryTime()
            .mapNotNull { channel -> channel.dueDate(now)?.let { channel.channelId to it } }
            .filterNot { (channelId, date) -> runs.exists(channelId, date) }
        refused.retainAll(due.toSet())
        if (due.isEmpty()) return
        if (!scheduledUseAllowed()) {
            due.filter(refused::add).forEach { (channelId, date) ->
                log.info("예약 작업에 동의한 ChatGPT 연결이 없어 소재를 찾지 않습니다 channelId={} date={}", channelId, date)
            }
            return
        }
        due.forEach { (channelId, date) ->
            try {
                transactions.executeWithoutResult { start(channelId, date) }
            } catch (failure: RuntimeException) {
                log.warn("소재 수집을 접수하지 못했습니다. 다음 주기에 다시 합니다 channelId={} cause={}", channelId, failure.kinds())
            }
        }
    }

    /** 수집은 구독을 쓰지 않지만 사람 없이 도는 일을 켜고 끄는 자리를 하나로 둔다(ADR-060). 토큰은 읽지 않는다. */
    private fun scheduledUseAllowed(): Boolean = connections.find()?.allowsScheduledUse == true

    /** 실행을 먼저 넣어 날짜를 잡는다. 동시에 접수한 쪽은 여기서 기다렸다가 아무것도 만들지 않는다. */
    private fun start(channelId: UUID, date: LocalDate) {
        val id = UUID.randomUUID()
        if (!runs.insert(id, channelId, date)) return
        val job = jobs.insertReady(
            NewJob(id, channelId, JobType.DISCOVERY_RUN, mapOf(SCHEDULED_DATE to "$date"), traceId = "$id"),
        )
        outbox.appendCommand(job)
        log.info("예약한 소재 수집을 접수했습니다 channelId={} date={} jobId={}", channelId, date, id)
    }
}

private fun ProductionSettings.dueDate(now: Instant) =
    values.discoveryTime?.let { dueDate(it, ZoneId.of(zoneId), now) }

/** [date] 의 예약을 이제 실행하지 않는다. 그 뒤의 예약이 이미 됐거나 예약 시각을 지웠다. */
internal fun ProductionSettings.outdated(date: LocalDate, now: Instant): Boolean =
    values.discoveryTime == null || dueDate(now)?.let { it > date } == true

/** 지난 것 가운데 가장 최근 예약의 날짜. [LATEST_START] 보다 오래됐으면 null. 자정 가까운 시각은 다음 날에 시작할 수 있다. */
internal fun dueDate(time: LocalTime, zone: ZoneId, now: Instant): LocalDate? {
    val today = now.atZone(zone).toLocalDate()
    return listOf(today, today.minusDays(1)).firstNotNullOfOrNull { date ->
        // 서머타임으로 없는 시각은 건너뛴 만큼 뒤로 밀리고, 두 번 오는 시각은 앞의 것이다(ADR-039)
        val at = ZonedDateTime.of(date, time, zone).toInstant()
        if (at.isAfter(now)) null else date to at
    }?.takeIf { (_, at) -> Duration.between(at, now) <= LATEST_START }?.first
}

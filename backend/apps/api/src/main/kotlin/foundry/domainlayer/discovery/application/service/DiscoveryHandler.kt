package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.discovery.application.port.out.FeedItem
import foundry.domainlayer.discovery.application.port.out.FeedOutcome
import foundry.domainlayer.discovery.application.port.out.FeedPort
import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.application.port.out.TopicSourceStore
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.PickOutcome
import foundry.domainlayer.discovery.domain.model.SignalKind
import foundry.domainlayer.discovery.domain.model.TopicSource
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.global.error.kinds
import foundry.global.hash.stableHash
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.LocalDate

/** 확인을 기다리는 것이 이만큼이면 새 소재를 고르지 않는다. */
private const val MAX_WAITING = 3

private val AWAITING_PERSON =
    setOf(ContentState.AWAITING_SCRIPT_REVIEW, ContentState.REVIEW_REQUIRED, ContentState.PUBLISH_APPROVAL_REQUIRED)

/** 출처마다 최근 항목 이만큼만 본다. */
private const val MAX_ITEMS = 30

/**
 * 등록한 출처를 읽어 후보로 묶고, 예약한 작업이면 오늘의 소재를 골라 그 조사까지 시작한다([ScheduledResearch]).
 *
 * 출처마다 커밋한다. 다시 실행하면 이미 읽은 출처를 건너뛰고, 고르기는 실행 하나에 한 번만 커밋된다.
 */
class DiscoveryHandler(
    private val sources: TopicSourceStore,
    private val runs: DiscoveryRunStore,
    private val candidates: TopicCandidateStore,
    private val recorder: CandidateRecorder,
    private val topics: TopicStore,
    private val settings: ProductionSettingsStore,
    private val research: ScheduledResearch,
    private val feeds: FeedPort,
    private val completion: JobCompletion,
    private val transactions: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val type = JobType.DISCOVERY_RUN

    override fun run(job: AcceptedJob, lease: Lease) {
        val read = runs.findReadSources(job.id)
        for (source in sources.findActive(job.channelId).filter { it.id !in read }) {
            if (lease.lost) return
            val outcome = read(source)
            if (!whileLeased(job) { save(job, source, outcome) }) return
        }
        if (SCHEDULED_DATE in job.input) whileLeased(job) { pick(job) }
    }

    /**
     * lease 를 아직 가졌을 때만 [write] 를 커밋한다. 작업 행을 커밋까지 잠그므로 그 사이 회수되거나 취소되지 않는다.
     * 잃었으면 쓰지 않고 false. heartbeat 를 새 트랜잭션으로 부르면 잠금이 먼저 풀린다.
     */
    private fun whileLeased(job: AcceptedJob, write: () -> Unit): Boolean {
        // 종료 중이면 lease 는 남아 있지만, 끊긴 읽기가 실패로 저장되고 모자란 후보로 고르게 된다
        if (Thread.currentThread().isInterrupted) return false
        return transactions.execute {
            completion.heartbeat(job).also { held -> if (held) write() else it.setRollbackOnly() }
        }
    }

    /** 예상하지 못한 예외도 이 출처의 실패로 끝낸다. 하나 때문에 나머지를 읽지 못하면 안 된다. */
    private fun read(source: TopicSource): FeedOutcome {
        val outcome = try {
            feeds.read(source.url)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            log.warn("출처를 읽다가 실패했습니다 sourceId={} cause={}", source.id, failure.kinds())
            FeedOutcome.Failed("FEED_READ_FAILED")
        }
        if (outcome is FeedOutcome.Failed) log.info("출처를 읽지 못했습니다 sourceId={} code={}", source.id, outcome.code)
        return outcome
    }

    private fun save(job: AcceptedJob, source: TopicSource, outcome: FeedOutcome) = when (outcome) {
        is FeedOutcome.Failed -> runs.saveFailure(job.channelId, job.id, source.id, outcome.code)
        is FeedOutcome.Read -> {
            val items = outcome.items.take(MAX_ITEMS).associateBy { stableHash("item-v1", it.id) }
            // 후보보다 먼저 거른다. 이미 본 항목의 제목이 바뀌면 신호 없는 후보가 생긴다
            val known = candidates.knownItems(job.channelId, source.id, items.keys)
            recorder.record(job.channelId, (items - known).map { (hash, item) -> item.toSignal(source, hash) })
            runs.saveRead(job.channelId, job.id, source.id, items.size)
        }
    }

    private fun FeedItem.toSignal(source: TopicSource, hash: String) = NewSignal(
        SignalKind.RSS, title, link = link, publishedAt = publishedAt, sourceId = source.id, itemHash = hash,
    )

    private fun pick(job: AcceptedJob) {
        val run = runs.lock(job.id)
        if (run.outcome != null) return
        val current = checkNotNull(settings.findCurrent(job.channelId))
        // 정지한 동안에는 다음 예약의 실행 행이 생기지 않아 행만 봐서는 밀린 것을 모른다
        val outdated = run.superseded || current.outdated(LocalDate.parse(job.input.getValue(SCHEDULED_DATE)), clock.instant())
        if (outdated) return runs.finish(run.id, PickOutcome.SUPERSEDED, waitingCount = null)
        val waiting = candidates.countWaiting(job.channelId, AWAITING_PERSON)
        val room = minOf(current.values.dailyTopicCount, MAX_WAITING - waiting)
        if (room <= 0) return runs.finish(run.id, PickOutcome.WAITING_LIMIT, waiting)
        val best = candidates.findTopOpen(job.channelId, room)
        if (best.isEmpty()) return runs.finish(run.id, PickOutcome.NO_CANDIDATE, waiting)
        val picked = candidates.lockOpen(best)
        // 고르는 사이 사람이 모두 처리했다. 남은 후보가 있을 수 있어 처음부터 다시 한다
        if (picked.isEmpty()) throw RetryableJobException("CANDIDATES_CHANGED")
        val topicIds = picked.map { candidate ->
            topics.insertFrom(candidate).also { candidates.select(candidate.id, it, selectedBy = null, runId = run.id) }
        }
        research.start(job, topicIds)
        runs.finish(run.id, PickOutcome.PICKED, waiting)
        log.info("오늘의 소재를 골랐습니다 channelId={} jobId={} count={}", job.channelId, job.id, picked.size)
    }
}

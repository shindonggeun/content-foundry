package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.service.AccountSelection
import foundry.domainlayer.budget.application.service.AccountUse
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.job.application.service.GenerationPlanRevision
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.application.service.JobStartGate
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.application.service.PlanRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.application.port.out.NarrationAudioReader
import foundry.domainlayer.speech.domain.model.NarrationPlanRejectedException
import foundry.domainlayer.speech.domain.model.NarrationProblem
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.domainlayer.speech.domain.model.narrationJobId
import foundry.domainlayer.speech.domain.model.voiceOf
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** [created] 는 이 요청이 만들었다는 뜻이다. 아니면 앞서 만든 작업의 지금 상태다. */
internal class NarrationJob(val id: UUID, val status: JobStatus, val created: Boolean)

/** [readyCount] 는 음성이 이미 있는 줄의 수, [jobs] 는 음성이 없는 문구마다 하나다. 대본에 처음 나온 순서다. */
internal class AcceptedNarration(val trackId: UUID, val lineCount: Int, val readyCount: Int, val jobs: List<NarrationJob>)

/** [acceptsNew] 가 false 면 새 작업을 만들지 않는다. 앞서 만든 작업은 그대로 돌려준다. */
internal class NarrationJobSettings(val acceptsNew: Boolean)

/** 승인한 대본의 음성을 읽는 문구마다 만드는 작업을 접수한다(ADR-078). 규칙은 `docs/contracts.md` 의 "줄 음성 작업 접수" 다. */
@Service
@Profile("api")
internal class NarrationJobs(
    private val revisions: GenerationPlanRevision,
    private val contents: ContentStore,
    private val requests: IdempotentRequests,
    private val plans: NarrationPlanService,
    private val audios: NarrationAudioReader,
    private val jobs: JobIntake,
    private val gate: JobStartGate,
    private val accounts: AccountSelection,
    private val ledger: BudgetLedger,
    private val settings: NarrationJobSettings,
) {
    /**
     * 트랙, 작업, 실행 명령, 감사, 멱등 기록을 함께 커밋한다. 하나라도 거절하면 트랙도 남지 않는다.
     *
     * [GenerationPlanRevision.read] 가 콘텐츠를 잠그므로 같은 대본의 접수는 하나씩 끝난다. 뒤의 것은 앞의 것이 만든 작업을 본다.
     *
     * @throws UnprocessableRequestException 앱이 만들 수 없는 음성이거나, 줄로 나눌 수 없거나, 작업에 고정할 계정이 없다
     * @throws JobStateConflictException 만들 작업이 있는데 접수가 꺼져 있거나 제작이나 음색의 공급사를 정지했다
     */
    @Transactional
    fun start(
        actor: Actor,
        revisionId: UUID,
        expectedVersion: Int,
        request: IdempotentRequest,
        traceId: String,
        respond: (AcceptedNarration) -> StoredResponse,
    ): StoredResponse {
        val revision = revisions.read(actor, revisionId, expectedVersion)
        // 앞의 판정은 콘텐츠의 보관만 본다. 채널을 보관했으면 만들 작업이 없어도 거절한다
        contents.requireActiveTarget(revision.channelId, revision.target.contentId)
        return requests.run(RequestScope(actor.userId, revision.channelId), request) {
            respond(accept(actor, revision, traceId))
        }
    }

    private fun accept(actor: Actor, revision: PlanRevision, traceId: String): AcceptedNarration {
        val channelId = revision.channelId
        val target = revision.target
        val track = plan(channelId, target.id)
        val voice = checkNotNull(SpeechVoice.find(track.voiceId))
        // 대본 승인은 유료 호출의 승인이 아니다. 음색 표에 실제 음색이 늘어도 여기서 막는다
        if (voice.sourceMode != SourceMode.MOCK) throw rejected("지금은 시험용 음색만 작업으로 만들 수 있습니다")

        // 작업의 상태를 음성과 원장보다 먼저 읽는다. 실패로 끝난 작업의 요청은 그 전에 커밋돼 있어 빠뜨리지 않는다
        val statuses = jobs.statuses(channelId, JobType.NARRATION_LINE, target)
        val saved = audios.findAudios(channelId, track.lines.map { it.lineKey }.toSet())
        val missing = track.lines.filter { track.voiceOf(it, saved) == null }
        // 처음 만드는 작업에서 한 번만 본다. 만들 것이 없으면 꺼졌거나 정지했거나 계정이 없어도 접수한다
        val accountId by lazy {
            if (!settings.acceptsNew) throw JobStateConflictException(CLOSED)
            gate.require(channelId, voice.provider)
            accounts.requireOnly(voice.use(), Instant.now())
        }
        val accepted = missing.distinctBy { it.lineKey }.map { line ->
            val earlier = generateSequence(0) { it + 1 }
                .map { narrationJobId(channelId, target.approvalId, line.lineKey, it) }
                .takeWhile { it in statuses }
                .map { NarrationJob(it, statuses.getValue(it), created = false) }.toList()
            // 새 작업으로 대신한 뒤에도 앞의 실패한 작업을 다시 열 수 있다. 마지막 것만 보면 그 작업이 산 것을 놓친다
            earlier.lastOrNull { !replaceable(it) }?.let { return@map it }

            val round = earlier.size
            // round 가 없으면 취소한 작업과 업무 키가 같아 새 작업을 넣지 못한다
            val input = mapOf(
                "trackId" to "${track.id}", "lineNo" to "${line.lineNo}", "accountId" to "$accountId", "round" to "$round",
            )
            val id = narrationJobId(channelId, target.approvalId, line.lineKey, round)
            val job = jobs.enqueue(actor.userId, NewJob(id, channelId, JobType.NARRATION_LINE, input, traceId, target))
            NarrationJob(job.id, job.status, created = true)
        }
        return AcceptedNarration(track.id, track.lines.size, track.lines.size - missing.size, accepted)
    }

    /**
     * 새 작업으로 대신해도 되는가. 그 밖의 실패와 대조 대기는 산 음성이 앞 작업에만 이어져 있어, 새 작업을 만들면 다시 산다.
     * 사람이 그 작업을 대조한다.
     */
    private fun replaceable(job: NarrationJob): Boolean = when (job.status) {
        JobStatus.CANCELLED -> true
        JobStatus.FAILED -> ledger.findUnreleasedRequest(job.id) == null
        else -> false
    }

    private fun plan(channelId: UUID, revisionId: UUID): NarrationTrack = try {
        plans.plan(channelId, revisionId)
    } catch (rejected: NarrationPlanRejectedException) {
        // 한 줄의 자막과 읽기가 함께 틀릴 수 있어 같은 자리의 사유를 잇는다
        throw UnprocessableRequestException(
            rejected.problems.groupBy({ it.path() }, { it.reason }).mapValues { (_, reasons) -> reasons.joinToString(". ") },
        )
    }

    private fun rejected(reason: String) = UnprocessableRequestException(mapOf(WHOLE_SCRIPT to reason))

    private companion object {
        /** 저장소를 설정한 worker 가 없으면 작업이 READY 로 쌓인다. 이 역할은 worker 를 볼 수 없어 운영자가 켠다. */
        const val CLOSED = "줄 음성 작업의 접수가 꺼져 있습니다. 음성을 만드는 worker 를 준비한 뒤 서버 설정에서 켜야 합니다"

        /** 대본 전체의 문제가 가리키는 경로 매개변수 */
        const val WHOLE_SCRIPT = "revisionId"

        /** 요청의 대본에서 문제의 자리. 저장한 장면과 줄은 1부터, 자리는 0부터 센다. */
        fun NarrationProblem.path(): String {
            val scene = sceneSeq ?: return WHOLE_SCRIPT
            return "scenes/${scene - 1}" + lineNo?.let { "/lines/${it - 1}" }.orEmpty()
        }

        fun SpeechVoice.use() = AccountUse(provider, sourceMode, model, Capability.SPEECH, UsageUnit.CHARACTERS)
    }
}

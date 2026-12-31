package foundry.domainlayer.production.application.service

import foundry.domainlayer.budget.application.service.AccountSelection
import foundry.domainlayer.budget.application.service.AccountUse
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.application.service.JobStartGate
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneFailure
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.sceneAssetJobId
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.FAKE_MAX_VIDEO_MS
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.application.service.NarrationTimingService
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** 장면 작업을 그대로는 만들 수 없다. 장면마다 까닭이 하나다. */
class SceneJobsRefusedException(val problems: List<ProductionProblem>) :
    RuntimeException("장면 작업을 만들 수 없습니다. 장면 ${problems.size}개")

/**
 * 앱이 만드는 장면 하나의 지금. [jobs] 는 단계마다 마지막 차례의 작업이다.
 * @param regenerated 공급사가 실패로 끝내 스스로 한 번 다시 만들었거나 만들기로 했다. 그림과 영상을 합쳐 한 번이다
 */
class SceneProgress(val scene: ProductionScene, val regenerated: Boolean, val jobs: Map<SceneStep, Job>)

/**
 * 영상을 연결하지 않은 장면의 그림과 영상 작업을 접수하고 그 진행을 읽는다(ADR-095). 규칙은 `docs/first-approval-production-plan.md` 의 "장면 작업의 접수" 다.
 *
 * 접수는 [Productions.lock] 으로 콘텐츠와 주제를 잠근 트랜잭션에서만 부른다. 그래서 같은 제작의 차례는 하나씩 정해지고 번호를 건너뛰지
 * 않는다. 실행하는 쪽([SceneAssetHandler])도 보내기 전에 같은 것을 잠그고 다음 차례가 있으면 물러난다.
 */
@Service
@Profile("api")
class SceneJobs internal constructor(
    private val jobs: JobIntake,
    private val productions: Productions,
    private val assets: SceneAssetStore,
    private val timings: NarrationTimingService,
    private val ledger: BudgetLedger,
    private val gate: JobStartGate,
    private val accounts: AccountSelection,
) {
    /** 장면의 단계 하나에서 이번 접수가 할 일. */
    private sealed interface Next {
        /** 이 작업의 결과를 기다린다. 새로 만들면 같은 것을 다시 살 수 있다. */
        class Wait(val jobId: UUID) : Next

        class Make(val round: Int) : Next

        class Refuse(val reason: String) : Next
    }

    /** 한 번에 읽은 제작의 장면 작업과 결과. */
    private class Progress(val production: Production, private val jobs: Map<UUID, Job>, private val made: Map<UUID, Set<SceneStep>>) {
        fun hasResult(scene: ProductionScene, step: SceneStep) = step in made[scene.id].orEmpty()

        /** 만든 차례대로다. */
        fun rounds(scene: ProductionScene, step: SceneStep): List<Job> = generateSequence(1) { it + 1 }
            .map { jobs[sceneAssetJobId(production.id, scene.id, step, it)] }.takeWhile { it != null }.filterNotNull().toList()
    }

    /** [production] 이 앱에게 만들게 한 장면의 진행. 장면 순서이고, 작업이 없는 장면은 없다. 잠그지 않는다. */
    fun progress(production: Production): List<SceneProgress> {
        val progress = read(production)
        val scenes = productions.findScenes(production).associateWith { scene ->
            SceneStep.entries.mapNotNull { step -> progress.rounds(scene, step).lastOrNull()?.let { step to it } }.toMap()
        }.filterValues { it.isNotEmpty() }
        if (scenes.isEmpty()) return emptyList()
        val regenerated = assets.findRegenerated(production)
        return scenes.map { (scene, jobs) -> SceneProgress(scene, scene.id in regenerated, jobs) }
    }

    /**
     * [production] 의 기다리는 합성이 스스로 열릴 수 없어 새 차례가 필요한가. 장면 작업이 취소됐거나, 같은 것을 다시 사지 않고 새로 만들 수
     * 있는 실패로 끝났다. 사람이 대조할 작업을 기다리는 것은 아니다.
     */
    fun isStuck(production: Production, scenes: List<ProductionScene>): Boolean {
        if (scenes.isEmpty()) return false
        val progress = read(production)
        return scenes.filterNot { progress.hasResult(it, SceneStep.VIDEO) }.any { scene ->
            SceneStep.entries.any { !progress.hasResult(scene, it) && next(progress.rounds(scene, it)) !is Next.Wait }
        }
    }

    /**
     * 새 접수가 [last] 의 장면 작업 가운데 취소할 것. 같은 제작을 이으면([continued]) 한 번도 실행하지 않은 것만이다. 나머지는 이어
     * 기다린다. 취소할 수 없는 상태인지는 [JobIntake.cancelUnfinished] 가 잠그고 본다.
     */
    fun replacedJobs(last: Production, continued: Boolean): List<UUID> =
        jobsOf(last).filter { !continued || it.status in NEVER_RUN }.map { it.id }

    /**
     * [scenes] 마다 아직 결과가 없는 단계의 작업을 넣고, 합성이 기다릴 영상 작업의 ID 를 돌려준다. 영상이 모두 있으면 비어 있다.
     * 앞 작업을 모두 취소한 뒤에 부른다. 잠그는 순서가 작업, 제작 정지다.
     *
     * 장면의 길이는 제작이 확인한 줄 계획으로 잰다. 줄 음성은 바뀌지 않으므로 같은 제작의 모든 차례가 같다.
     * @throws SceneJobsRefusedException 새로 만들어도 끝나지 않거나, 앞에 보낸 요청의 결과를 아직 모른다
     * @throws foundry.domainlayer.job.application.service.JobStateConflictException 제작이나 장면을 만드는 공급사를 정지했다
     * @throws foundry.global.error.UnprocessableRequestException 작업에 고정할 계정이 없다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(
        actorId: UUID, production: Production, scenes: List<ProductionScene>, target: JobRevision, traceId: String,
    ): Set<UUID> {
        if (scenes.isEmpty()) return emptySet()
        // 상태를 원장보다 먼저 읽는다. 실패로 끝난 작업의 요청은 그 전에 커밋돼 있어 빠뜨리지 않는다
        val progress = read(production)
        val plan = scenes.filterNot { progress.hasResult(it, SceneStep.VIDEO) }.associateWith { scene ->
            SceneStep.entries.filterNot { progress.hasResult(scene, it) }.associateWith { next(progress.rounds(scene, it)) }
        }
        val refused = plan.mapNotNull { (scene, steps) ->
            steps.values.filterIsInstance<Next.Refuse>().firstOrNull()?.let { ProductionProblem(scene.seq, it.reason) }
        }
        if (refused.isNotEmpty()) throw SceneJobsRefusedException(refused)

        val accountIds = pinAccounts(production.channelId, plan.values.flatMap { steps -> steps.filterValues { it is Next.Make }.keys })
        val trackId = checkNotNull(productions.findNarrationTrack(production)) { "장면 영상의 목소리를 쓰는 제작입니다: ${production.id}" }
        val lengths = timings.time(production.channelId, trackId).scenes.associate { it.sceneId to it.endMs - it.startMs }
        return plan.mapTo(mutableSetOf()) { (scene, steps) ->
            fun start(step: SceneStep, next: Next, after: Set<UUID>): UUID {
                if (next !is Next.Make) return (next as Next.Wait).jobId
                val job = SceneAssetJob(
                    production.id, scene.id, step, next.round, accountIds.getValue(step), lengths.getValue(scene.id),
                )
                val new = NewJob(job.id, production.channelId, JobType.SCENE_ASSET, job.toInput(), traceId, target)
                return jobs.enqueue(actorId, new, after).id
            }
            val image = steps[SceneStep.IMAGE]
            val video = steps.getValue(SceneStep.VIDEO)
            // 영상 작업은 그림이 끝나야 시작한다. 앞의 그림을 기다리던 영상 작업은 이 접수가 취소했다
            check(image !is Next.Make || video is Next.Make) { "그림을 새로 만드는데 앞의 영상 작업이 남았습니다: ${scene.id}" }
            start(SceneStep.VIDEO, video, after = setOfNotNull(image?.let { start(SceneStep.IMAGE, it, after = emptySet()) }))
        }
    }

    /** 새로 만들 단계마다 계정 하나. 만들 것이 없으면 공급사를 정지했거나 계정이 없어도 접수한다. */
    private fun pinAccounts(channelId: UUID, steps: Collection<SceneStep>): Map<SceneStep, UUID> {
        if (steps.isEmpty()) return emptyMap()
        gate.require(channelId, PROVIDER)
        val now = Instant.now()
        return steps.distinct().associateWith { accounts.requireOnly(it.use(), now) }
    }

    private fun next(rounds: List<Job>): Next {
        val last = rounds.lastOrNull() ?: return Next.Make(round = 1)
        val replaceable = when (last.status) {
            JobStatus.CANCELLED, JobStatus.BLOCKED -> true
            JobStatus.FAILED -> !holdsPaidResult(last)
            else -> false
        }
        if (!replaceable) return Next.Wait(last.id)
        if (rounds.any { it.lastErrorCode == SceneFailure.FILE_UNREADABLE }) return Next.Refuse(UNREADABLE_FILE)
        // 새 작업으로 대신한 뒤에도 앞의 실패한 작업을 다시 열 수 있어 모두 본다
        if (rounds.any { ledger.findUnreleasedRequest(it.id)?.open == true }) return Next.Refuse(OPEN_REQUEST)
        return Next.Make(rounds.size + 1)
    }

    /**
     * 실패한 [job] 에 아직 받을 수 있는 결과가 남았는가. 결과를 모르는 요청이나 값을 치르고 저장하지 못한 요청이다. 새로 만들면 다시 사므로
     * `OWNER` 가 그 작업을 다시 낸다. 그 값의 결과를 쓸 수 없거나 파일로 저장했으면 남은 것이 없다.
     */
    private fun holdsPaidResult(job: Job): Boolean {
        val request = ledger.findUnreleasedRequest(job.id) ?: return false
        return request.open || (request.costSomething && job.lastErrorCode !in SPENT)
    }

    private fun read(production: Production) =
        Progress(production, jobsOf(production).associateBy { it.id }, assets.findSteps(production))

    /** 같은 대본 승인의 앞 제작의 것도 들어 있다. */
    private fun jobsOf(production: Production): List<Job> =
        jobs.findByApproval(production.channelId, JobType.SCENE_ASSET, production.revisionId, production.approvals.script)

    companion object {
        /** 앱이 한 번에 만들 수 있는 가장 긴 영상. */
        const val MAX_VIDEO_MS = FAKE_MAX_VIDEO_MS

        /** 시험용 공급사만 쓴다. 1차 확인은 유료 호출의 승인이 아니다. 어댑터가 `prepare` 에서 답하는 값과 같아야 실행할 때 예산이 받는다. */
        private const val PROVIDER = "FAKE"
        private const val MODEL = "fake"

        private fun SceneStep.use() = when (this) {
            SceneStep.IMAGE -> AccountUse(PROVIDER, SourceMode.MOCK, MODEL, Capability.IMAGE, UsageUnit.IMAGES)
            SceneStep.VIDEO -> AccountUse(PROVIDER, SourceMode.MOCK, MODEL, Capability.VIDEO, UsageUnit.SECONDS)
        }

        private val NEVER_RUN = setOf(JobStatus.WAITING_DEPENDENCY, JobStatus.BLOCKED)

        /** 정산한 결과를 더 받을 것이 없는 실패. */
        private val SPENT = setOf(
            SceneFailure.GENERATION_FAILED, SceneFailure.RESULT_UNUSABLE, SceneFailure.NOT_SAVED, SceneFailure.FILE_UNREADABLE,
        )

        private const val UNREADABLE_FILE =
            "앱이 만든 파일을 쓸 수 없고 다시 만들어도 바꿀 수 없습니다. 이 장면에 영상을 연결하고 다시 확인해야 합니다"
        private const val OPEN_REQUEST =
            "앞 작업이 보낸 요청의 결과를 아직 모릅니다. 요청을 대조해 닫거나 영상을 연결한 뒤 다시 확인해야 합니다"
    }
}

package foundry.domainlayer.production.application.service

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.asset.application.service.GeneratedFile
import foundry.domainlayer.asset.application.service.StoredFile
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.budget.application.service.OpenRequest
import foundry.domainlayer.budget.application.service.ProviderCall
import foundry.domainlayer.budget.application.service.ProviderCalls
import foundry.domainlayer.budget.application.service.ProviderRequestUnresolvedException
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.SCENE_HEIGHT
import foundry.domainlayer.production.domain.model.SCENE_WIDTH
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneFailure
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.mp4DurationMs
import foundry.domainlayer.production.domain.model.sceneAssetId
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.VideoInput
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 작업이 회수되거나 취소됐거나, 실행기가 종료 중이다. 이 실행의 결과는 적히지 않는다. */
class SceneLeaseLostException(jobId: UUID) : RuntimeException("lease 를 잃었거나 종료 중이라 장면을 저장하지 않습니다: $jobId")

/**
 * 접수한 제작의 장면 하나에서 그림이나 영상 하나를 만들어 한 번만 저장한다. 멈춘 지점마다의 동작은
 * `docs/first-approval-production-plan.md` 에 있다.
 *
 * 비용이 드는 곳은 [ProviderCalls.submit] 한 번뿐이고, 그 앞에서 이미 만든 결과와 파일을 찾는다. 공급사가 실패로 끝내고 정산까지
 * 됐으면 장면마다 한 번만 스스로 다시 보낸다(ADR-088). 모의 공급사만 쓴다.
 *
 * @param provider [calls] 가 부르는 것과 같은 공급사. 보내기 전에 받는 입력인지만 묻는다
 * @param maxWait 접수된 요청을 한 실행에서 기다리는 시간. 지나면 결과 불명으로 남긴다
 */
class SceneAssetHandler(
    private val productions: Productions,
    private val scenes: SceneAssetStore,
    private val files: GeneratedAssets,
    private val provider: ProviderPort,
    private val calls: ProviderCalls,
    private val jobs: JobStore,
    private val completion: JobCompletion,
    private val transactions: TransactionOperations,
    private val pollInterval: Duration = Duration.ofSeconds(2),
    private val maxWait: Duration = Duration.ofMinutes(5),
) : JobHandler {
    private val log = LoggerFactory.getLogger(javaClass)
    override val type = JobType.SCENE_ASSET

    private class Target(val job: SceneAssetJob, val production: Production, val scene: ProductionScene) {
        val step = job.step
        val file = GeneratedFile(production.channelId, job.assetId, step.format)
    }

    override fun run(job: AcceptedJob, lease: Lease) {
        try {
            val target = retryable { findTarget(job) }
            // 결과를 적고 작업을 끝내기 전에 멈췄다. 그 뒤에 승인이 바뀌었어도 만든 것은 만든 것이다
            if (retryable { scenes.exists(target.production, target.scene.id, target.step) }) return
            // 이미 있으면 앞 실행이 산 파일이다. 새로 산 것을 저장하지 못하면 다시 살 수 있어 재시도로 바꾸지 않는다
            val stored = retryable { files.find(target.file) } ?: keep(target.file, buy(job, lease, target))
            save(job, target, stored)
        } catch (failure: RuntimeException) {
            throw withOpenRequest(job, failure)
        }
    }

    /**
     * 사람이 다시 낸 작업의 앞 요청이 열려 있으면 RETRY_WAIT 나 FAILED 로 끝내지 않는다. 사람이 대조할 기회가 없어진다.
     * 여기서 원장을 읽지 못한 예외도 결과 불명이 된다. 첫 실행은 자기가 보낸 요청까지 이미 가려 던졌다. 사용량을 모르는 채 파일을
     * 저장한 뒤의 SCENE_NOT_SAVED 만 요청을 연 채 재시도하는데, 다음 실행은 그 파일을 써서 다시 사지 않는다.
     */
    private fun withOpenRequest(job: AcceptedJob, failure: RuntimeException): RuntimeException {
        if (job.generation == 1 || (failure !is RetryableJobException && failure !is PermanentJobException)) return failure
        val open = calls.unreleasedRequest(job.id)?.takeIf { it.open } ?: return failure
        // 작업에는 분류하지 않은 오류로만 남는다
        log.warn("앞에 낸 요청을 확인해야 해 작업을 멈춥니다 jobId={} requestId={} errorCode={}", job.id, open.id, failure.message)
        return ProviderRequestUnresolvedException(open.id, failure)
    }

    private fun findTarget(job: AcceptedJob): Target {
        val request = SceneAssetJob.parse(job.input)?.takeIf { it.id == job.id } ?: stop("SCENE_INPUT_INVALID")
        val production = productions.find(job.channelId, request.productionId) ?: stop("SCENE_INPUT_INVALID")
        val scene = productions.findScenes(production).find { it.id == request.sceneId } ?: stop("SCENE_INPUT_INVALID")
        return Target(request, production, scene)
    }

    /** 저장할 수 있는 결과. 저장하지 못할 결과면 같은 것을 다시 사지 않게 끝낸다. */
    private fun buy(job: AcceptedJob, lease: Lease, target: Target): ByteArray {
        val call = ProviderCall(job.id, job.generation, target.job.accountId, retryable { input(target) })
        requireMock(call)
        val held = retryable { holdValid(job, target) }
        // 종료 유예가 지나면 lease 는 남은 채 interrupt 만 걸린다
        if (!held || lease.lost || Thread.currentThread().isInterrupted) throw SceneLeaseLostException(job.id)
        val open = calls.submit(call)
        val result = await(open, lease, job.id)
        val artifact = result.artifacts.singleOrNull()
        return when {
            artifact != null && artifact.mediaType == target.step.format.mediaType && isUsable(target, artifact.bytes) -> artifact.bytes
            // 요청이 열려 있다. FAILED 로 끝내면 사람이 대조할 기회가 없다
            result.receipt.outcome == UsageOutcome.UNKNOWN -> throw ProviderRequestUnresolvedException(open.requestId)
            result.artifacts.isNotEmpty() -> stop(SceneFailure.RESULT_UNUSABLE)
            scenes.isRegenerated(target.production, target.scene.id) -> stop(SceneFailure.GENERATION_FAILED)
            else -> throw RetryableJobException(
                SceneFailure.GENERATION_FAILED, onRetry = { scenes.insertRegeneration(target.production, target.job) },
            )
        }
    }

    /**
     * 산 것은 다시 받지 못할 수 있어 회수나 종료의 interrupt 로 저장을 포기하지 않는다. 도중에 끊기면 한 번만 더 한다.
     * 표시는 되돌려 [save] 가 행을 쓰지 않게 한다.
     */
    private fun keep(file: GeneratedFile, bytes: ByteArray): StoredFile {
        var interrupted = Thread.interrupted()
        try {
            return try {
                files.put(file, bytes)
            } catch (failure: RuntimeException) {
                if (!Thread.interrupted()) throw failure
                interrupted = true
                files.put(file, bytes)
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun input(target: Target): ProviderInput {
        val prompt = when (target.step) {
            SceneStep.IMAGE -> target.scene.imagePrompt
            SceneStep.VIDEO -> target.scene.videoPrompt
        }
        if (prompt.isNullOrBlank()) stop("SCENE_PROMPT_MISSING")
        if (target.step == SceneStep.IMAGE) return ImageInput(prompt, SCENE_WIDTH, SCENE_HEIGHT)

        val (production, scene) = target.production to target.scene
        val file = GeneratedFile(
            production.channelId, sceneAssetId(production.id, scene.id, SceneStep.IMAGE), SceneStep.IMAGE.format,
        )
        val image = files.find(file).takeIf { scenes.exists(production, scene.id, SceneStep.IMAGE) } ?: stop(SceneFailure.IMAGE_MISSING)
        return VideoInput(prompt, Artifact(file.format.mediaType, image.bytes), SCENE_WIDTH, SCENE_HEIGHT, target.job.sceneMs)
    }

    /** `prepare` 는 받지 않는 입력에 분류하지 않은 예외를 던진다. [ProviderCalls] 안에서 나면 보낸 것이 없어도 결과 불명이 된다. */
    private fun requireMock(call: ProviderCall) {
        val mode = try {
            if (call.input.capability in provider.capabilities()) {
                provider.prepare(ProviderRequest(call.requestKey, call.input, Instant.now())).sourceMode
            } else {
                null
            }
        } catch (failure: RuntimeException) {
            throw PermanentJobException("SCENE_PROVIDER_MISMATCH", failure)
        }
        if (mode != SourceMode.MOCK) stop("SCENE_PROVIDER_MISMATCH")
    }

    /**
     * 제작이 아직 유효하고 lease 를 가졌는지 보내기 직전에 본다. false 면 lease 를 잃었다. 접수가 콘텐츠, 주제, 작업 순서로 잠그므로
     * 같은 순서로 본다. 이 뒤에 바뀌면 만든 파일이 앞 제작에 남고 새 제작은 쓰지 않는다.
     *
     * 다음 차례가 있으면 물러난다. 실패한 작업을 다시 접수한 뒤 그 작업을 재시도하면 같은 장면을 둘이 산다.
     */
    private fun holdValid(job: AcceptedJob, target: Target): Boolean = transactions.execute {
        val stop = productions.findStop(target.production)
        val held = completion.heartbeat(job)
        if (held) {
            if (stop != null) stop(stop.name)
            if (jobs.find(job.channelId, target.job.next.id) != null) stop(ProductionStop.PRODUCTION_SUPERSEDED.name)
        }
        held
    } == true

    /** 보낸 요청이 남아 있으므로 여기서 나는 예외는 모두 결과 불명이어야 한다. */
    private fun await(open: OpenRequest, lease: Lease, jobId: UUID): ProviderResult {
        val startedAt = System.nanoTime()
        while (true) {
            calls.collect(open)?.let { return it }
            if (lease.lost) throw SceneLeaseLostException(jobId)
            check(System.nanoTime() - startedAt < maxWait.toNanos()) { "장면 요청이 ${maxWait}동안 끝나지 않았습니다: ${open.requestId}" }
            Thread.sleep(pollInterval)
        }
    }

    /** 길이는 공급사가 답한 값이 아니라 파일에서 읽는다. 렌더는 `assets` 에 적은 길이가 파일과 다르면 거절한다. */
    private fun isUsable(target: Target, bytes: ByteArray): Boolean =
        target.step.format.matches(bytes) &&
            (target.step == SceneStep.IMAGE || (mp4DurationMs(bytes) ?: 0) >= target.job.sceneMs)

    /** lease 확인이 작업 행을 커밋까지 잠그므로, 그 사이 회수되거나 취소된 작업의 결과가 남지 않는다. */
    private fun save(job: AcceptedJob, target: Target, stored: StoredFile) {
        // 앞 실행이 둔 파일일 수 있다. 같은 자리에 다시 저장할 수 없어 사람이 확인해야 한다
        if (!isUsable(target, stored.bytes)) stop(SceneFailure.FILE_UNREADABLE)
        val durationMs = if (target.step == SceneStep.VIDEO) mp4DurationMs(stored.bytes) else null
        // 실행기가 버릴 결과다. 파일은 남아 있어 다음 실행이 행을 쓴다
        if (Thread.currentThread().isInterrupted) throw SceneLeaseLostException(job.id)
        val note = "장면 ${target.scene.seq} ${if (target.step == SceneStep.IMAGE) "그림" else "영상"}"
        val held = try {
            transactions.execute {
                completion.heartbeat(job).also { held ->
                    if (held) {
                        files.record(stored, durationMs, SourceMode.MOCK, RightsStatus.NOT_PUBLISHABLE, note)
                        scenes.insert(target.production, target.job, SCENE_WIDTH, SCENE_HEIGHT)
                    }
                }
            }
        } catch (failure: RuntimeException) {
            // 커밋하고 응답만 잃었을 수 있다. 적히지 않았으면 다음 실행이 저장한 파일을 쓴다
            if (retryable { scenes.exists(target.production, target.scene.id, target.step) }) return
            throw RetryableJobException(SceneFailure.NOT_SAVED, cause = failure)
        }
        if (held != true) throw SceneLeaseLostException(job.id)
    }

    /** 이 실행이 보낸 요청이 없거나 파일까지 저장한 뒤의 DB, 저장소 장애. 결과 불명으로 두면 사람이 장면마다 열어야 한다. */
    private inline fun <T> retryable(work: () -> T): T = try {
        work()
    } catch (failure: RuntimeException) {
        throw failure as? PermanentJobException ?: RetryableJobException("SCENE_UNAVAILABLE", cause = failure)
    }

    private fun stop(errorCode: String): Nothing = throw PermanentJobException(errorCode)
}

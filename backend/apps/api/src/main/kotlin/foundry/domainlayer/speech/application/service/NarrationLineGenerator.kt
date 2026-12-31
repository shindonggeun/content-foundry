package foundry.domainlayer.speech.application.service

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.asset.application.service.GeneratedFile
import foundry.domainlayer.asset.application.service.StoredFile
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.budget.application.service.OpenRequest
import foundry.domainlayer.budget.application.service.ProviderCall
import foundry.domainlayer.budget.application.service.ProviderCalls
import foundry.domainlayer.budget.application.service.ProviderRequestUnresolvedException
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.speech.application.port.out.NarrationLineStore
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.NarrationRecording
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.domainlayer.speech.domain.model.limitPeak
import foundry.domainlayer.speech.domain.model.narrationAssetId
import foundry.domainlayer.speech.domain.model.readWav
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** DB 의 `narration_lines_duration`(V32) 과 같다. */
private const val MAX_LINE_MS = 60_000

/** 작업이 회수되거나 취소됐거나, 실행기가 종료 중이다. 이 실행의 결과는 적히지 않는다. */
class NarrationLeaseLostException(jobId: UUID) : RuntimeException("lease 를 잃었거나 종료 중이라 줄 음성을 저장하지 않습니다: $jobId")

/**
 * 트랙의 한 줄을 음성으로 만들어 파일과 `narration_lines` 에 한 번만 저장한다. 작업 하나가 줄 하나를 맡는다.
 *
 * 돈을 쓰는 곳은 [ProviderCalls.submit] 한 번뿐이고, 그 앞에서 이미 만든 줄과 파일을 찾는다. 순서와 멈춘 지점마다의
 * 동작은 `docs/speech-narration.md` 에 있다.
 *
 * @param provider [calls] 가 부르는 것과 같은 공급사. 보내기 전에 음색과 맞는지만 묻는다
 * @param maxWait 접수된 요청을 한 실행에서 기다리는 시간. 지나면 결과 불명으로 남긴다
 */
@Service
@Profile("worker")
class NarrationLineGenerator(
    private val approvals: ScriptApprovals,
    private val tracks: NarrationTrackStore,
    private val lines: NarrationLineStore,
    private val files: GeneratedAssets,
    private val provider: ProviderPort,
    private val calls: ProviderCalls,
    private val completion: JobCompletion,
    private val transactions: TransactionOperations,
    private val pollInterval: Duration = Duration.ofSeconds(2),
    private val maxWait: Duration = Duration.ofMinutes(5),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private class Target(
        val channelId: UUID, val track: NarrationTrack, val voice: SpeechVoice, val lineKey: String, val call: ProviderCall,
    ) {
        val spokenText = (call.input as SpeechInput).spokenText
        val file = GeneratedFile(channelId, narrationAssetId(channelId, lineKey), ImportFormat.WAV)
    }

    /**
     * 트랜잭션 밖에서 부른다. 던진 예외를 작업이 그대로 던지면 다음 상태가 정해진다([ProviderCalls]).
     *
     * @throws PermanentJobException 이 계획이나 결과로는 다시 해도 같다. 한도가 모자란 것도 같다
     * @throws RetryableJobException 보내기 전이나 파일까지 저장한 뒤의 일시 장애이거나, 공급사가 접수하지 않았거나, 다른 작업이
     *   같은 줄을 사고 있다
     * @throws ProviderRequestUnresolvedException 이 작업이 앞에 낸 요청을 사람이 확인해야 한다
     * @throws NarrationLeaseLostException 아무 행도 쓰지 않았다. 보낸 뒤면 파일이나 열린 요청이 남아 있다
     */
    fun generate(job: AcceptedJob, lease: Lease, accountId: UUID, trackId: UUID, lineNo: Int): NarrationRecording {
        requireNoTransaction()
        var fileKept = false
        val recording = try {
            val target = retryable { findTarget(job, accountId, trackId, lineNo) }
            retryable { findSaved(target) } ?: run {
                // 이미 있으면 앞 실행이 산 음성이다. 새로 산 것을 저장하지 못하면 다시 살 수 있어 재시도로 바꾸지 않는다
                val stored = retryable { files.find(target.file) } ?: keep(target.file, buy(job, lease, target))
                fileKept = true
                save(job, target, stored)
            }
        } catch (failure: RuntimeException) {
            throw withEarlierRequest(job, failure, fileKept)
        }
        earlierRequest(job)?.takeIf { it.state != RequestState.SETTLED }?.let {
            log.warn("줄 음성은 있지만 이 작업의 요청이 열려 있습니다. 대조해 닫아야 합니다 jobId={} requestId={}", job.id, it.id)
        }
        return recording
    }

    /** 첫 실행이 던지는 예외는 자기가 보낸 요청까지 이미 가려 정한 것이라, 다시 낸 실행만 앞의 요청을 본다. */
    private fun earlierRequest(job: AcceptedJob) = if (job.generation > 1) calls.unreleasedRequest(job.id) else null

    /**
     * 앞 요청이 열려 있으면 RETRY_WAIT 나 FAILED 로 끝내지 않는다. 사람이 대조할 기회가 없어진다. 정산된 요청의 음성이
     * 남지 않았으면 RETRY_WAIT 만 막는다. 자동으로 다시 실행된 쪽이 한 번 더 산다.
     * 여기서 원장을 읽지 못한 예외도 결과 불명이 된다.
     */
    private fun withEarlierRequest(job: AcceptedJob, failure: RuntimeException, fileKept: Boolean): RuntimeException {
        val retry = failure is RetryableJobException
        val errorCode = (failure as? RetryableJobException)?.errorCode ?: (failure as? PermanentJobException)?.errorCode ?: return failure
        val earlier = earlierRequest(job) ?: return failure
        if (earlier.state == RequestState.SETTLED && (!retry || fileKept)) return failure
        // 작업에는 분류하지 않은 오류로만 남는다. 원래 이유를 모르면 같은 REDISPATCH 를 되풀이한다
        log.warn("앞에 낸 요청을 확인해야 해 작업을 멈춥니다 jobId={} requestId={} errorCode={}", job.id, earlier.id, errorCode)
        return ProviderRequestUnresolvedException(earlier.id, failure)
    }

    private fun findTarget(job: AcceptedJob, accountId: UUID, trackId: UUID, lineNo: Int): Target {
        val track = tracks.find(job.channelId, trackId) ?: stop("NARRATION_LINE_NOT_FOUND")
        val line = track.lines.find { it.lineNo == lineNo } ?: stop("NARRATION_LINE_NOT_FOUND")
        requireApproval(job.channelId, track)
        // 계획한 뒤 음색 표가 바뀌었으면 만든 음성을 줄에서 찾지 못한다
        val voice = SpeechVoice.find(track.voiceId)?.takeIf { it.lineKey(line.spokenText) == line.lineKey }
            ?: stop("NARRATION_PLAN_OUTDATED")
        val call = ProviderCall(job.id, job.generation, accountId, SpeechInput(voice.id, line.spokenText), exclusiveInput = true)
        requireProvider(voice, call)
        return Target(job.channelId, track, voice, line.lineKey, call)
    }

    private fun requireApproval(channelId: UUID, track: NarrationTrack) {
        if (approvals.findEffective(channelId, track.revisionId)?.id != track.scriptApprovalId) stop("APPROVAL_STALE")
    }

    /** `prepare` 는 받지 않는 입력에 분류하지 않은 예외를 던진다. [ProviderCalls] 안에서 나면 보낸 것이 없어도 결과 불명이 된다. */
    private fun requireProvider(voice: SpeechVoice, call: ProviderCall) {
        val prepared = try {
            if (Capability.SPEECH !in provider.capabilities()) stop("SPEECH_PROVIDER_MISMATCH")
            provider.prepare(ProviderRequest(call.requestKey, call.input, Instant.now()))
        } catch (failure: RuntimeException) {
            throw failure as? PermanentJobException ?: PermanentJobException("SPEECH_PROVIDER_MISMATCH", failure)
        }
        if (prepared.provider != voice.provider || prepared.model != voice.model || prepared.sourceMode != voice.sourceMode) {
            stop("SPEECH_PROVIDER_MISMATCH")
        }
    }

    /** DB 는 키가 내용과 맞는지 보지 않는다. 다르면 틀린 문장을 읽는 음성이라 쓰지 않는다. */
    private fun findSaved(target: Target): NarrationRecording? = lines.find(target.channelId, target.lineKey)?.also {
        if (it.voiceId != target.voice.id || it.spokenText != target.spokenText) stop("NARRATION_LINE_CONFLICT")
    }

    /** 저장할 수 있게 다듬은 음성. 저장하지 못할 결과는 다시 사지 않게 끝낸다. 사용량을 모르면 요청이 열려 있어 끝내지 않는다. */
    private fun buy(job: AcceptedJob, lease: Lease, target: Target): ByteArray {
        // 앞의 확인 뒤 저장소를 읽는 동안 바뀌었을 수 있다. lease 는 마지막에, 다음 heartbeat 를 기다리지 않고 DB 에서 본다
        retryable { requireApproval(target.channelId, target.track) }
        // 종료 유예가 지나면 lease 는 남은 채 interrupt 만 걸린다
        if (!retryable { completion.heartbeat(job) } || lease.lost || Thread.currentThread().isInterrupted) {
            throw NarrationLeaseLostException(job.id)
        }
        val open = calls.submit(target.call)
        val result = await(open, lease, job.id)
        return try {
            val wav = result.artifacts.singleOrNull()?.bytes ?: stop("SPEECH_FAILED")
            durationOf(wav, "SPEECH_UNREADABLE")
            limitPeak(wav)
        } catch (failure: PermanentJobException) {
            val unsettled = result.receipt.outcome == UsageOutcome.UNKNOWN
            throw if (unsettled) ProviderRequestUnresolvedException(open.requestId, failure) else failure
        }
    }

    /**
     * 산 음성은 다시 받지 못할 수 있어 회수나 종료의 interrupt 로 저장을 포기하지 않는다. 도중에 끊기면 한 번만 더 한다.
     * 표시는 되돌려 [save] 가 행을 쓰지 않게 한다.
     */
    private fun keep(file: GeneratedFile, wav: ByteArray): StoredFile {
        var interrupted = Thread.interrupted()
        try {
            return try {
                files.put(file, wav)
            } catch (failure: RuntimeException) {
                if (!Thread.interrupted()) throw failure
                interrupted = true
                files.put(file, wav)
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** 보낸 요청이 남아 있으므로 여기서 나는 예외는 모두 결과 불명이어야 한다. */
    private fun await(open: OpenRequest, lease: Lease, jobId: UUID): ProviderResult {
        val startedAt = System.nanoTime()
        while (true) {
            calls.collect(open)?.let { return it }
            if (lease.lost) throw NarrationLeaseLostException(jobId)
            check(System.nanoTime() - startedAt < maxWait.toNanos()) { "음성 요청이 ${maxWait}동안 끝나지 않았습니다: ${open.requestId}" }
            Thread.sleep(pollInterval)
        }
    }

    /** lease 확인이 작업 행을 커밋까지 잠그므로, 그 사이 회수되거나 취소된 작업의 줄이 남지 않는다. */
    private fun save(job: AcceptedJob, target: Target, stored: StoredFile): NarrationRecording {
        val voice = target.voice
        val durationMs = durationOf(stored.bytes, "NARRATION_FILE_UNREADABLE")
        val recording = NarrationRecording(UUID.randomUUID(), stored.file.assetId, voice.id, target.spokenText, durationMs)
        // 약관과 권리는 사람이 확인하므로 상업 이용이 가능한 음성도 확인된 것으로 적지 않는다
        val rights = if (voice.commercialUse) RightsStatus.REVIEW_REQUIRED else RightsStatus.NOT_PUBLISHABLE
        // 실행기가 버릴 결과다. 파일은 남아 있어 다음 실행이 줄을 쓴다
        if (Thread.currentThread().isInterrupted) throw NarrationLeaseLostException(job.id)
        val held = try {
            transactions.execute {
                completion.heartbeat(job).also { held ->
                    if (held) {
                        files.record(stored, durationMs, voice.sourceMode, rights, "내레이션 ${voice.provider} ${voice.model} ${voice.id}")
                        lines.insert(target.channelId, voice, recording)
                    }
                }
            }
        } catch (failure: RuntimeException) {
            // 같은 줄을 만든 다른 작업이 먼저 저장했거나, 커밋하고 응답만 잃었다. 파일은 이미 있어 다시 실행해도 사지 않는다
            return retryable { findSaved(target) } ?: throw RetryableJobException("NARRATION_NOT_SAVED", cause = failure)
        }
        if (!held) throw NarrationLeaseLostException(job.id)
        return recording
    }

    private fun durationOf(wav: ByteArray, unreadable: String): Int {
        val durationMs = try {
            readWav(wav).durationMs
        } catch (failure: IllegalArgumentException) {
            throw PermanentJobException(unreadable, failure)
        }
        return if (durationMs <= MAX_LINE_MS) durationMs else stop("SPEECH_TOO_LONG")
    }

    /**
     * 이 실행이 보낸 요청이 없거나 파일까지 저장한 뒤의 DB, 저장소 장애. 결과 불명으로 두면 사람이 줄마다 열어야 한다.
     * 앞 실행의 요청은 [withEarlierRequest] 가 본다.
     */
    private inline fun <T> retryable(work: () -> T): T = try {
        work()
    } catch (failure: RuntimeException) {
        throw failure as? PermanentJobException ?: RetryableJobException("NARRATION_UNAVAILABLE", cause = failure)
    }

    private fun stop(errorCode: String): Nothing = throw PermanentJobException(errorCode)
}

package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.asset.application.service.GeneratedFile
import foundry.domainlayer.asset.application.service.VerifyingInputStream
import foundry.domainlayer.asset.application.service.VerifyingInputStream.Fault
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.ImportRules
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.application.port.out.RenderEngine
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderDiskFullException
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.render.domain.model.RenderMemoryExceededException
import foundry.domainlayer.render.domain.model.RenderProblem
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderRequest
import foundry.domainlayer.render.domain.model.RenderTimeoutException
import foundry.domainlayer.render.domain.model.RenderedVideo
import foundry.domainlayer.render.domain.model.isRenderInputName
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.io.DeadlineInputStream
import foundry.global.transaction.requireNoTransaction
import java.io.IOException
import java.time.Duration
import java.util.UUID
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** 파일 하나를 옮기는 제한 시간. */
private val TRANSFER_TIMEOUT: Duration = Duration.ofMinutes(10)

/** 뒤로 갈수록 나쁘다. */
private val RIGHTS_ORDER = listOf(RightsStatus.CLEARED, RightsStatus.REVIEW_REQUIRED, RightsStatus.NOT_PUBLISHABLE)

/** 렌더 하나가 끝나 공간이 날 만한 시간. 기본 간격은 몇십 초라 시도를 금방 다 쓴다. */
private val DISK_RETRY_AFTER: Duration = Duration.ofMinutes(5)

/** 소리 계획은 작업 폴더를 빌린 뒤에 정해진다. 음악과 전환 효과음 하나씩의 자리를 미리 비운다. */
private val PLANNED_SOUND_BYTES = 2 * ImportRules.maxBytes(AssetKind.AUDIO)

/** 최종 위치에 저장된 완성본. `assets` 행은 [VideoRenders.record] 가 넣는다. */
class StoredRender internal constructor(
    internal val file: GeneratedFile,
    val video: RenderedVideo,
    internal val sourceIds: List<UUID>,
    val sourceMode: SourceMode,
    /** 파일을 고를 때의 값. */
    val rightsStatus: RightsStatus,
) {
    val assetId: UUID get() = file.assetId
}

/**
 * 타임라인으로 완성본을 만들어 저장한다. [prepare] 는 트랜잭션 밖에서, [record] 는 완성본을 쓰는 행과 같은 트랜잭션에서 부른다.
 *
 * 부르는 작업은 렌더하기 전에 자기가 이미 적은 완성본이 있는지 본다. 적고 나서 멈춘 작업이 다시 실행되면 [record] 는 같은 ID 로
 * 실패한다. [record] 앞에는 같은 트랜잭션에서 lease 와 작업을 만든 승인이 지금도 유효한지 확인하고, 스레드에
 * interrupt 표시가 있으면 적지 않는다.
 *
 * 외부에 요청을 보내지 않으므로 던지는 예외는 모두 다시 실행할 수 있는지를 확정한 것이다. 실행기가 있는 worker 에서만 쓰므로
 * [FinalRenderHandler] 의 설정이 저장소, 실행기와 함께 만든다.
 */
class VideoRenders(
    private val inputs: RenderInputReader,
    private val engine: RenderEngine,
    private val storage: ObjectStorage,
    private val files: GeneratedAssets,
) {
    private val json = JsonMapper.builder().build()

    /**
     * 자리가 나면 [timelineJson] 의 파일을 넣은 작업 폴더를 [work] 에 빌려준다. 목소리를 재고 소리를 계획해 렌더할 때까지 같은 파일을 쓴다.
     *
     * @throws PermanentJobException 이 입력으로는 다시 해도 같다. 실행기가 거절한 이유는 원인인 [RenderRejectedException] 에 있다
     * @throws RetryableJobException 일시 장애나 한도 초과다
     * @throws InterruptedException 작업이 회수되거나 취소됐거나, 실행기가 종료 중이다
     */
    fun <T> prepare(channelId: UUID, timelineJson: String, work: (Draft) -> T): T {
        requireNoTransaction()
        try {
            val sources = findSources(channelId, timelineJson)
            return engine.use(sources.values.sumOf { it.sizeBytes } + PLANNED_SOUND_BYTES) { workspace ->
                work(Draft(workspace, channelId, timelineJson, sources))
            }
        } catch (failure: RuntimeException) {
            throw classify(failure)
        }
    }

    /** [prepare] 가 빌려준 작업 폴더. 그 안에서만 쓴다. */
    inner class Draft internal constructor(
        private val workspace: RenderWorkspace, private val channelId: UUID, private val timelineJson: String,
        private val sources: Map<String, RenderInput>,
    ) {
        private val added = mutableSetOf<String>()

        init {
            sources.forEach(::add)
        }

        /** 소리 계획의 `narrationLufs`. 재지 못했으면 null. */
        fun measureVoices(): Int? = workspace.measureVoices(timelineJson)

        /**
         * 앞 실행이 저장만 하고 멈췄으면 그 파일을 검사해 쓴다. 거절되면 소리를 바꿔 다시 부를 수 있다.
         *
         * @param request 타임라인은 [prepare] 에 준 것에 [sounds] 만 더한 것이다
         * @param sounds 소리 계획이 쓰는 파일
         * @throws RenderRejectedException 실행기가 거절했다
         */
        fun render(request: RenderRequest, sounds: List<RenderInput> = emptyList()): StoredRender {
            require(request.channelId == channelId) { "다른 채널의 요청입니다" }
            sounds.forEach(::addSound)
            val file = GeneratedFile(channelId, request.assetId, ImportFormat.MP4)
            // 인코딩은 실행마다 조금씩 달라, 다른 실행이 먼저 저장했으면 이 영상을 버리고 저장된 것을 검사해 쓴다
            val video = produce(workspace, request, file) ?: produce(workspace, request, file)
                ?: throw RetryableJobException("RENDER_STORED_BY_ANOTHER_RUN")
            val used = sources.values + sounds
            // MOCK 인 파일은 DB 제약으로 언제나 NOT_PUBLISHABLE 이라 결과도 그렇게 된다
            return StoredRender(
                file, video, used.map { it.assetId }.distinct(),
                sourceMode = if (used.any { it.sourceMode == SourceMode.MOCK }) SourceMode.MOCK else SourceMode.LOCAL,
                rightsStatus = worst(used.map { it.rightsStatus }),
            )
        }

        /** 저장소의 소리 파일이 없거나 바뀐 것도 실행기가 거절한 소리 파일과 같게 알린다. 소리를 빼면 완성할 수 있다. */
        private fun addSound(sound: RenderInput) = try {
            add(sound.fileName, sound)
        } catch (corrupted: PermanentJobException) {
            throw RenderRejectedException(
                RejectedStage.INPUT, "소리 파일이 없거나 저장한 것과 다릅니다 assetId=${sound.assetId}",
                listOf(RenderProblem(RenderProblemCode.INPUT_FILE_UNUSABLE)), corrupted,
            )
        }

        /** 다시 계획해도 대개 같은 파일이라 한 번만 받는다. */
        private fun add(name: String, source: RenderInput) {
            if (added.add(name)) addInput(workspace, name, source)
        }
    }

    /**
     * `assets` 행을 READY 로 넣는다. 실패하면 [GeneratedAssets.record] 와 같이 부르는 쪽의 트랜잭션도 되돌린다.
     * 렌더하는 동안 입력의 권리가 철회됐을 수 있어 다시 읽는다. 이 뒤의 철회는 공개 직전의 확인이 막는다.
     */
    fun record(stored: StoredRender) {
        val current = inputs.find(stored.file.channelId, stored.sourceIds).map { it.rightsStatus }
        files.record(
            stored.file, stored.video.sha256, stored.video.sizeBytes, stored.video.durationMs, stored.sourceMode,
            worst(current + stored.rightsStatus), "완성본 타임라인 ${stored.video.timelineSha256}",
        )
    }

    private fun worst(rights: List<RightsStatus>): RightsStatus = rights.maxBy(RIGHTS_ORDER::indexOf)

    /**
     * 타임라인이 가리키는 파일. 이름으로 찾는다. 타임라인은 이 실행이 쓰는 필드만 읽고 나머지는 실행기가 검사한다.
     * 적힌 값이 저장 기록과 다르면 다른 채널의 파일이거나 권리가 바뀐 것이다. 권리는 저장 기록보다 나쁘게 적을 수 있고,
     * 그러면 적은 값을 쓴다. 상업 이용이 안 되는 음성은 파일의 권리를 확인했어도 공개할 수 없다.
     */
    private fun findSources(channelId: UUID, timelineJson: String): Map<String, RenderInput> {
        val declared = try {
            json.readTree(timelineJson).path("assets").values().toList()
        } catch (failure: JacksonException) {
            throw PermanentJobException("RENDER_INPUT_REJECTED", failure)
        }
        val ids = declared.map { it.text("id")?.let(::uuidOrNull) ?: rejectInput() }
        // 완성본에는 장면과 음성이 있어야 한다
        if (ids.isEmpty()) rejectInput()
        val ready = try {
            inputs.find(channelId, ids)
        } catch (failure: RuntimeException) {
            throw RetryableJobException("RENDER_DATABASE_UNAVAILABLE", cause = failure)
        }.associateBy { it.assetId.toString() }
        val sources = declared.associate { asset ->
            val name = asset.text("file").orEmpty()
            val source = ready[asset.text("id")]
            val rights = RightsStatus.entries.find { it.name == asset.text("rightsStatus") }
            if (source == null || rights == null || !isRenderInputName(name) || !asset.describes(source, name)) rejectInput()
            if (worst(listOf(rights, source.rightsStatus)) != rights) rejectInput()
            name to source.withRights(rights)
        }
        if (ids.toSet().size != declared.size || sources.size != declared.size) rejectInput()
        return sources
    }

    private fun JsonNode.describes(source: RenderInput, name: String): Boolean {
        val duration = path("durationMs")
        return text("kind") == source.kind.name && text("sha256") == source.sha256 &&
            name.substringAfterLast('.') == source.extension &&
            (if (duration.isMissingNode) null else duration.longValue(-1)) == source.durationMs?.toLong()
    }

    /** 다른 실행이 먼저 저장했으면 null. */
    private fun produce(workspace: RenderWorkspace, request: RenderRequest, file: GeneratedFile): RenderedVideo? {
        val reused = addExisting(workspace, file)
        val video = workspace.render(request.timelineJson, request.soundPlanJson)
        return video.takeIf { reused || store(workspace, video, file) }
    }

    private fun addExisting(workspace: RenderWorkspace, file: GeneratedFile): Boolean {
        val source = try {
            storage.open(file.key)
        } catch (_: ObjectMissingException) {
            return false
        }
        try {
            DeadlineInputStream(source, TRANSFER_TIMEOUT).use(workspace::addExisting)
        } catch (failure: IOException) {
            throw StorageUnavailableException("저장한 완성본을 읽지 못했습니다", failure)
        }
        return true
    }

    private fun addInput(workspace: RenderWorkspace, name: String, source: RenderInput) {
        val body = try {
            storage.open(source.objectKey)
        } catch (failure: ObjectMissingException) {
            throw PermanentJobException("RENDER_INPUT_CORRUPTED", failure)
        }
        val verified = VerifyingInputStream(DeadlineInputStream(body, TRANSFER_TIMEOUT), source.sizeBytes, source.sha256)
        try {
            verified.use { workspace.addInput(name, it) }
        } catch (failure: IOException) {
            throw when (verified.fault) {
                Fault.SHORT, Fault.LONG, Fault.HASH -> PermanentJobException("RENDER_INPUT_CORRUPTED", failure)
                Fault.SOURCE, null -> StorageUnavailableException("입력 파일을 읽지 못했습니다", failure)
            }
        }
    }

    /** 응답만 잃었으면 다음 실행이 저장된 파일을 찾는다. 이미 다른 파일이 있으면 false. */
    private fun store(workspace: RenderWorkspace, video: RenderedVideo, file: GeneratedFile): Boolean =
        VerifyingInputStream(workspace.open(), video.sizeBytes, video.sha256).use {
            storage.putIfAbsent(file.key, it, video.sizeBytes, file.format.mediaType, TRANSFER_TIMEOUT)
        }

    private fun classify(failure: RuntimeException): RuntimeException = when (failure) {
        is PermanentJobException, is RetryableJobException -> failure
        is RenderRejectedException -> PermanentJobException(
            when (failure.stage) {
                RejectedStage.INPUT -> "RENDER_INPUT_REJECTED"
                RejectedStage.CHECK -> "RENDER_CHECK_FAILED"
            },
            failure, failure.problems.map { JobProblem(it.code.name, it.sceneNo) },
        )
        is RenderTimeoutException -> RetryableJobException("RENDER_TIMEOUT", cause = failure)
        is RenderMemoryExceededException -> RetryableJobException("RENDER_MEMORY_EXCEEDED", cause = failure)
        is RenderDiskFullException -> RetryableJobException("RENDER_DISK_FULL", DISK_RETRY_AFTER, failure)
        is StorageUnavailableException -> RetryableJobException("RENDER_STORAGE_UNAVAILABLE", cause = failure)
        else -> RetryableJobException("RENDER_FAILED", cause = failure)
    }

    private fun JsonNode.text(name: String): String? = path(name).stringValue(null)

    private fun uuidOrNull(text: String): UUID? = try {
        UUID.fromString(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun rejectInput(): Nothing = throw PermanentJobException("RENDER_INPUT_REJECTED")
}

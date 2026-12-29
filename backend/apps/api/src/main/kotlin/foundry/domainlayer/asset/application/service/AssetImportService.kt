package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.VerifyingInputStream.Fault
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetStateConflictException
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.asset.domain.model.ImportRules
import foundry.domainlayer.asset.domain.model.NewAsset
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.asset.domain.model.UploadInterruptedException
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import foundry.global.io.DeadlineInputStream
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.util.UUID

/** 접수할 때 신고한 값. [sha256] 과 [sizeBytes] 가 다른 파일은 저장하지 않는다. */
class NewUpload(
    val channelId: UUID,
    val kind: AssetKind,
    val mediaType: String,
    val sizeBytes: Long,
    val sha256: String,
    val durationMs: Int?,
    val sourceNote: String,
)

/**
 * 외부에서 만든 파일을 가져온다(ADR-033). 접수, 올리기, 확정 순서다.
 *
 * 파일을 옮기는 동안 DB 연결을 잡지 않도록 `@Transactional` 을 쓰지 않고 짧은 트랜잭션을 블록으로 연다.
 */
@Service
@Profile("api")
class AssetImportService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val assets: AssetStore,
    private val storage: ObjectStorage,
    private val audit: AuditStore,
    private val limits: TransferLimits,
    private val transactions: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 파일을 올릴 자리를 만든다. 최종 위치는 이때 정해진다. */
    fun create(
        actor: Actor,
        upload: NewUpload,
        request: IdempotentRequest,
        traceId: String,
        respond: (Asset) -> StoredResponse,
    ): StoredResponse = transactions.execute {
        access.require(actor, upload.channelId, ChannelAction.IMPORT_ASSET)
        requests.run(RequestScope(actor.userId, upload.channelId), request) {
            requireStorage()
            val format = ImportRules.check(upload.kind, upload.mediaType, upload.sizeBytes, upload.durationMs)
            val id = UUID.randomUUID()
            val asset = assets.insert(
                NewAsset(
                    id = id,
                    channelId = upload.channelId,
                    kind = upload.kind,
                    mediaType = upload.mediaType,
                    objectKey = FinalKey(upload.channelId, id, format.extension),
                    sha256 = upload.sha256,
                    sizeBytes = upload.sizeBytes,
                    durationMs = upload.durationMs,
                    sourceMode = SourceMode.MANUAL_IMPORT,
                    rightsStatus = RightsStatus.REVIEW_REQUIRED,
                    sourceNote = upload.sourceNote,
                    ttl = UPLOAD_TTL,
                ),
            )
            audit.record(AuditEvent(actor.userId, asset.channelId, "ASSET_UPLOAD_REQUESTED", "ASSET", id, traceId))
            respond(asset)
        }
    }

    /** 본문을 확인하며 임시 위치에 저장한다. [length] 는 요청의 `Content-Length` 다. */
    fun upload(actor: Actor, assetId: UUID, length: Long, body: InputStream) {
        val asset = findImportable(actor, assetId)
        requireStorage()
        requirePending(asset)
        if (length != asset.sizeBytes) unprocessable("sizeBytes", "접수한 크기 ${asset.sizeBytes}바이트와 다릅니다")
        limits.upload {
            val key = TempKey.next(asset.channelId, asset.id)
            store(asset, key, body)
            if (!assets.attachUpload(asset.id, key)) {
                discard(key)
                throw AssetStateConflictException("올리는 동안 만료됐거나 이미 확정됐습니다")
            }
        }
    }

    /**
     * 올린 파일을 최종 위치로 옮기고 READY 로 바꾼다.
     *
     * 최종 object 만 멱등 기록보다 먼저 쓴다. 긴 전송을 트랜잭션 밖에 두기 위해서이고, 내용이 접수한 해시로
     * 정해져 있어 여러 번 써도 결과가 같다. 그래서 저장된 응답이 있는지는 전송 전에 따로 확인한다.
     */
    fun complete(
        actor: Actor,
        assetId: UUID,
        request: IdempotentRequest,
        traceId: String,
        respond: (Asset) -> StoredResponse,
    ): StoredResponse {
        val asset = findImportable(actor, assetId)
        val scope = RequestScope(actor.userId, asset.channelId)
        findResponse(scope, request)?.let { return it }
        if (asset.status != AssetStatus.READY) {
            requirePending(asset)
            val uploaded = asset.tempKey ?: throw AssetStateConflictException("아직 파일을 올리지 않았습니다")
            requireStorage()
            limits.complete { secureFinal(asset, uploaded) }
        }
        return transactions.execute {
            // 옮기는 동안 권한이 바뀌었을 수 있다
            access.require(actor, asset.channelId, ChannelAction.IMPORT_ASSET)
            requests.run(scope, request) {
                if (assets.markReady(asset.id)) {
                    val event = AuditEvent(
                        actor.userId, asset.channelId, "ASSET_UPLOAD_COMPLETED", "ASSET", asset.id, traceId,
                    )
                    audit.record(event)
                }
                val current = findImportable(actor, asset.id)
                if (current.status != AssetStatus.READY) {
                    log.error("확정하는 동안 만료돼 최종 object 만 남았습니다: {}", asset.objectKey.value)
                    throw AssetStateConflictException("확정하는 동안 만료됐습니다")
                }
                respond(current)
            }
        }
    }

    private fun findImportable(actor: Actor, assetId: UUID): Asset {
        val asset = assets.findByMember(assetId, actor.userId) ?: throw ResourceNotFoundException()
        access.require(actor, asset.channelId, ChannelAction.IMPORT_ASSET)
        return asset
    }

    private fun requireStorage() {
        if (!storage.enabled) throw StorageUnavailableException("저장소가 설정되지 않았습니다")
    }

    private fun requirePending(asset: Asset) {
        if (asset.status == AssetStatus.READY) throw AssetStateConflictException("이미 확정한 파일입니다")
        if (asset.status == AssetStatus.EXPIRED || asset.overdue) {
            throw AssetStateConflictException("기한이 지났습니다. 새로 접수합니다")
        }
    }

    /** 처음 온 요청이면 null 이고 기록을 남기지 않는다. 다른 요청에 쓴 키면 전송하기 전에 거절된다. */
    private fun findResponse(scope: RequestScope, request: IdempotentRequest): StoredResponse? = try {
        transactions.execute { requests.run(scope, request) { throw NotRecordedException() } }
    } catch (_: NotRecordedException) {
        null
    }

    private fun store(asset: Asset, key: TempKey, body: InputStream) {
        val source = PushbackInputStream(DeadlineInputStream(body, limits.uploadTime), ImportRules.HEAD_BYTES)
        val head = try {
            source.readNBytes(ImportRules.HEAD_BYTES)
        } catch (e: IOException) {
            throw UploadInterruptedException(e)
        }
        if (!ImportRules.formatOf(asset.mediaType).matches(head)) {
            unprocessable("mediaType", "내용이 ${asset.mediaType} 이 아닙니다")
        }
        source.unread(head)
        val verified = VerifyingInputStream(source, asset.sizeBytes, asset.sha256)
        try {
            storage.put(key, verified, asset.sizeBytes, limits.uploadTime)
        } catch (e: StorageUnavailableException) {
            when (verified.fault) {
                Fault.HASH -> unprocessable("sha256", "접수한 SHA-256 과 다릅니다")
                Fault.LONG -> unprocessable("sizeBytes", "접수한 크기보다 큽니다")
                Fault.SHORT, Fault.SOURCE -> throw UploadInterruptedException(e)
                null -> throw e
            }
        }
    }

    /** 실패해도 정리 작업이 지운다. 유예([PURGE_GRACE])를 넘겨 정리가 이미 끝난 파일만 예외다. */
    private fun discard(key: TempKey) = try {
        storage.delete(key)
    } catch (e: StorageUnavailableException) {
        log.warn("임시 파일을 지우지 못했습니다: {}", key.value, e)
    }

    /** 최종 위치에 접수한 내용이 있게 한다. 이미 있으면 덮어쓰지 않고, 남은 제한 시간 안에 다시 읽어 확인한다. */
    private fun secureFinal(asset: Asset, uploaded: TempKey) {
        val startedAt = System.nanoTime()
        if (!storage.exists(asset.objectKey) && copyToFinal(asset, uploaded)) return
        val remaining = COMPLETE_TIMEOUT.minusNanos(System.nanoTime() - startedAt)
        val stored = DeadlineInputStream(storage.open(asset.objectKey), remaining)
        val existing = VerifyingInputStream(stored, asset.sizeBytes, asset.sha256)
        try {
            existing.use { it.transferTo(OutputStream.nullOutputStream()) }
        } catch (e: IOException) {
            if (existing.fault == Fault.SOURCE) throw StorageUnavailableException("최종 object 를 읽지 못했습니다", e)
            log.error("최종 위치에 다른 내용이 있습니다({}): {}", existing.fault, asset.objectKey.value)
            throw AssetStateConflictException("최종 위치에 다른 내용이 있습니다. 새로 접수합니다")
        }
    }

    /** 이미 있거나 결과를 몰랐지만 저장된 것이 확인되면 false 다. */
    private fun copyToFinal(asset: Asset, uploaded: TempKey): Boolean {
        val source = try {
            storage.open(uploaded)
        } catch (_: ObjectMissingException) {
            throw AssetStateConflictException("올린 파일이 없습니다. 다시 올립니다")
        }
        val verified = VerifyingInputStream(source, asset.sizeBytes, asset.sha256)
        return verified.use {
            try {
                storage.putIfAbsent(asset.objectKey, it, asset.sizeBytes, asset.mediaType, COMPLETE_TIMEOUT)
            } catch (e: StorageUnavailableException) {
                if (it.fault != null && it.fault != Fault.SOURCE) {
                    log.error("임시 파일이 올린 뒤에 바뀌었습니다({}): {}", it.fault, uploaded.value)
                    throw AssetStateConflictException("올린 파일이 손상됐습니다. 다시 올립니다")
                }
                // 저장됐는데 응답만 잃었을 수 있다
                if (!storage.exists(asset.objectKey)) throw e
                false
            }
        }
    }

    private fun unprocessable(name: String, reason: String): Nothing =
        throw UnprocessableRequestException(mapOf(name to reason))

    /** [findResponse] 가 확인용 트랜잭션을 롤백하는 신호다. */
    private class NotRecordedException : RuntimeException()
}

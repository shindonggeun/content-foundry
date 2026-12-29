package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.asset.application.service.AssetContentService
import foundry.domainlayer.asset.application.service.AssetImportService
import foundry.domainlayer.asset.domain.model.Asset
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.web.invalid
import foundry.global.web.parseUuid
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.io.IOException
import java.io.InputStream

private const val PATH = "/api/v1/assets/{assetId}/content"
private const val BUFFER_BYTES = 64 * 1024

/** 브라우저가 화면 안에서 바로 여는 형식. SVG 와 자막은 내려받게 한다. */
private val INLINE = setOf(
    "image/png", "image/jpeg", "image/webp", "video/mp4", "audio/wav", "audio/mpeg", "audio/mp4",
)

/** 응답을 끝까지 보내지 못했다. 원인을 붙이면 Spring 이 클라이언트 끊김으로 잘못 볼 수 있어 로그에만 남긴다. */
class ContentStreamFailedException : RuntimeException("파일을 끝까지 보내지 못해 응답을 끊습니다")

/**
 * 파일 바이트를 중계한다. 요청 스레드에서 직접 읽고 쓴다. 비동기 응답 타입은 보안 필터가 비동기 디스패치를
 * 인증하지 않아 401 이 되므로 쓰지 않는다(ADR-033).
 */
@RestController
@Profile("api")
class AssetContentController(private val imports: AssetImportService, private val contents: AssetContentService) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** `Content-Type` 은 보지 않는다. 형식은 접수할 때 정했고 내용으로 확인한다. */
    @PutMapping(PATH)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun upload(@AuthenticationPrincipal session: Session, @PathVariable assetId: String, request: HttpServletRequest) {
        val asset = parseUuid("assetId", assetId)
        val length = request.contentLengthLong
        if (length < 1) invalid(HttpHeaders.CONTENT_LENGTH, "1 이상이어야 합니다")
        imports.upload(session.actor, asset, length, request.inputStream)
    }

    /** `HEAD` 도 여기로 온다. 헤더만 쓰고 저장소를 읽지 않는다. */
    @GetMapping(PATH)
    fun download(
        @AuthenticationPrincipal session: Session,
        @PathVariable assetId: String,
        @RequestParam(required = false) download: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val asset = contents.findReadable(session.actor, parseUuid("assetId", assetId))
        val attachment = download != null || asset.mediaType !in INLINE
        // Range 는 GET 에만 뜻이 있다
        if (request.method == HttpMethod.HEAD.name()) return response.describe(asset, null, attachment)
        val range = parseRange(
            request.getHeader(HttpHeaders.RANGE), request.getHeader(HttpHeaders.IF_RANGE), asset.etag, asset.sizeBytes,
        )
        contents.read(asset, range) { source ->
            response.describe(asset, range, attachment)
            copy(asset, source, response, range?.length ?: asset.sizeBytes)
        }
    }

    private fun HttpServletResponse.describe(asset: Asset, range: ByteRange?, attachment: Boolean) {
        status = (if (range == null) HttpStatus.OK else HttpStatus.PARTIAL_CONTENT).value()
        contentType = asset.mediaType
        setContentLengthLong(range?.length ?: asset.sizeBytes)
        range?.let { setHeader(HttpHeaders.CONTENT_RANGE, "bytes ${it.first}-${it.last}/${asset.sizeBytes}") }
        setHeader(HttpHeaders.ACCEPT_RANGES, "bytes")
        setHeader(HttpHeaders.ETAG, asset.etag)
        setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store")
        setHeader("Content-Security-Policy", "sandbox; default-src 'none'")
        setHeader("Cross-Origin-Resource-Policy", "same-origin")
        val name = "${asset.id}.${asset.objectKey.extension}"
        setHeader(HttpHeaders.CONTENT_DISPOSITION, "${if (attachment) "attachment" else "inline"}; filename=\"$name\"")
    }

    /** 저장소를 못 읽거나 제한 시간을 넘으면 실패시키고, 클라이언트가 끊었으면 조용히 끝낸다. */
    private fun copy(asset: Asset, source: InputStream, response: HttpServletResponse, length: Long) {
        val buffer = ByteArray(BUFFER_BYTES)
        var remaining = length
        while (remaining > 0) {
            val count = try {
                source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            } catch (e: IOException) {
                sourceFailed(asset, response, e)
            }
            if (count < 0) sourceFailed(asset, response, null)
            try {
                response.outputStream.write(buffer, 0, count)
            } catch (e: IOException) {
                log.debug("클라이언트가 받다가 끊었습니다", e)
                return
            }
            remaining -= count
        }
    }

    /** 아직 보내지 않았으면 헤더를 지우고 503 으로, 이미 보냈으면 연결을 끊어 알린다. */
    private fun sourceFailed(asset: Asset, response: HttpServletResponse, cause: IOException?): Nothing {
        if (!response.isCommitted) {
            response.reset()
            throw StorageUnavailableException("파일을 읽지 못했습니다", cause)
        }
        log.error("파일을 끝까지 보내지 못했습니다: {}", asset.id, cause)
        throw ContentStreamFailedException()
    }

    private val Asset.etag get() = "\"$sha256\""
}

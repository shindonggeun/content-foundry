package foundry.domainlayer.content.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.application.service.ArchiveService
import foundry.global.web.ApiErrorWriter
import foundry.global.web.ErrorCode
import foundry.global.web.parseUuid
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.dao.UncategorizedDataAccessException
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestController
@Profile("api")
class ArchiveController(private val archives: ArchiveService) {
    @RequestMapping("/api/v1/channels/{channelId}/archive", method = [RequestMethod.PUT, RequestMethod.DELETE])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun channel(@AuthenticationPrincipal session: Session, @PathVariable channelId: String, request: HttpServletRequest) =
        archives.channel(session.actor, parseUuid("channelId", channelId), request.method == "PUT", request.traceId)

    @RequestMapping("/api/v1/contents/{contentId}/archive", method = [RequestMethod.PUT, RequestMethod.DELETE])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun content(@AuthenticationPrincipal session: Session, @PathVariable contentId: String, request: HttpServletRequest) =
        archives.content(session.actor, parseUuid("contentId", contentId), request.method == "PUT", request.traceId)
}

@RestControllerAdvice
@Profile("api")
@Order(Ordered.HIGHEST_PRECEDENCE)
class ArchiveConflictHandler(private val archives: ArchiveStore, private val errors: ApiErrorWriter) {
    @ExceptionHandler
    fun handle(error: UncategorizedDataAccessException, request: HttpServletRequest, response: HttpServletResponse) {
        if (!archives.isArchivedWrite(error)) throw error
        errors.write(
            request, response, ErrorCode.CONTENT_STATE_CONFLICT,
            message = "보관한 채널이나 콘텐츠입니다. 보관을 해제한 뒤 다시 시도하세요.",
        )
    }
}

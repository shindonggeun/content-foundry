package foundry.domainlayer.notification.adapter.`in`.web

import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.notification.application.service.NotificationService
import foundry.domainlayer.notification.application.service.NotificationSettings
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationPosition
import foundry.domainlayer.notification.domain.model.NotificationView
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.global.web.TextField
import foundry.global.web.invalid
import foundry.global.web.parseLimit
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

private const val MUTED_KIND = "/api/v1/notification-settings/muted-kinds/{kind}"
private const val QUIET_HOURS = "/api/v1/notification-settings/quiet-hours"
private val TIME_FORMAT = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")
private val START = TextField("start", 5..5, TIME_FORMAT)
private val END = TextField("end", 5..5, TIME_FORMAT)
private val ZONE_ID = TextField("zoneId", 1..80)

/** [text] 는 종류마다 정한 문구다. */
class NotificationResponse(
    val notificationId: UUID,
    val kind: NotificationKind,
    val channelId: UUID?,
    val subjectType: SubjectType,
    val subjectId: UUID?,
    val text: String,
    val occurredAt: Instant,
    val readAt: Instant?,
)

class NotificationPageResponse(val items: List<NotificationResponse>, val nextCursor: String?)

class QuietHoursResponse(val start: String, val end: String, val zoneId: String)

class NotificationSettingsResponse(val mutedKinds: List<NotificationKind>, val quietHours: QuietHoursResponse?)

/** 호출자의 알림함과 설정. 쓰는 요청은 모두 같은 결과로 되풀이할 수 있어 멱등 키를 받지 않는다. */
@RestController
@Profile("api")
class NotificationController(private val notifications: NotificationService) {
    @GetMapping("/api/v1/notifications")
    fun list(
        @AuthenticationPrincipal session: Session,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) limit: String?,
    ): NotificationPageResponse {
        val page = notifications.list(session.actor, cursor?.let(::parseCursor), parseLimit(limit))
        return NotificationPageResponse(page.items.map { it.toResponse() }, page.next?.toCursor())
    }

    @PutMapping("/api/v1/notifications/{notificationId}/read")
    fun markRead(@AuthenticationPrincipal session: Session, @PathVariable notificationId: String): NotificationResponse =
        notifications.markRead(session.actor, parseUuid("notificationId", notificationId)).toResponse()

    @GetMapping("/api/v1/notification-settings")
    fun settings(@AuthenticationPrincipal session: Session): NotificationSettingsResponse =
        notifications.settings(session.actor).toResponse()

    @PutMapping(MUTED_KIND)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun mute(@AuthenticationPrincipal session: Session, @PathVariable kind: String) =
        notifications.mute(session.actor, parseKind(kind))

    @DeleteMapping(MUTED_KIND)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unmute(@AuthenticationPrincipal session: Session, @PathVariable kind: String) =
        notifications.unmute(session.actor, parseKind(kind))

    @PutMapping(QUIET_HOURS, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun saveQuietHours(@AuthenticationPrincipal session: Session, request: HttpServletRequest): QuietHoursResponse {
        val body = request.readTextFields(START, END, ZONE_ID)
        return notifications.saveQuietHours(
            session.actor, minuteOf(body.getValue("start")), minuteOf(body.getValue("end")), body.getValue("zoneId"),
        ).toResponse()
    }

    @DeleteMapping(QUIET_HOURS)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun clearQuietHours(@AuthenticationPrincipal session: Session) = notifications.clearQuietHours(session.actor)

    private fun parseKind(value: String): NotificationKind =
        NotificationKind.entries.find { it.name == value } ?: invalid("kind", "모르는 종류입니다")

    private fun parseCursor(value: String): NotificationPosition {
        val (micros, id) = CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
        return NotificationPosition(Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
    }

    /** DB 시각은 마이크로초까지라 잃는 값이 없다. */
    private fun NotificationPosition.toCursor() = "${ChronoUnit.MICROS.between(Instant.EPOCH, createdAt)}_$id"

    private fun NotificationView.toResponse() =
        NotificationResponse(id, kind, channelId, subjectType, subjectId, kind.text, occurredAt, readAt)

    private fun NotificationSettings.toResponse() =
        NotificationSettingsResponse(mutedKinds.sorted(), quietHours?.toResponse())

    private fun QuietHours.toResponse() = QuietHoursResponse(timeOf(startMinute), timeOf(endMinute), zoneId)

    private fun minuteOf(time: String) = time.substringBefore(':').toInt() * 60 + time.substringAfter(':').toInt()

    private fun timeOf(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

    private companion object {
        val CURSOR = Regex("([0-9]{1,18})_([0-9a-f-]{36})")
    }
}

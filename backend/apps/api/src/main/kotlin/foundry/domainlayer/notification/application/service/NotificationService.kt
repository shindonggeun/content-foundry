package foundry.domainlayer.notification.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationPosition
import foundry.domainlayer.notification.domain.model.NotificationView
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.time.ZoneId
import java.util.UUID

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class NotificationPage(val items: List<NotificationView>, val next: NotificationPosition?)

class NotificationSettings(val mutedKinds: Set<NotificationKind>, val quietHours: QuietHours?)

/** 호출자의 알림함과 설정. 끈 종류와 조용한 시간은 푸시에만 적용하고 알림함에는 모두 남는다. */
@Service
@Profile("api")
class NotificationService(private val notifications: NotificationStore) {
    fun list(actor: Actor, before: NotificationPosition?, limit: Int): NotificationPage {
        val found = notifications.list(actor, before, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return NotificationPage(items, last?.let { NotificationPosition(it.createdAt, it.id) })
    }

    fun markRead(actor: Actor, id: UUID): NotificationView =
        notifications.markRead(actor, id) ?: throw ResourceNotFoundException()

    fun settings(actor: Actor) =
        NotificationSettings(notifications.mutedKinds(actor.userId), notifications.quietHours(actor.userId))

    fun mute(actor: Actor, kind: NotificationKind) = notifications.mute(actor.userId, kind)

    fun unmute(actor: Actor, kind: NotificationKind) = notifications.unmute(actor.userId, kind)

    /** [startMinute] 와 [endMinute] 는 자정부터 센 분이다. */
    fun saveQuietHours(actor: Actor, startMinute: Int, endMinute: Int, zoneId: String): QuietHours {
        val reasons = buildMap {
            if (startMinute == endMinute) put("end", "start 와 달라야 합니다")
            if (zoneId !in ZoneId.getAvailableZoneIds()) put("zoneId", "모르는 zoneId 입니다. Asia/Seoul 처럼 적습니다")
        }
        if (reasons.isNotEmpty()) throw UnprocessableRequestException(reasons)
        return QuietHours(startMinute, endMinute, zoneId).also { notifications.saveQuietHours(actor.userId, it) }
    }

    fun clearQuietHours(actor: Actor) = notifications.clearQuietHours(actor.userId)
}

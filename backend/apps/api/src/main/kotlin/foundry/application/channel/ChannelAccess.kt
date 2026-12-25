package foundry.application.channel

import foundry.application.ActionNotAllowedException
import foundry.application.ResourceNotFoundException
import foundry.application.auth.Actor
import org.springframework.stereotype.Service
import java.util.UUID

/** 채널 범위의 요청은 모두 여기서 권한을 확인한다. */
@Service
class ChannelAccess(private val channels: ChannelStore) {
    /**
     * 채널을 따로 조회하지 않으므로 없는 채널과 멤버가 아닌 채널의 결과가 같다(ADR-020).
     * @throws ResourceNotFoundException 채널이 없거나 멤버가 아니다
     * @throws ActionNotAllowedException 멤버지만 역할이 모자란다
     */
    fun require(actor: Actor, channelId: UUID, action: ChannelAction) {
        val role = channels.roleOf(channelId, actor.userId) ?: throw ResourceNotFoundException()
        if (role < action.minimumRole) throw ActionNotAllowedException()
    }
}

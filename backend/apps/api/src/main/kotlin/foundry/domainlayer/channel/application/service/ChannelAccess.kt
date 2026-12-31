package foundry.domainlayer.channel.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * 채널 ID 를 받는 요청의 권한을 확인한다.
 *
 * 작업이나 파일의 ID 로 조회하는 요청은 채널을 모르므로 각 저장소의 `findByMember` 가 멤버십을 조인해 같은 404 를 만든다.
 */
@Service
class ChannelAccess(private val channels: ChannelStore) {
    /**
     * 채널을 따로 조회하지 않으므로 없는 채널과 멤버가 아닌 채널의 결과가 같다(ADR-020).
     * @return 이 요청에서 읽은 역할
     * @throws ResourceNotFoundException 채널이 없거나 멤버가 아니다
     * @throws ActionNotAllowedException 멤버지만 역할이 모자란다
     */
    fun require(actor: Actor, channelId: UUID, action: ChannelAction): ChannelRole {
        val role = channels.roleOf(channelId, actor.userId) ?: throw ResourceNotFoundException()
        if (role < action.minimumRole) throw ActionNotAllowedException()
        return role
    }

    /** 접수한 뒤에 도는 작업이, 그 일을 시킨 사람이 지금도 시킬 수 있는지 본다. 멤버가 아니면 false. */
    fun allows(userId: UUID, channelId: UUID, action: ChannelAction): Boolean =
        channels.roleOf(channelId, userId).let { it != null && it >= action.minimumRole }
}

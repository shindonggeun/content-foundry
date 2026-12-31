package foundry.support

import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelRole
import java.util.UUID

/** 누구나 모든 채널에서 [role] 이다. null 이면 멤버가 아니다. */
fun channelAccess(role: ChannelRole?) = ChannelAccess(
    object : ChannelStore {
        override fun roleOf(channelId: UUID, userId: UUID) = role
        override fun insert(id: UUID, channel: NewChannel): Channel = error("쓰지 않는다")
        override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) = error("쓰지 않는다")
        override fun findByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> = error("쓰지 않는다")
    },
)

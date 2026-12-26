package foundry.support

import foundry.application.channel.Channel
import foundry.application.channel.ChannelAccess
import foundry.application.channel.ChannelRole
import foundry.application.channel.ChannelStore
import foundry.application.channel.NewChannel
import java.util.UUID

/** 누구나 모든 채널에서 [role] 이다. null 이면 멤버가 아니다. */
fun channelAccess(role: ChannelRole?) = ChannelAccess(
    object : ChannelStore {
        override fun roleOf(channelId: UUID, userId: UUID) = role
        override fun insert(id: UUID, channel: NewChannel): Channel = error("쓰지 않는다")
        override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) = error("쓰지 않는다")
        override fun findByMember(userId: UUID, after: String?, limit: Int): List<Channel> = error("쓰지 않는다")
    },
)

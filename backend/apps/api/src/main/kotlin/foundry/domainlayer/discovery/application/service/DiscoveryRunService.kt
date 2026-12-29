package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.discovery.domain.model.DiscoverySummary
import org.springframework.stereotype.Service
import java.util.UUID

private const val RECENT_RUNS = 20

/** 접수는 `JobService` 가 맡는다. */
@Service
class DiscoveryRunService(private val access: ChannelAccess, private val runs: DiscoveryRunStore) {
    /** 최근 실행과 출처별 결과. 사람이 접수한 것과 예약한 것이 함께 있다. */
    fun listRecent(actor: Actor, channelId: UUID): List<DiscoverySummary> {
        access.require(actor, channelId, ChannelAction.VIEW)
        return runs.findRecent(channelId, RECENT_RUNS)
    }
}

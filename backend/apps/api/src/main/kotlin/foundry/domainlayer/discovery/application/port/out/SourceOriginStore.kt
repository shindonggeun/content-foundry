package foundry.domainlayer.discovery.application.port.out

import java.util.UUID

/** 원문 버전이 어느 원자료에서 왔는지. 채널 안에서 원문 버전마다 한 번 정하면 바꿀 수 없다. */
interface SourceOriginStore {
    /** 부르는 쪽의 트랜잭션이 끝날 때까지 이 채널의 원천을 다른 요청이 정하지 못하게 한다. */
    fun lock(channelId: UUID)

    /**
     * [versionIds] 가운데 원천이 정해진 것. 자기 원천이 없으면 같은 주소의 다른 버전이 가진 원천을 이어받는다.
     * 둘 다 없거나 이 채널의 원문이 아니면 빠진다.
     */
    fun find(channelId: UUID, versionIds: Set<UUID>): Map<UUID, UUID>

    /** [lock] 을 잡고 정한 원천을 넣는다. 이미 있는 것은 그대로 둔다. */
    fun add(channelId: UUID, origins: Map<UUID, UUID>)
}

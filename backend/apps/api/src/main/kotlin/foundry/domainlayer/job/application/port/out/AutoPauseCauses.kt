package foundry.domainlayer.job.application.port.out

import foundry.domainlayer.job.domain.model.AutoPauseCause
import java.util.UUID

/** 정지할 채널을 찾는다. 이미 정지한 채널은 빼고, 채널이나 전체를 마지막으로 재개하기 전에 끝난 작업은 세지 않는다. */
interface AutoPauseCauses {
    /** 채널마다 하나. */
    fun findAll(): List<AutoPauseCause>

    /** 작업을 잠그지 않는다. 수락은 작업을 잠근 채 정지 잠금을 기다리므로, 잠그면 교착한다. */
    fun find(channelId: UUID): AutoPauseCause?
}

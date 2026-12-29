package foundry.domainlayer.job.application.port.out

import foundry.domainlayer.job.domain.model.ContentProgress
import java.util.UUID

fun interface ContentProgressStore {
    /** 한 문장으로 읽는다. 콘텐츠가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(contentId: UUID, userId: UUID): ContentProgress?
}

package foundry.domainlayer.content.application.port.out

import java.util.UUID

interface ArchiveStore {
    /** 콘텐츠 ID가 없으면 채널 전체를 대상으로 한다. 보관 상태를 바꿀 때까지 행을 잠근다. */
    fun lockedStatus(channelId: UUID, contentId: UUID?): Boolean?
    fun blocker(channelId: UUID, contentId: UUID?): String?
    fun setArchived(channelId: UUID, contentId: UUID?, archived: Boolean)
    fun isArchivedWrite(failure: Throwable): Boolean
}

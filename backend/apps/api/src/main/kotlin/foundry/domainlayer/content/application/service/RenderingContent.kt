package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 1차 확인의 접수와 합성 작업이 콘텐츠의 상태를 옮긴다. 콘텐츠를 잠그므로 이미 잠근 트랜잭션에서 부른다. 제작이 유효한지는 보지 않는다.
 * [start] 와 [finish] 가 false 면 그 단계의 콘텐츠가 아니고 아무것도 바꾸지 않았다.
 */
@Service
class RenderingContent(private val contents: ContentStore) {
    /** 보관한 채널이나 콘텐츠면 DB 가 거절한다. 커밋할 때까지 채널의 보관을 막는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireActive(channelId: UUID, contentId: UUID) = contents.requireActiveTarget(channelId, contentId)

    /**
     * 접수한 제작의 합성을 기다리게 한다.
     * @throws ContentStateConflictException 대본 검수를 마치지 않았거나 최종 승인을 지났다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun prepare(channelId: UUID, contentId: UUID) = prepare(channelId, contentId, ContentState::afterFirstReview)

    /**
     * 완성본의 장면 하나를 다시 만든 뒤의 합성을 기다리게 한다. 완성본이 있는지는 보지 않는다.
     * @throws ContentStateConflictException 완성본을 확인하거나 승인하거나 반려한 콘텐츠가 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun prepareRemake(channelId: UUID, contentId: UUID) = prepare(channelId, contentId, ContentState::afterSceneRemake)

    private fun prepare(channelId: UUID, contentId: UUID, after: (ContentState) -> ContentState?) {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        val next = after(content.state) ?: throw ContentStateConflictException(content.state)
        if (content.state != next) contents.changeState(content, next)
    }

    /** 다시 실행한 작업이면 이미 `RENDERING` 이라 그대로 둔다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun start(channelId: UUID, contentId: UUID): Boolean {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        if (content.state == ContentState.RENDERING) return true
        if (content.state != ContentState.RENDER_READY) return false
        contents.changeState(content, ContentState.RENDERING)
        return true
    }

    /** 완성본을 사람이 확인할 차례로 옮긴다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun finish(channelId: UUID, contentId: UUID): Boolean {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        if (content.state != ContentState.RENDERING) return false
        contents.changeState(content, ContentState.REVIEW_REQUIRED)
        return true
    }
}

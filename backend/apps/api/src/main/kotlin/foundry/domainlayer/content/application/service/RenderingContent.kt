package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ContentState
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 합성 작업이 콘텐츠의 상태를 옮긴다. 콘텐츠를 잠그므로 이미 잠근 트랜잭션에서 부른다. 제작이 유효한지는 보지 않는다.
 * false 면 그 단계의 콘텐츠가 아니고 아무것도 바꾸지 않았다.
 */
@Service
class RenderingContent(private val contents: ContentStore) {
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

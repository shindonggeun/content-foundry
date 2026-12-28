package foundry.api.conversation

import foundry.application.conversation.AnswerStreamer
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/**
 * 받는 중인 답변에 서버가 멈춘다고 알린다. 알리지 않으면 웹 서버가 끝나지 않는 요청을 30초 기다린 뒤 끊는다.
 * phase 는 기본값(가장 큰 값)이고, 큰 것부터 멈추므로 웹 서버의 graceful 종료보다 먼저 불린다.
 */
@Component
@Profile("api")
class AnswerShutdown(private val streamer: AnswerStreamer) : SmartLifecycle {
    @Volatile
    private var running = false

    override fun start() {
        streamer.stopping = false
        running = true
    }

    override fun stop() {
        streamer.stopping = true
        running = false
    }

    override fun isRunning() = running
}

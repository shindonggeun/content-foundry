package foundry.global.role

import foundry.global.stream.LongStreams
import org.springframework.context.SmartLifecycle
import org.springframework.stereotype.Component

/**
 * 열린 스트림에 서버가 멈춘다고 알린다. 알리지 않으면 웹 서버가 끝나지 않는 요청을 30초 기다린 뒤 끊고, 조사하는 worker 는
 * 종료 유예가 지난 뒤 답변을 끊는다. phase 는 기본값(가장 큰 값)이고, 큰 것부터 멈추므로 웹 서버의 graceful 종료보다 먼저 불린다.
 */
@Component
@AnswersHere
class StreamShutdown(private val streams: List<LongStreams>) : SmartLifecycle {
    @Volatile
    private var running = false

    override fun start() {
        streams.forEach { it.stopping = false }
        running = true
    }

    override fun stop() {
        streams.forEach { it.stopping = true }
        running = false
    }

    override fun isRunning() = running
}

package foundry.global.stream

import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** 화면 서버의 프록시가 30초 침묵에서 끊는다(ADR-030). */
internal val HEARTBEAT_AFTER = 10.seconds

/** 응답을 오래 열어 두는 서비스. 서버가 멈추기 시작하면 [stopping] 이 true 가 되고, 열린 스트림이 이것을 보고 스스로 끝낸다. */
interface LongStreams {
    var stopping: Boolean
}

/** 클라이언트 하나와 이어진 스트림. [client] 는 쓰지 못하면 예외를 던진다. */
internal class StreamConnection<C>(private val client: C, private val time: TimeSource) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var wroteAt = time.markNow()

    val idle: Duration get() = wroteAt.elapsedNow()

    /** 보내지 못했으면 false. */
    fun send(write: C.() -> Unit): Boolean = try {
        client.write()
        wroteAt = time.markNow()
        true
    } catch (e: Exception) {
        log.debug("스트림을 받던 클라이언트가 끊겼습니다 cause={}", e.kinds())
        false
    }
}

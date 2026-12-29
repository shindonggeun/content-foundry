package foundry.support

import foundry.domainlayer.text.application.port.out.TextPort
import foundry.domainlayer.text.application.port.out.TextStream
import foundry.domainlayer.text.domain.model.TextEvent
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRequest
import org.junit.jupiter.api.Assertions.assertNotNull
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS

/** 테스트가 사건을 정하는 공급사. [opening] 에 끝 사건이 없으면 [ScriptedStream.emit] 으로 이어서 낸다. */
class ScriptedText : TextPort {
    override val provider = TextProvider.FAKE
    override val model = "scripted-text-1"

    @Volatile
    var opening: List<TextEvent> = emptyList()

    /** 받은 모든 요청. */
    val requests = CopyOnWriteArrayList<TextRequest>()
    private val started = LinkedBlockingQueue<ScriptedStream>()

    override fun start(request: TextRequest): TextStream {
        requests += request
        return ScriptedStream(opening).also(started::put)
    }

    /** 아직 꺼내지 않은 다음 호출. */
    fun awaitCall(): ScriptedStream {
        val stream = started.poll(10, SECONDS)
        assertNotNull(stream, "공급사를 부르지 않았다")
        return stream!!
    }

    fun reset(vararg opening: TextEvent) {
        this.opening = opening.toList()
        requests.clear()
        started.clear()
    }
}

class ScriptedStream(opening: List<TextEvent>) : TextStream {
    private val events = LinkedBlockingQueue(opening)
    private val closed = CountDownLatch(1)

    fun emit(vararg next: TextEvent) = events.addAll(next)

    val isClosed: Boolean get() = closed.count == 0L

    fun awaitClosed(): Boolean = closed.await(20, SECONDS)

    override fun next(wait: Duration): TextEvent? = events.poll(wait.toNanos(), NANOSECONDS)

    override fun close() = closed.countDown()
}

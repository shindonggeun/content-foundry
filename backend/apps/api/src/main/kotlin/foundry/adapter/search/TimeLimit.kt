package foundry.adapter.search

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.NANOSECONDS

/** 외부에 보내는 이름. 프로젝트를 밝히지 않고 브라우저인 척하지도 않는다. */
internal const val USER_AGENT = "page-reader/1.0"

/**
 * [action] 을 가상 스레드에서 돌리고 [limit] 까지만 기다린다. 넘으면 TimeoutException 이다.
 *
 * 읽기마다 제한을 걸면 한 바이트씩 보내는 서버가 전체 시간을 끝없이 늘린다. 가상 스레드는 소켓의 연결, TLS, 읽기, 쓰기
 * 어디에 막혀 있어도 interrupt 하면 소켓이 닫히며 풀린다. DNS 조회만 풀리지 않아 뒤에 남지만 기다리지 않는다.
 */
internal fun <T> within(limit: Duration, action: () -> T): T {
    val task = FutureTask(Callable(action))
    Thread.ofVirtual().name("web-lookup").start(task)
    try {
        return task.get(limit.toNanos(), NANOSECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } finally {
        task.cancel(true)
    }
}

package foundry.domainlayer.search.adapter.out.http

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.NANOSECONDS

/** 외부에 보내는 이름. 프로젝트를 밝히지 않고 브라우저인 척하지도 않는다. */
internal const val USER_AGENT = "page-reader/1.0"

/**
 * 문서 해석은 CPU 만 쓰고 중간에 멈추지 않는다. 가상 스레드에서 돌리면 답변의 전송까지 함께 쓰는 자리를 차지하고,
 * 한꺼번에 돌리면 힙이 모자란다.
 */
private val PARSERS = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().name("page-parser-", 0).factory())

/**
 * [action] 을 가상 스레드에서 돌리고 [limit] 까지만 기다린다. 넘으면 TimeoutException 이다.
 * 읽기마다 제한을 걸면 한 바이트씩 보내는 서버가 전체 시간을 끝없이 늘린다.
 *
 * 넘으면 interrupt 하지만, 가상 스레드의 소켓은 데이터를 기다릴 때만 풀린다. 계속 보내는 서버의 연결은 부른 쪽이 닫아야 한다.
 * DNS 조회는 풀리지 않아 뒤에 남지만 기다리지 않는다.
 */
internal fun <T> within(limit: Duration, action: () -> T): T {
    val task = FutureTask(Callable(action))
    Thread.ofVirtual().name("web-lookup").start(task)
    return task.outcome { get(limit.toNanos(), NANOSECONDS) }
}

/** [action] 을 해석하는 스레드에서 돌리고 기다린다. 자리가 없으면 줄을 선다. */
internal fun <T> parsing(action: () -> T): T = PARSERS.submit(Callable(action)).outcome { get() }

/** 기다리기를 그만두면 일도 취소한다. */
private fun <T> Future<T>.outcome(wait: Future<T>.() -> T): T = try {
    wait()
} catch (e: ExecutionException) {
    throw e.cause ?: e
} finally {
    cancel(true)
}

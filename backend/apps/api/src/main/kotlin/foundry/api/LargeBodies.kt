package foundry.api

import foundry.application.asset.DeadlineInputStream
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.Semaphore

/**
 * 답변 100,000자는 UTF-8 로 최대 400KB 이고, 한글을 모두 유니코드 이스케이프로 적어도 들어간다.
 * 한글로 가득 채운 60장면은 약 1,000,000바이트라 그대로 적을 때만 들어간다.
 */
private const val MAX_LARGE_BODY_BYTES = 1024 * 1024

/** 본문과 글을 메모리에 들고 있어, 요청 스레드가 모두 함께 읽으면 heap 이 모자라 서버가 꺼질 수 있다. */
private const val MAX_CONCURRENT_BODIES = 4
private val READ_TIME = Duration.ofSeconds(60)

/** 64KiB 를 넘는 JSON 본문을 받는 자리. 읽은 트리가 본문의 수십 배가 될 수 있어 받는 경로가 모두 함께 쓴다. */
@Component
@Profile("api")
class LargeBodies {
    private val slots = Semaphore(MAX_CONCURRENT_BODIES)

    /**
     * 본문을 읽기 전에 자리를 잡고 [handle] 이 끝나면 돌려준다. 읽은 뒤에 막으면 이미 메모리를 쓴 뒤다.
     * 자리가 없으면 [full] 이 만든 예외로 거절한다.
     * 권한이 없는 사용자가 자리를 모두 차지하지 못하게 권한은 이 함수를 부르기 전에 본다.
     */
    fun <T> receive(source: InputStream, full: () -> RuntimeException, handle: (ByteArray) -> T): T {
        if (!slots.tryAcquire()) throw full()
        try {
            return handle(readLargeBody(source, READ_TIME))
        } finally {
            slots.release()
        }
    }
}

/**
 * 본문을 [limit] 안에 읽는다. 자리를 잡은 채 읽으므로, 조금씩 보내는 요청이 자리를 계속 차지하지 못하게 끊는다.
 * 넘거나 도중에 끊긴 것은 서버 오류가 아니라 틀린 요청으로 답한다.
 */
internal fun readLargeBody(source: InputStream, limit: Duration): ByteArray = try {
    readBody(DeadlineInputStream(source, limit), MAX_LARGE_BODY_BYTES)
} catch (_: IOException) {
    invalid("", "본문이 제한 시간 안에 모두 오지 않았습니다")
}

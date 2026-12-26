package foundry.application.asset

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Duration

/**
 * 만든 때부터 [limit] 이 지나면 다음 읽기에서 실패한다. 상대가 조금씩만 보내거나 받으면 서버의 읽기, 쓰기 제한은
 * 매번 새로 시작하고, 블로킹 소켓 읽기는 인터럽트로도 끝나지 않아 전송 자리를 계속 잡는다.
 */
class DeadlineInputStream(source: InputStream, private val limit: Duration) : FilterInputStream(source) {
    private val startedAt = System.nanoTime()

    override fun read(): Int {
        check()
        return super.read()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        check()
        return super.read(buffer, offset, length)
    }

    private fun check() {
        if (System.nanoTime() - startedAt > limit.toNanos()) throw IOException("전송이 제한 시간 ${limit}을 넘었습니다")
    }
}

package foundry.domainlayer.asset.application.service

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat

/**
 * [source] 의 크기와 SHA-256 을 확인하며 흘려보낸다. 마지막 바이트를 내주기 전에 확인하므로, 틀린 파일은
 * 받는 쪽이 끝까지 받지 못한다. 저장소 클라이언트가 예외를 감싸므로 이유는 [fault] 에도 남긴다.
 */
class VerifyingInputStream(
    private val source: InputStream,
    private val size: Long,
    private val sha256: String,
) : InputStream() {
    /** [SOURCE] 는 [source] 를 읽지 못한 것이고 나머지는 내용이 다른 것이다. */
    enum class Fault { SHORT, LONG, HASH, SOURCE }

    var fault: Fault? = null
        private set

    private val digest = MessageDigest.getInstance("SHA-256")
    private var delivered = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        fault?.let { throw IOException("확인에 실패한 본문입니다: $it") }
        if (length == 0) return 0
        if (delivered == size) return -1
        val count = pull { source.read(buffer, offset, minOf(length.toLong(), size - delivered).toInt()) }
        if (count < 0) fail(Fault.SHORT)
        digest.update(buffer, offset, count)
        delivered += count
        if (delivered == size) {
            if (pull { source.read() } >= 0) fail(Fault.LONG)
            if (HexFormat.of().formatHex(digest.digest()) != sha256) fail(Fault.HASH)
        }
        return count
    }

    override fun close() = source.close()

    private fun pull(read: () -> Int): Int = try {
        read()
    } catch (e: IOException) {
        fail(Fault.SOURCE, e)
    }

    private fun fail(fault: Fault, cause: IOException? = null): Nothing {
        this.fault = fault
        throw IOException("본문 확인에 실패했습니다: $fault", cause)
    }
}

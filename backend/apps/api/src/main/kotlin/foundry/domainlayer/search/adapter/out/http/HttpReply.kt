package foundry.domainlayer.search.adapter.out.http

import foundry.domainlayer.search.domain.model.ToolFailure
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.net.ProtocolException
import java.util.zip.GZIPInputStream

private const val MAX_HEAD_BYTES = 32 * 1024
private const val MAX_HEADERS = 200
private const val MAX_BODY_BYTES = 2 * 1024 * 1024
private const val MAX_CHUNK_LINE_BYTES = 1024

/** 헤더, chunk 의 크기 줄, 본문을 합친 것. 본문은 한 바이트씩 오고 크기 줄만 긴 응답을 끊는다. */
private const val MAX_TOTAL_BYTES = 4 * 1024 * 1024

private val STATUS_LINE = Regex("""HTTP/1\.[01] ([1-9][0-9]{2})(?: .*)?""")
private val HEADER_NAME = Regex("""[!#$%&'*+.^_`|~0-9A-Za-z-]+""")
private val DIGITS = Regex("[0-9]+")

/** 크기 뒤의 확장은 버린다. */
private val CHUNK_SIZE = Regex("""([0-9A-Fa-f]+)[ \t]*(?:;.*)?""")

/** 읽기를 정해진 이유로 끝낸다. */
internal class ReadFailure(val reason: ToolFailure, val status: Int? = null) : Exception()

/**
 * HTTP/1.1 응답 하나. 연결을 다시 쓰지 않으므로 본문 뒤는 읽지 않는다.
 * 틀이 어긋난 응답은 짐작하지 않고 [ProtocolException] 으로 버린다.
 */
internal class HttpReply private constructor(
    val status: Int,
    private val headers: Map<String, List<String>>,
    private val input: InputStream,
) {
    /** 없거나 여러 번 왔으면 null. 바이트를 그대로 볼 수 있게 ISO-8859-1 로 읽은 값이다. */
    fun header(name: String): String? = headers[name]?.singleOrNull()

    /** 압축을 푼 본문. 받은 것도 푼 것도 2 MiB 를 넘으면 버린다. */
    fun body(): ByteArray {
        val received = received()
        return when (headers["content-encoding"]?.joinToString()?.lowercase()) {
            null, "identity" -> received
            "gzip", "x-gzip" ->
                limited(GZIPInputStream(received.inputStream()).use { it.readNBytes(MAX_BODY_BYTES + 1) })
            else -> throw ReadFailure(ToolFailure.UNSUPPORTED_TYPE)
        }
    }

    private fun received(): ByteArray {
        val encodings = headers["transfer-encoding"]
        val lengths = headers["content-length"]
        return when {
            encodings != null -> {
                // 둘이 함께 오면 어디까지가 본문인지 서버와 다르게 볼 수 있다(RFC 9112 6.3)
                if (lengths != null || encodings.singleOrNull()?.lowercase() != "chunked") malformed("transfer-encoding")
                chunks()
            }
            lengths != null -> {
                val length = lengths.singleOrNull()?.takeIf(DIGITS::matches) ?: malformed("content-length")
                exactly(length.toIntOrNull()?.takeIf { it <= MAX_BODY_BYTES } ?: throw tooLarge())
            }
            else -> limited(input.readNBytes(MAX_BODY_BYTES + 1))
        }
    }

    private fun chunks(): ByteArray {
        val body = ByteArrayOutputStream()
        while (true) {
            val digits = CHUNK_SIZE.matchEntire(input.line(MAX_CHUNK_LINE_BYTES))?.groupValues?.get(1) ?: malformed("chunk")
            val size = digits.toIntOrNull(radix = 16)?.takeIf { it <= MAX_BODY_BYTES - body.size() } ?: throw tooLarge()
            if (size == 0) return body.toByteArray()
            body.write(exactly(size))
            if (input.line(MAX_CHUNK_LINE_BYTES).isNotEmpty()) malformed("chunk")
        }
    }

    /** 덜 받았으면 버린다. 잘린 본문을 온전한 원문으로 저장하지 않는다. */
    private fun exactly(count: Int): ByteArray =
        input.readNBytes(count).also { if (it.size < count) throw EOFException() }

    private fun limited(bytes: ByteArray): ByteArray = if (bytes.size > MAX_BODY_BYTES) throw tooLarge() else bytes

    companion object {
        /** 중간 응답(1xx)은 건너뛴다. 헤더의 한도는 건너뛴 것까지 합쳐 센다. */
        fun read(stream: InputStream): HttpReply {
            val input = BufferedInputStream(Counted(stream))
            var bytes = MAX_HEAD_BYTES
            var lines = MAX_HEADERS
            fun line(): String {
                if (lines-- == 0) throw tooLarge()
                return input.line(bytes).also { bytes -= it.length + 2 }
            }
            while (true) {
                val status = STATUS_LINE.matchEntire(line())?.groupValues?.get(1)?.toInt() ?: malformed("status")
                val headers = mutableMapOf<String, MutableList<String>>()
                generateSequence { line().ifEmpty { null } }.forEach { header ->
                    val name = header.substringBefore(':', "")
                    // 이름과 콜론 사이의 공백이나, 앞줄을 잇는 줄도 여기서 걸린다
                    if (!HEADER_NAME.matches(name)) malformed("header")
                    headers.getOrPut(name.lowercase()) { mutableListOf() } += header.substringAfter(':').trim(' ', '\t')
                }
                // 101 은 다른 프로토콜로 바꾸겠다는 마지막 응답이다
                if (status >= 200 || status == 101) return HttpReply(status, headers, input)
            }
        }

        /** 줄 끝을 뗀 한 줄. [limit] 바이트 안에 끝나지 않으면 버린다. 글자 하나가 한 바이트다. */
        private fun InputStream.line(limit: Int): String {
            val line = ByteArrayOutputStream()
            while (line.size() < limit) {
                val byte = read()
                if (byte < 0) throw EOFException()
                if (byte != '\n'.code) {
                    line.write(byte)
                    continue
                }
                val text = line.toString(Charsets.ISO_8859_1).removeSuffix("\r")
                if ('\r' in text || '\u0000' in text) malformed("line")
                return text
            }
            throw tooLarge()
        }

        private class Counted(stream: InputStream) : FilterInputStream(stream) {
            private var left = MAX_TOTAL_BYTES

            override fun read(): Int = super.read().also { if (it >= 0) count(1) }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                super.read(bytes, offset, length).also { if (it > 0) count(it) }

            private fun count(bytes: Int) {
                left -= bytes
                if (left < 0) throw tooLarge()
            }
        }

        private fun tooLarge() = ReadFailure(ToolFailure.TOO_LARGE)

        private fun malformed(part: String): Nothing = throw ProtocolException("응답의 틀이 어긋났습니다: $part")
    }
}

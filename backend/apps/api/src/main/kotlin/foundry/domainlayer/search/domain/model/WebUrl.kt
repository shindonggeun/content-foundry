package foundry.domainlayer.search.domain.model

import foundry.global.hash.sha256Hex
import foundry.global.validation.ONE_LINE_TEXT
import java.net.URI
import java.net.URISyntaxException
import java.text.Normalizer
import java.util.HexFormat

/** `web_*` 의 주소 컬럼, claim-pack 의 `evidence.url` 과 같다. */
private const val MAX_URL_LENGTH = 2048

/** 점이 하나 이상 있고 끝점은 없다. 마지막 라벨이 글자로 시작해 숫자로 적은 IP 는 어떤 모양이든 걸린다. */
private val HOST = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?""")
private const val MAX_HOST_LENGTH = 253

private val WRITTEN_URL = Regex("""(?iU)https?://[^\s<>"`]{1,$MAX_URL_LENGTH}""")
private val NOT_ASCII = Regex("[^!-~]")

/** 문장 부호를 이만큼까지 하나씩 떼어 본다. 괄호가 주소의 일부일 수도 있다. */
private const val MAX_TRAILING_MARKS = 5

/** 한글 주소 바로 뒤에 붙은 조사("을", "에서", "까지는")의 길이. */
private const val MAX_TRAILING_HANGUL = 3

private val ESCAPED = Regex("(?:%[0-9a-fA-F]{2})+")
private val DEFAULT_PORT = Regex(":(?:80|443)\\b")

/**
 * 서버가 읽어도 되는 모양의 웹 주소. http 나 https 의 기본 포트와 DNS 이름만 있고 사용자 정보와 fragment 는 없다.
 * 이름이 내부 주소로 풀리는지는 [PublicAddresses] 가 접속할 때 본다.
 */
class WebUrl private constructor(val secure: Boolean, val host: String, val target: String) {
    val value = "${if (secure) "https" else "http"}://$host$target"
    val hash = sha256Hex(value.toByteArray())
    val port: Int get() = if (secure) HTTPS_PORT else HTTP_PORT

    /** 이 주소의 응답이 알려 준 [location]. 읽어도 되는 모양이 아니면 null. */
    fun resolve(location: String): WebUrl? = try {
        // URI 는 쿼리만 있는 상대 주소에서 파일 이름을 버린다(RFC 2396)
        if (location.startsWith("?")) parse(value.substringBefore('?') + location)
        else parse(URI(value).resolve(URI(location)).toString())
    } catch (_: URISyntaxException) {
        null
    }

    /**
     * 이 문서의 주소가 [text] 에 있는지 넓게 본다. [findIn] 은 읽어도 되는 주소를 고르느라 좁게 찾지만, 이것은 읽지 않을 주소를
     * 고르므로 놓치는 쪽이 더 나쁘다. 스킴과 매개변수, 끝의 `/`, 대소문자와 인코딩의 차이는 보지 않는다. [text] 의 더 긴 주소의
     * 앞부분이어도 true 다. 이름만 적힌 사이트는 첫 화면만 true 다.
     */
    fun isMentionedIn(text: String): Boolean = comparable(host + target.substringBefore('?').removeSuffix("/")) in comparable(text)

    override fun equals(other: Any?) = other is WebUrl && other.value == value

    override fun hashCode() = value.hashCode()

    override fun toString() = value

    companion object {
        private const val HTTP_PORT = 80
        private const val HTTPS_PORT = 443

        /** 정규화한 주소. 읽어도 되는 모양이 아니면 null. */
        fun parse(raw: String): WebUrl? {
            // 짝 없는 surrogate 가 있으면 toASCIIString 이 NullPointerException 을 던진다
            if (raw.length > MAX_URL_LENGTH || !ONE_LINE_TEXT.matches(raw)) return null
            val (written, encoded) = try {
                URI(raw).let { it to URI(it.toASCIIString()) }
            } catch (_: URISyntaxException) {
                return null
            }
            val secure = when (written.scheme?.lowercase()) {
                "http" -> false
                "https" -> true
                else -> return null
            }
            // 바꾸기 전의 host 를 본다. toASCIIString 은 모양이 비슷한 글자(U+212A)를 ASCII 로 바꾼다
            val host = written.host?.lowercase() ?: return null
            if (host.length > MAX_HOST_LENGTH || !HOST.matches(host)) return null
            val port = if (secure) HTTPS_PORT else HTTP_PORT
            if (written.rawAuthority.lowercase().removeSuffix(":$port") != host) return null
            val target = encoded.rawPath.ifEmpty { "/" } + encoded.rawQuery?.let { "?$it" }.orEmpty()
            return WebUrl(secure, host, target).takeIf { it.value.length <= MAX_URL_LENGTH }
        }

        /** [text] 에 글자 그대로 적힌 주소. 뒤에 붙은 문장 부호나 조사가 주소의 일부인지 알 수 없어 뗀 것도 함께 준다. */
        fun findIn(text: String): Set<WebUrl> = WRITTEN_URL.findAll(text).flatMap { match ->
            val ascii = match.value.split(NOT_ASCII, limit = 2).first()
            // "(…/위키)를." 처럼 부호와 조사가 번갈아 붙는다
            listOf(match.value, ascii).flatMap(::withoutMarks).flatMap(::withoutHangul).flatMap(::withoutMarks)
        }.mapNotNull(::parse).toSet()

        private fun comparable(text: String): String {
            val decoded = ESCAPED.replace(text) { HexFormat.of().parseHex(it.value.replace("%", "")).toString(Charsets.UTF_8) }
            return Normalizer.normalize(decoded, Normalizer.Form.NFC).lowercase().replace(DEFAULT_PORT, "")
        }

        private fun withoutMarks(text: String) = cutFromEnd(text, MAX_TRAILING_MARKS) { !it.isLetterOrDigit() }

        private fun withoutHangul(text: String) = cutFromEnd(text, MAX_TRAILING_HANGUL) { it in '가'..'힣' }

        /** [text] 와, 끝에서 [cut] 인 글자를 하나씩 [max] 개까지 뗀 것. */
        private fun cutFromEnd(text: String, max: Int, cut: (Char) -> Boolean): Sequence<String> =
            generateSequence(text) { rest -> rest.dropLast(1).takeIf { cut(rest.last()) } }.take(max + 1)
    }
}

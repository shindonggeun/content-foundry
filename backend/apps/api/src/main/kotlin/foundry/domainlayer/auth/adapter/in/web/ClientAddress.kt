package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.ClientInfo
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** 신뢰하는 프록시의 주소 대역. */
class Cidr private constructor(private val network: ByteArray, private val prefix: Int) {
    /** IPv4 와 IPv6 는 서로 포함하지 않는다. */
    operator fun contains(address: InetAddress): Boolean {
        val bytes = address.address
        return bytes.size == network.size && (0 until prefix).all { bytes.bit(it) == network.bit(it) }
    }

    private fun ByteArray.bit(index: Int) = this[index / 8].toInt() shr (7 - index % 8) and 1

    companion object {
        /** `주소/길이` 가 아니거나 모든 주소를 뜻하는 `/0` 이면 null. */
        fun parse(text: String): Cidr? {
            val address = parseAddress(text.substringBefore('/'))?.address ?: return null
            val prefix = text.substringAfter('/', "").toIntOrNull() ?: return null
            return if (prefix in 1..address.size * 8) Cidr(address, prefix) else null
        }
    }
}

/**
 * 요청을 보낸 기기의 주소. 직접 연결한 주소가 [trustedProxies] 에 있을 때만 `X-Forwarded-For` 를 본다.
 * 왼쪽은 클라이언트가 마음대로 적을 수 있으므로 오른쪽부터 읽어 신뢰하지 않는 첫 주소를 쓴다.
 */
class ClientAddress(private val trustedProxies: List<Cidr>) {
    fun clientOf(request: HttpServletRequest) = ClientInfo(
        address = resolve(request.remoteAddr, request.getHeaders(FORWARDED_FOR).toList()),
        // Tomcat 은 헤더를 ISO-8859-1 로 읽어 한 글자가 반으로 잘리지 않는다
        userAgent = request.getHeader(HttpHeaders.USER_AGENT)?.filterNot { it.isISOControl() }
            ?.take(MAX_USER_AGENT)?.ifBlank { null },
    )

    /** 해석할 수 없는 값을 만나면 그 왼쪽도 믿지 않고 직접 연결한 주소를 쓴다. */
    fun resolve(remoteAddress: String, forwardedFor: List<String>): String {
        // 링크 로컬 주소에는 %eth0 같은 zone 이 붙는다
        val remote = parseAddress(remoteAddress.substringBefore('%')) ?: return UNKNOWN
        if (!remote.isTrusted()) return remote.toText()
        for (text in forwardedFor.flatMap { it.split(',') }.asReversed()) {
            val address = parseAddress(text.trim()) ?: break
            if (!address.isTrusted()) return address.toText()
        }
        return remote.toText()
    }

    private fun InetAddress.isTrusted() = trustedProxies.any { this in it }

    /** IPv6 는 한 사람이 /64 를 통째로 쓰므로 대역으로 줄인다. */
    private fun InetAddress.toText(): String = if (this is Inet6Address) {
        address.take(8).chunked(2) { (high, low) -> (high.toInt() and 0xff shl 8 or (low.toInt() and 0xff)).toString(16) }
            .joinToString(":", postfix = "::/64")
    } else {
        hostAddress
    }

    private companion object {
        const val FORWARDED_FOR = "X-Forwarded-For"
        const val MAX_USER_AGENT = 200
        const val UNKNOWN = "unknown"
    }
}

private const val OCTET = """(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)"""
private val IPV4 = Regex("""$OCTET(?:\.$OCTET){3}""")
private val IPV6 = Regex("[0-9A-Fa-f:]+:[0-9A-Fa-f:.]*")

/** IP 리터럴만 받는다. `InetAddress` 는 다른 모양을 호스트 이름으로 보고 DNS 를 조회하므로 먼저 거른다. */
private fun parseAddress(text: String): InetAddress? =
    if (!IPV4.matches(text) && !IPV6.matches(text)) {
        null
    } else {
        try {
            InetAddress.getByName(text)
        } catch (_: UnknownHostException) {
            null
        }
    }

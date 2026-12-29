package foundry.domainlayer.search.domain.model

import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * 서버가 접속해도 되는 공인 주소. 주소는 모델이나 웹 문서가 정하므로, 막지 않으면 서버가 내부망으로 요청을 보내게 된다.
 * 목록은 설정으로 바꿀 수 없다.
 *
 * IPv4 만 받는다. 통신사가 내부 기기에 준 IPv6 는 공인 주소라 대역으로 가려낼 수 없다.
 */
object PublicAddresses {
    private val BLOCKED = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
        "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24",
        "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
    ).map(::Range)

    fun allows(address: Inet4Address): Boolean = BLOCKED.none { address in it }

    private class Range(cidr: String) {
        private val hostBits = Int.SIZE_BITS - cidr.substringAfter('/').toInt()
        private val network = networkOf(InetAddress.getByName(cidr.substringBefore('/')))

        operator fun contains(address: Inet4Address) = networkOf(address) == network

        private fun networkOf(address: InetAddress) = ByteBuffer.wrap(address.address).int ushr hostBits
    }
}

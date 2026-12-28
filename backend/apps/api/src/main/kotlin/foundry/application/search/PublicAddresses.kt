package foundry.application.search

import java.net.InetAddress

/**
 * 서버가 접속해도 되는 공인 주소. 주소는 모델이나 웹 문서가 정하므로, 막지 않으면 서버가 내부망으로 요청을 보내게 된다.
 * 목록은 설정으로 바꿀 수 없다.
 */
object PublicAddresses {
    private val BLOCKED_V4 = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
        "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24",
        "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
    ).map(::Range)

    /** 이 밖은 모두 막는다. loopback, ULA, link-local, multicast, IPv4 를 담은 NAT64 가 밖에 있다. */
    private val GLOBAL_V6 = Range("2000::/3")

    /** Teredo 와 6to4 도 안쪽에 IPv4 주소를 담는다. */
    private val BLOCKED_V6 = listOf("2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20").map(::Range)

    /** 풀린 주소의 바이트로 본다. IPv4-mapped 주소는 JDK 가 IPv4 로 바꿔 준다. */
    fun allows(address: InetAddress): Boolean {
        val bytes = address.address
        return if (bytes.size == 4) BLOCKED_V4.none { bytes in it } else bytes in GLOBAL_V6 && BLOCKED_V6.none { bytes in it }
    }

    private class Range(cidr: String) {
        private val network = InetAddress.getByName(cidr.substringBefore('/')).address
        private val prefix = cidr.substringAfter('/').toInt()

        operator fun contains(address: ByteArray) =
            address.size == network.size && (0 until prefix).all { address.bit(it) == network.bit(it) }

        private fun ByteArray.bit(index: Int) = this[index / 8].toInt() shr (7 - index % 8) and 1
    }
}

package foundry

import foundry.application.search.PublicAddresses
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.Inet6Address
import java.net.InetAddress

/** P2-07. 대역의 양 끝과 바로 바깥을 본다. */
class PublicAddressesTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "0.0.0.0", "0.255.255.255", "10.0.0.0", "10.255.255.255", "100.64.0.0", "100.127.255.255",
            "127.0.0.1", "127.255.255.255", "169.254.0.0", "169.254.169.254", "169.254.255.255",
            "172.16.0.0", "172.31.255.255", "192.0.0.0", "192.0.0.255", "192.0.2.0", "192.0.2.255",
            "192.88.99.0", "192.88.99.255", "192.168.0.0", "192.168.255.255", "198.18.0.0", "198.19.255.255",
            "198.51.100.0", "198.51.100.255", "203.0.113.0", "203.0.113.255",
            "224.0.0.0", "239.255.255.255", "240.0.0.0", "255.255.255.255",
            // loopback, 미지정, ULA, link-local, 옛 site-local, multicast
            "::1", "::", "fc00::1", "fdff:ffff::1", "fe80::1", "febf::1", "fec0::1", "ff02::1",
            // IPv4 를 담은 주소. 담긴 것이 공인이어도 막는다
            "::7f00:1", "::127.0.0.1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::7f00:1", "64:ff9b::808:808",
            "64:ff9b:1::1", "2002:7f00:1::1", "2002:808:808::1", "2001::1", "2001:0:7f00:1::1",
            // 쓰지 않거나 문서용인 대역
            "100::1", "1fff:ffff::1", "2001:1ff:ffff::1", "2001:db8::1", "2001:db8:ffff::1", "3fff::1", "3fff:fff::1",
            "4000::1", "5f00::1",
        ],
    )
    fun `internal and special addresses are blocked`(address: String) =
        assertEquals(false, PublicAddresses.allows(InetAddress.getByName(address)))

    @ParameterizedTest
    @ValueSource(
        strings = [
            "1.0.0.0", "9.255.255.255", "11.0.0.0", "100.63.255.255", "100.128.0.0", "126.255.255.255", "128.0.0.0",
            "169.253.255.255", "169.255.0.0", "172.15.255.255", "172.32.0.0", "192.0.1.0", "192.0.3.0", "192.88.98.255",
            "192.88.100.0", "192.167.255.255", "192.169.0.0", "198.17.255.255", "198.20.0.0", "198.51.99.255",
            "198.51.101.0", "203.0.112.255", "203.0.114.0", "223.255.255.255", "93.184.216.34", "::ffff:8.8.8.8",
            "2000::1", "2001:200::1", "2001:db7:ffff::1", "2001:db9::1", "2003::1", "2606:4700::1111", "3ffe::1",
            "3fff:1000::1",
        ],
    )
    fun `public addresses are allowed`(address: String) =
        assertEquals(true, PublicAddresses.allows(InetAddress.getByName(address)))

    /** 이 만들기는 IPv4 로 바꾸지 않는다. */
    @Test
    fun `mapped address kept as ipv6 is blocked`() {
        val mapped = ByteArray(16).also {
            byteArrayOf(-1, -1, 127, 0, 0, 1).copyInto(it, 10)
        }
        assertEquals(false, PublicAddresses.allows(Inet6Address.getByAddress(null, mapped, 0)))
    }
}

package foundry

import foundry.api.auth.Cidr
import foundry.api.auth.ClientAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** P1-27: 신뢰하는 프록시가 보낸 것만 읽고, 클라이언트가 적은 주소로는 바꿀 수 없다. */
class ClientAddressTest {
    private val direct = ClientAddress(emptyList())
    private val proxied = ClientAddress(listOf("10.0.0.0/8", "2001:db8:ffff::/48").map { checkNotNull(Cidr.parse(it)) })

    @Test
    fun `forwarded header is ignored without a trusted proxy`() {
        assertEquals("192.0.2.7", direct.resolve("192.0.2.7", listOf("198.51.100.1")))
        assertEquals("192.0.2.7", proxied.resolve("192.0.2.7", listOf("198.51.100.1")))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            // 왼쪽은 클라이언트가 적은 값이다
            "198.51.100.1 | 198.51.100.1",
            "203.0.113.9, 198.51.100.1 | 198.51.100.1",
            "203.0.113.9, 198.51.100.1, 10.1.2.3 | 198.51.100.1",
            "::ffff:198.51.100.1 | 198.51.100.1",
            "2001:db8:1:2:aaaa::1 | 2001:db8:1:2::/64",
            "2001:db8:1:2::1, 2001:db8:ffff::5 | 2001:db8:1:2::/64",
            // 모두 프록시거나 해석할 수 없으면 직접 연결한 주소다
            "10.1.2.3 | 10.0.0.1",
            "198.51.100.1, unknown | 10.0.0.1",
            "198.51.100.1:443 | 10.0.0.1",
        ],
    )
    fun `the first untrusted address from the right is used`(forwarded: String, expected: String) =
        assertEquals(expected, proxied.resolve("10.0.0.1", listOf(forwarded)))

    @Test
    fun `repeated headers are read as one list`() {
        assertEquals("198.51.100.1", proxied.resolve("10.0.0.1", listOf("203.0.113.9", "198.51.100.1, 10.9.9.9")))
        assertEquals("10.0.0.1", proxied.resolve("10.0.0.1", emptyList()))
    }

    @Test
    fun `one ipv6 network is one address`() {
        val addresses = listOf("2001:db8:1:2::1", "2001:db8:1:2:ffff:ffff:ffff:ffff").map { direct.resolve(it, emptyList()) }
        assertEquals(setOf("2001:db8:1:2::/64"), addresses.toSet())
        assertEquals("fe80:0:0:0::/64", direct.resolve("fe80::1%eth0", emptyList()))
    }

    /** 이름처럼 보이는 값은 DNS 를 조회하기 전에 거른다. */
    @ParameterizedTest
    @ValueSource(
        strings = ["localhost", "example.com", "1.2.3", "1.2.3.256", "01.2.3.4", "1", ".:1", ":::1", "1:2", "::1%lo", ""],
    )
    fun `names and broken literals are not resolved`(text: String) {
        assertEquals("10.0.0.1", proxied.resolve("10.0.0.1", listOf(text)))
        assertEquals(null, Cidr.parse("$text/24"))
    }
}

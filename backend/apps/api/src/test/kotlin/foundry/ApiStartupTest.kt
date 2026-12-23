package foundry

import foundry.support.ApiServerTest
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.web.server.LocalServerPort

/** Docker 없이 앱 기동과 공개 경로를 확인한다. PostgreSQL migration 은 [PostgresMigrationTest] 가 본다. */
@ApiServerTest
class ApiStartupTest(@param:LocalServerPort private val port: Int) {
    @Test
    fun `only health is exposed`() {
        assertEquals(200, request(port, "GET", "/actuator/health").statusCode())
        assertEquals(401, request(port, "GET", "/actuator/env").statusCode())
    }
}

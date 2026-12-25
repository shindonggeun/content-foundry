package foundry.spike.chatgptplan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class LoginTest : SpikeTest() {
    @Test
    fun `first login registers the app and stores the issued client id`() {
        assertEquals(0, run("login"), output)

        val authorize = server.authorizeRequests.single()
        assertEquals("dynamic_agent_client", authorize["client_id"])
        assertEquals("Content Foundry", authorize["agent_name_hint"])
        assertEquals("code", authorize["response_type"])
        assertEquals("S256", authorize["code_challenge_method"])
        assertEquals("openid profile email offline_access resource.invoke chatgpt.tokens.use.direct", authorize["scope"])
        assertEquals(server.endpoints.api, authorize["resource"])
        assertTrue(authorize.getValue("redirect_uri").matches(Regex("http://127\\.0\\.0\\.1:\\d+/auth/callback")))

        val saved = store.read()!!
        assertEquals(FakeOpenAi.CLIENT_ID, saved.clientId)
        assertEquals(authorize["ext_agent_host_id"], saved.hostId)
        assertTrue(saved.tokens!!.planAllowed)
        assertTrue(output.contains("플랜 사용 권한: 있음"))
        assertTrue(output.contains("earliest_refresh_at: 숫자 10자리"))
        assertEquals(200, landing.get().statusCode())
        assertFalse(landing.get().body().contains("canary"))
    }

    @Test
    fun `credential file keeps no account identifiers`() {
        run("login")

        val file = Files.readString(home.resolve("content-foundry/chatgpt-plan/credentials.json"))
        listOf("user-canary", "canary@example.test", "id_token", "dynamic_agent_client").forEach { assertFalse(file.contains(it), it) }
    }

    @Test
    fun `later login reuses the client id and host id`() {
        run("login")
        val first = store.read()!!
        run("logout")
        assertEquals(0, run("login"), output)

        val authorize = server.authorizeRequests.last()
        assertEquals(FakeOpenAi.CLIENT_ID, authorize["client_id"])
        assertNull(authorize["agent_name_hint"])
        assertEquals(first.hostId, authorize["ext_agent_host_id"])
        assertEquals(first.hostId, store.read()!!.hostId)
    }

    @Test
    fun `login refuses to replace a live connection`() {
        connect()
        assertEquals(1, run("login"))
        assertTrue(server.authorizeRequests.isEmpty())
    }

    @Test
    fun `login finished elsewhere is kept and the new one is revoked`() {
        val exit = run("login", browser = { start ->
            store.locked { store.write(Credentials("urn:uuid:test-host", FakeOpenAi.CLIENT_ID, Tokens("other", "other", Instant.now(), true))) }
            signIn(start)
        })
        assertEquals(1, exit)
        assertEquals("other", accessToken())
        assertEquals("refresh-canary-1", server.revokeRequests.single()["token"])
    }

    @Test
    fun `unexpected token response is revoked`() {
        server.tokenType = "mac"
        assertEquals(1, run("login"))
        assertNull(store.read()!!.tokens)
        assertEquals("refresh-canary-1", server.revokeRequests.single()["token"])
    }

    @Test
    fun `start address cannot be guessed`() {
        val statuses = mutableListOf<Int>()
        run("login", browser = { start ->
            statuses += fetch(start.resolve("/auth/start")).statusCode()
            statuses += fetch(start.resolve("/auth/start/wrong")).statusCode()
            signIn(start)
        })
        assertEquals(listOf(404, 404), statuses)
    }

    @Test
    fun `callback ignores wrong state, path and method and keeps waiting`() {
        val statuses = mutableListOf<Int>()
        val exit = run("login", browser = { start ->
            val authorize = redirect(start)
            val callback = start.resolve("/auth/callback")
            statuses += fetch(URI("$callback?code=canary&state=wrong")).statusCode()
            statuses += fetch(callback).statusCode()
            statuses += fetch(start.resolve("/other")).statusCode()
            val real = redirect(authorize)
            statuses += fetch(real, "POST").statusCode()
            statuses += fetch(URI("$real&state=wrong")).statusCode()
            signIn(start)
        })

        assertEquals(listOf(400, 400, 404, 404, 400), statuses)
        assertEquals(0, exit, output)
    }

    @Test
    fun `wrong state alone ends in a timeout without a token request`() {
        server.callback = { mapOf("code" to FakeOpenAi.CODE, "state" to "wrong", "client_id" to FakeOpenAi.CLIENT_ID) }

        assertEquals(1, run("login", timeouts = Timeouts(login = Duration.ofMillis(500))))
        assertTrue(output.contains("시간 안에 로그인 결과를 받지 못했습니다"))
        assertTrue(server.tokenRequests.isEmpty())
    }

    @Test
    fun `denied consent stops before the token request`() {
        server.callback = { mapOf("error" to "access_denied", "error_description" to "canary", "state" to it.getValue("state")) }

        assertEquals(1, run("login"))
        assertTrue(output.contains("연결을 거부했습니다"))
        assertTrue(server.tokenRequests.isEmpty())
    }

    @Test
    fun `registration without an issued client id fails`() {
        listOf(null, "dynamic_agent_client").forEach { clientId ->
            server.callback = { authorize ->
                mapOf("code" to FakeOpenAi.CODE, "state" to authorize.getValue("state")) + (clientId?.let { mapOf("client_id" to it) } ?: emptyMap())
            }
            assertEquals(1, run("login"))
        }
        assertTrue(server.tokenRequests.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["nonce", "aud", "iss", "exp", "signature", "none", "HS256"])
    fun `unverified id token is not stored and is revoked`(broken: String) {
        when (broken) {
            "signature" -> server.idToken = { claims -> FakeOpenAi.signed("RS256", claims).dropLast(8) + "AAAAAAAA" }
            "none", "HS256" -> server.idToken = { claims -> FakeOpenAi.signed(broken, claims) }
            "exp" -> server.claims = { it + ("exp" to 1_000) }
            else -> server.claims = { it + (broken to "other") }
        }

        assertEquals(1, run("login"))
        assertTrue(output.contains("ID 토큰 검증에 실패했습니다"), output)
        if (broken in setOf("none", "HS256")) assertTrue(output.contains("지원하지 않는 알고리즘 $broken"))
        assertNull(store.read()!!.tokens)
        assertEquals("refresh-canary-1", server.revokeRequests.single()["token"])
    }

    @Test
    fun `ES256 id token is accepted`() {
        server.idToken = { FakeOpenAi.signed("ES256", it) }
        assertEquals(0, run("login"), output)
    }

    @Test
    fun `connection without the plan scope never calls the api`() {
        server.scope = "openid profile"

        assertEquals(1, run("login"))
        assertTrue(output.contains("플랜 사용 권한: 없음"))
        assertNotNull(store.read()!!.tokens)
        listOf("models", "probe").forEach { assertEquals(1, run(it)) }
        assertEquals(0, server.modelRequests.get())
        assertTrue(server.responseRequests.isEmpty())
    }

    @Test
    fun `busy callback port falls back to a free one`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { busy ->
            assertEquals(0, run("login", callbackPort = busy.localPort), output)
            assertFalse(server.authorizeRequests.single().getValue("redirect_uri").contains(":${busy.localPort}/"))
        }
    }

    @Test
    fun `production trusts only the https auth host`() {
        val trusts = Endpoints.OPENAI.trusts
        assertTrue(trusts(URI("https://auth.openai.com/jwks")))
        listOf(
            "http://auth.openai.com/jwks", "https://auth.openai.com.example.test/jwks", "https://example.test/jwks",
            "https://auth.openai.com@example.test/jwks", "https://user@auth.openai.com/jwks", "https://auth.openai.com:8443/jwks",
        ).forEach { assertFalse(trusts(URI(it)), it) }
    }
}

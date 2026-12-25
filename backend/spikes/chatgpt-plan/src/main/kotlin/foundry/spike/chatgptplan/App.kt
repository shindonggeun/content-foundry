package foundry.spike.chatgptplan

import java.io.PrintStream
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.UUID

sealed interface Command {
    data object Login : Command
    data object Status : Command
    data object Models : Command
    data object Refresh : Command
    data object Logout : Command
    class RunProbes(val probes: List<Probe>, val model: String?, val showText: Boolean) : Command

    companion object {
        /** 모르는 명령이나 인자가 있으면 null. */
        fun parse(args: List<String>): Command? {
            if (args.firstOrNull() == "probe") return parseProbe(args.drop(1))
            return when (args.singleOrNull()) {
                "login" -> Login
                "status" -> Status
                "models" -> Models
                "refresh" -> Refresh
                "logout" -> Logout
                else -> null
            }
        }

        private fun parseProbe(args: List<String>): Command? {
            var probe: Probe? = null
            var model: String? = null
            var showText = false
            val rest = ArrayDeque(args)
            while (rest.isNotEmpty()) {
                val arg = rest.removeFirst()
                when {
                    arg == "--show-text" -> showText = true
                    arg == "--model" && model == null ->
                        model = rest.removeFirstOrNull()?.takeIf(PlanApi.MODEL_SLUG::matches) ?: return null
                    probe == null -> probe = Probe.entries.find { it.id == arg } ?: return null
                    else -> return null
                }
            }
            val probes = when (probe) {
                null -> Probe.entries
                // 스키마 방식의 성패와 상관없이 일반 텍스트 방식도 함께 기록한다
                Probe.JSON_SCHEMA -> listOf(Probe.JSON_SCHEMA, Probe.JSON_TEXT)
                else -> listOf(probe)
            }
            return RunProbes(probes, model, showText)
        }
    }
}

/** 명령 하나를 실행한다. 토큰, client_id, 계정 식별자, 응답 원문은 출력하지 않는다. */
class App(
    private val endpoints: Endpoints,
    private val store: CredentialStore,
    private val out: PrintStream,
    private val openBrowser: (URI) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
    private val timeouts: Timeouts = Timeouts(),
    private val callbackPort: Int = 1455,
) {
    private val http = Http(timeouts)
    private val auth = AuthServer(endpoints, http, clock)
    private val session = Session(store, auth, clock)
    private val api = PlanApi(endpoints, http)

    fun run(command: Command): Int = when (command) {
        Command.Login -> login()
        Command.Status -> status()
        Command.Models -> models()
        Command.Refresh -> refresh()
        Command.Logout -> logout()
        is Command.RunProbes -> {
            ProbeRunner(session, api, out).run(command.probes, command.model, command.showText)
            0
        }
    }

    private fun login(): Int {
        val saved = store.locked {
            val current = store.read() ?: Credentials("urn:uuid:${UUID.randomUUID()}", null, null).also(store::write)
            if (current.tokens != null) throw SpikeException("이미 연결되어 있습니다. 다시 로그인하려면 먼저 logout 을 실행하세요.")
            current
        }
        val provider = auth.discover()
        val attempt = Attempt()
        val (callback, redirectUri) = CallbackServer(callbackPort, attempt.state).use { server ->
            server.start(attempt.authorizeUri(endpoints, saved, server.redirectUri))
            out.println("브라우저에서 로그인하세요(${timeouts.login.toMinutes()}분 안). 창이 열리지 않으면 이 PC 의 브라우저에서 아래 주소를 여세요.")
            out.println(server.startUri)
            openBrowser(server.startUri)
            server.await(timeouts.login) to server.redirectUri
        }
        callback["error"]?.let { error ->
            throw SpikeException(if (error == "access_denied") "로그인 화면에서 연결을 거부했습니다." else "로그인에 실패했습니다(${ErrorCode(error, null)}).")
        }
        val code = callback["code"]?.takeIf { it.isNotEmpty() } ?: throw SpikeException("로그인 응답에 code 가 없습니다.")
        val clientId = issuedClientId(callback, saved.clientId)
        val response = auth.exchange(clientId, code, attempt.verifier, redirectUri)
        val tokens = try {
            val tokens = auth.tokens(response)
            val idToken = response.text("id_token") ?: throw SpikeException("토큰 응답에 ID 토큰이 없습니다.")
            verifyIdToken(idToken, auth.signingKeys(provider), endpoints.issuer, clientId, attempt.nonce, clock.instant())
            store.locked {
                if (store.read()?.tokens != null) throw SpikeException("그사이 다른 창에서 로그인했습니다. 이번 로그인은 저장하지 않습니다.")
                store.write(saved.withTokens(clientId, tokens))
            }
            tokens
        } catch (e: SpikeException) {
            // 검증이나 저장을 못 한 토큰은 원격에서도 끊어 본다
            val revoked = response.text("refresh_token")?.let { auth.revoke(clientId, it) } ?: false
            out.println(if (revoked) "이번 로그인으로 받은 토큰은 해지했습니다." else revokeMessage(false))
            throw e
        }

        out.println("로그인했습니다.")
        out.println("earliest_refresh_at: ${Session.shapeOf(response.get("earliest_refresh_at"))}")
        out.println(planMessage(tokens))
        return if (tokens.planAllowed) 0 else 1
    }

    private fun status(): Int {
        val tokens = store.read()?.tokens
        if (tokens == null) {
            out.println("연결: 안 됨")
            return 0
        }
        val left = Duration.between(clock.instant(), tokens.expiresAt)
        out.println("연결: 됨")
        out.println("access token: " + if (left.isNegative) "만료됨" else "${left.toMinutes()}분 남음")
        out.println(planMessage(tokens))
        return 0
    }

    private fun models(): Int {
        val models = api.models(session.accessToken())
        models.forEach { out.println("${it.slug}  ${it.displayName}") }
        out.println("모델 ${models.size}개")
        return if (models.isEmpty()) 1 else 0
    }

    private fun refresh(): Int {
        val result = session.forceRefresh()
        out.println("access token: ${changed(result.accessChanged)}")
        out.println("refresh token: ${changed(result.refreshChanged)}")
        out.println("earliest_refresh_at: ${result.earliestRefreshAt}")
        val count = api.models(session.accessToken()).size
        out.println("갱신한 토큰으로 모델 목록 조회: 성공(${count}개)")
        return 0
    }

    private fun logout(): Int = store.locked {
        val saved = store.read()
        val tokens = saved?.tokens
        if (tokens == null || saved.clientId == null) {
            out.println("연결되어 있지 않습니다.")
            return@locked 0
        }
        val revoked = auth.revoke(saved.clientId, tokens.refresh)
        store.write(saved.withoutTokens())
        out.println("이 PC 에 저장된 토큰을 지웠습니다.")
        out.println(revokeMessage(revoked))
        if (revoked) 0 else 1
    }

    private fun changed(changed: Boolean) = if (changed) "바뀜" else "바뀌지 않음"

    private fun planMessage(tokens: Tokens) = "플랜 사용 권한: " + if (tokens.planAllowed) "있음" else "없음(추론을 호출하지 않습니다)"

    private fun revokeMessage(revoked: Boolean) =
        if (revoked) "원격 연결도 해지했습니다." else "원격 해지를 확인하지 못했습니다. ChatGPT 설정에서 이 앱의 연결을 끊으세요."
}

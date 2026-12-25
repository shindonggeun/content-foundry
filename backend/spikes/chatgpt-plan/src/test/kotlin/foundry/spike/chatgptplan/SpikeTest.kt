package foundry.spike.chatgptplan

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

/** 가짜 서버에 연결한 CLI 를 실행한다. 모든 테스트가 끝날 때 출력에 비밀값이 없는지 확인한다. */
abstract class SpikeTest {
    @TempDir
    lateinit var home: Path

    protected val server = FakeOpenAi()
    private val captured = ByteArrayOutputStream()
    protected val output: String get() = captured.toString(Charsets.UTF_8).replace("\r\n", "\n")
    protected val store by lazy { CredentialStore(home.resolve("content-foundry/chatgpt-plan")) }

    /** `--show-text` 로 생성 글을 일부러 보이는 테스트만 끈다. */
    protected var checkOutput = true

    @AfterEach
    fun outputHasNoSecrets() {
        server.close()
        if (checkOutput) assertFalse(output.contains("canary"), output)
        assertFalse(output.contains("urn:uuid:"), output)
    }

    protected fun run(
        vararg args: String,
        timeouts: Timeouts = Timeouts(request = Duration.ofSeconds(5)),
        callbackPort: Int = 0,
        browser: (URI) -> Unit = ::signIn,
    ): Int = PrintStream(captured, true, Charsets.UTF_8).let { out ->
        runCli(args.toList(), emptyMap(), out) {
            App(server.endpoints, store, out, browser, timeouts = timeouts, callbackPort = callbackPort)
        }
    }

    protected fun connect(expiresAt: Instant = Instant.now().plusSeconds(3600), planAllowed: Boolean = true) {
        val credentials = Credentials("urn:uuid:test-host", FakeOpenAi.CLIENT_ID, server.issueTokens(expiresAt, planAllowed))
        store.locked { store.write(credentials) }
    }

    protected fun api(streamIdle: Duration = Duration.ofSeconds(10)) = PlanApi(server.endpoints, Http(Timeouts(streamIdle = streamIdle)))

    protected fun accessToken() = store.read()!!.tokens!!.access

    /** 마지막 콜백 화면. */
    protected var landing: CompletableFuture<HttpResponse<String>> = CompletableFuture()

    /** 브라우저처럼 리디렉션을 따라가 콜백까지 간다. */
    protected fun signIn(start: URI) {
        Thread.startVirtualThread {
            runCatching { fetch(redirect(redirect(start))) }.fold(landing::complete, landing::completeExceptionally)
        }
    }

    protected fun redirect(uri: URI) = URI(fetch(uri).headers().firstValue("Location").get())

    protected fun fetch(uri: URI, method: String = "GET"): HttpResponse<String> =
        BROWSER.send(HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.noBody()).build(), BodyHandlers.ofString())

    private companion object {
        val BROWSER: HttpClient = HttpClient.newHttpClient()
    }
}

package foundry.domainlayer.connection.adapter.`in`.cli

import foundry.ContentFoundryApplication
import foundry.domainlayer.connection.application.service.ChatGptConnections
import foundry.domainlayer.connection.application.service.ChatGptLogin
import foundry.domainlayer.connection.application.service.ChatGptOperator
import foundry.domainlayer.connection.application.service.ConnectionState
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.dao.DataAccessException
import java.awt.Desktop
import java.io.PrintStream
import java.net.URI
import java.util.UUID
import kotlin.system.exitProcess

private val USAGE = """
    ChatGPT 구독 연결. API 와 같은 DB 와 토큰 폴더를 쓴다.

      java -jar api.jar chatgpt login --login-id <관리자 로그인 ID> [--port <포트>]
      java -jar api.jar chatgpt status
      java -jar api.jar chatgpt logout --login-id <관리자 로그인 ID>

    --port 는 로그인 결과를 받을 127.0.0.1 의 포트다. SSH 터널로 로그인할 때 적는다.
""".trimIndent()

private sealed interface Command {
    class Login(val loginId: String, val port: Int?) : Command
    data object Status : Command
    class Logout(val loginId: String) : Command
}

/** 명령을 실행하고 프로세스를 끝낸다. 결과는 표준 출력에, 로그는 표준 오류에 쓴다. */
fun chatGptMain(args: List<String>): Nothing {
    val out = System.out.forKorean()
    System.setOut(System.err)
    exitProcess(runChatGpt(args, System.getenv(), out))
}

/** LANG 이 없는 컨테이너의 표준 출력은 ASCII 라 한글이 모두 `?` 로 나온다. */
internal fun PrintStream.forKorean(): PrintStream =
    if (charset().newEncoder().canEncode('가')) this else PrintStream(this, true, Charsets.UTF_8)

/** 종료 코드: 0 성공, 1 실패, 2 잘못된 인자, 3 CI. 인자와 CI 를 확인한 뒤에만 [start] 를 부른다. */
fun runChatGpt(
    args: List<String>,
    env: Map<String, String>,
    out: PrintStream,
    openBrowser: (URI) -> Unit = ::openBrowser,
    start: () -> ConfigurableApplicationContext = ::startCli,
): Int {
    val command = parse(args) ?: run {
        out.println(USAGE)
        return 2
    }
    if ("CI" in env) {
        out.println("CI 에서는 실행하지 않습니다.")
        return 3
    }
    return try {
        start().use { execute(command, it, out, openBrowser) }
    } catch (e: ConnectionException) {
        out.println(e.message)
        1
    } catch (e: DataAccessException) {
        out.println("DB 를 읽거나 쓰지 못했습니다(${e.javaClass.simpleName}). 접속 정보와 migration 을 확인하세요.")
        1
    } catch (e: Exception) {
        // 예외 메시지에는 주소나 토큰이 섞일 수 있어 종류만 알린다
        out.println("예상하지 못한 오류입니다(${e.javaClass.simpleName}).")
        1
    }
}

private fun parse(args: List<String>): Command? {
    val pairs = args.drop(1).chunked(2).map { it.first() to (it.getOrNull(1) ?: return null) }
    val options = pairs.toMap()
    if (options.size != pairs.size) return null
    val loginId = options["--login-id"]
    val port = options["--port"]?.let { value -> value.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null }
    return when (args.firstOrNull()) {
        "login" -> loginId?.takeIf { (options.keys - "--port").size == 1 }?.let { Command.Login(it, port) }
        "status" -> Command.Status.takeIf { options.isEmpty() }
        "logout" -> loginId?.takeIf { options.size == 1 }?.let(Command::Logout)
        else -> null
    }
}

/** 환경변수나 .env 에 다른 역할이 적혀 있어도 cli 로 띄운다. 사용자가 적은 인자는 넘기지 않는다. */
private fun startCli(): ConfigurableApplicationContext = SpringApplicationBuilder(ContentFoundryApplication::class.java)
    .headless(false)
    .run("--spring.profiles.active=cli", "--spring.main.banner-mode=off", "--logging.level.root=WARN")

private fun execute(
    command: Command,
    context: ConfigurableApplicationContext,
    out: PrintStream,
    openBrowser: (URI) -> Unit,
): Int {
    val operator = context.getBean(ChatGptOperator::class.java)
    val traceId = UUID.randomUUID().toString()
    return when (command) {
        is Command.Login -> {
            context.getBean(ChatGptLogin::class.java).login(operator.actor(command.loginId), command.port, traceId) { uri ->
                out.println("5분 안에 브라우저에서 로그인하세요. 창이 열리지 않으면 아래 주소를 여세요.")
                out.println(uri)
                out.println("주소는 한 번만 열립니다. 직접 열지 않았는데 열리지 않으면 Ctrl+C 로 중단하고 다시 실행하세요.")
                openBrowser(uri)
            }
            out.println("연결했습니다. 예약 작업에 구독을 쓰려면 따로 동의해야 합니다.")
            0
        }
        Command.Status -> {
            out.printStatus(operator.status())
            if (operator.hasLeftoverTokens()) {
                out.println("이 DB 의 연결이 쓰지 않는 토큰이 토큰 폴더에 남아 있습니다. 폴더가 맞으면 chatgpt logout 으로 지우세요.")
            }
            0
        }
        is Command.Logout -> {
            val state = context.getBean(ChatGptConnections::class.java).disconnectByCommand(operator.actor(command.loginId), traceId)
            out.println("연결을 해제했습니다. 이 서버에 저장된 토큰은 없습니다.")
            if (state.remoteRevocation != RemoteRevocation.UNCONFIRMED) return 0
            out.println("원격 해지를 확인하지 못했습니다. ChatGPT 설정에서 이 앱의 연결을 끊으세요.")
            1
        }
    }
}

private fun PrintStream.printStatus(state: ConnectionState) {
    println(
        when (state.status) {
            ConnectionStatus.CONNECTED -> "연결: 됨"
            ConnectionStatus.RELOGIN_REQUIRED -> "연결: 다시 로그인해야 함"
            ConnectionStatus.DISCONNECTED -> "연결: 안 됨"
        },
    )
    state.connectedAt?.let { println("마지막 로그인: $it") }
    state.lastRefreshedAt?.let { println("마지막 갱신: $it") }
    println("예약 작업 동의: ${state.scheduledUseConsentedAt ?: "꺼짐"}")
    if (state.remoteRevocation == RemoteRevocation.UNCONFIRMED) println("원격 해지: 확인하지 못함")
}

/** 열지 못해도 화면에 적은 주소로 직접 열 수 있다. */
private fun openBrowser(uri: URI) {
    runCatching { Desktop.getDesktop().browse(uri) }
}

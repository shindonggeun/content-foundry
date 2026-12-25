package foundry.spike.chatgptplan

import java.awt.Desktop
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.net.URI
import java.nio.charset.Charset
import java.nio.file.Path
import kotlin.system.exitProcess

private val USAGE = """
    ChatGPT 구독 연결 시험. 자기 PC 에서 자기 계정으로만 실행한다.

    사용법(저장소 루트): .\backend\gradlew -p backend -q :spikes:chatgpt-plan:run --args="<명령>"

      login     브라우저로 로그인한다
      status    연결 여부, 만료까지 남은 시간, 플랜 권한을 본다
      models    쓸 수 있는 모델을 본다
      probe [${Probe.entries.joinToString("|") { it.id }}] [--model slug] [--show-text]
                항목마다 한 번씩(function-call 은 두 번) 호출하고 결과 표를 낸다. 이름이 없으면 전부 실행한다
                json-schema 는 json-text 도 함께 실행한다
      refresh   토큰을 갱신하고 모델 목록을 다시 조회한다
      logout    연결을 해지하고 저장된 토큰을 지운다
""".trimIndent()

fun main(args: Array<String>) {
    val out = PrintStream(FileOutputStream(FileDescriptor.out), true, outputCharset())
    val code = runCli(args.toList(), System.getenv(), out) {
        val dir: Path = CredentialStore.defaultDir(System.getProperty("os.name"), System.getenv(), System.getProperty("user.home"))
        App(Endpoints.OPENAI, CredentialStore(dir), out, ::openBrowser)
    }
    out.flush()
    exitProcess(code)
}

/** 인자를 확인하고 CI 를 거절한 뒤에만 [app] 을 만든다. */
fun runCli(args: List<String>, env: Map<String, String>, out: PrintStream, app: () -> App): Int {
    val command = Command.parse(args) ?: run {
        out.println(USAGE)
        return 2
    }
    if ("CI" in env) {
        out.println("CI 에서는 실행하지 않습니다. 자기 PC 에서 실행하세요.")
        return 3
    }
    return try {
        app().run(command)
    } catch (e: SpikeException) {
        out.println(e.message)
        1
    } catch (e: Exception) {
        // 예외 메시지에는 주소나 토큰이 섞일 수 있어 종류만 알린다
        out.println("예상하지 못한 오류입니다(${e.javaClass.simpleName}).")
        1
    }
}

private fun outputCharset(): Charset =
    (System.getProperty("spike.stdout.charset") ?: System.getProperty("stdout.encoding"))
        ?.let { name -> runCatching { Charset.forName(name) }.getOrNull() } ?: Charset.defaultCharset()

private fun openBrowser(uri: URI) {
    // 열지 못해도 화면에 적은 주소로 직접 열 수 있다
    runCatching { Desktop.getDesktop().browse(uri) }
}

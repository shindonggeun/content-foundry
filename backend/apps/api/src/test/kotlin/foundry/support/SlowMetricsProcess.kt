package foundry.support

import foundry.adapter.metrics.MetricsServer
import foundry.adapter.metrics.MetricsSettings
import java.time.Duration

/** 지표 서버만 있는 JVM. JDK 는 요청 시간 제한을 한 번만 읽으므로 서버를 이미 만든 테스트 JVM 에서는 확인할 수 없다. */
object SlowMetricsProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val server = MetricsServer(MetricsSettings(0, "127.0.0.1", listOf("127.0.0.1"), Duration.ofSeconds(15))) { "metric 1\n" }
        server.start()
        println("PORT ${server.port}")
        // 부모가 입력을 닫으면 끝난다
        System.`in`.read()
        server.stop()
    }

    fun start(): Process = ProcessBuilder(
        ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"), SlowMetricsProcess::class.java.name,
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
}

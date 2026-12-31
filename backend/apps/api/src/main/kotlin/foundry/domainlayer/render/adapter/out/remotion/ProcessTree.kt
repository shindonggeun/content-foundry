package foundry.domainlayer.render.adapter.out.remotion

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private val KILL_WAIT: Duration = Duration.ofSeconds(5)

/** 강제로 끝내는 사이 새로 생긴 자손을 다시 찾는 횟수. */
private const val KILL_ROUNDS = 5
private val PROC: Path = Path.of("/proc")

/**
 * [root] 와 그 자손. Chromium 은 별도 프로세스 그룹이라 그룹으로 멈출 수 없고, 부모가 먼저 끝나면 자손 관계가 끊겨
 * 찾을 수 없다. 그래서 실행하는 동안 [refresh] 로 본 자손을 기억한다. 그 사이에 일부러 관계를 끊고 달아난 프로세스는
 * 찾지 못한다. 그런 프로세스까지 끝내려면 렌더를 작업마다 새 컨테이너에서 돌려야 한다(ADR-081).
 */
internal class ProcessTree(private val root: Process) {
    private val descendants = linkedSetOf<ProcessHandle>()

    fun refresh() {
        root.descendants().forEach(descendants::add)
        // 부모를 잃은 자손이 그 뒤에 만든 프로세스
        descendants.toList().forEach { orphan -> orphan.descendants().forEach(descendants::add) }
        descendants.removeIf { !it.isAlive }
    }

    /** 페이지 캐시를 빼고 공유 메모리는 나눠 센다. 컨테이너의 메모리 한도를 채우는 것과 같은 값이다. */
    fun memoryBytes(): Long = memoryOf(root.pid()) + descendants.sumOf { memoryOf(it.pid()) }

    /** 살아 있으면 [grace] 동안 스스로 정리하게 하고, 남은 것은 강제로 끝낸다. interrupt 가 걸려도 끝까지 한다. */
    fun stop(grace: Duration) {
        refresh()
        if (root.isAlive) {
            root.destroy()
            awaitExit(listOf(root.toHandle()), grace)
        }
        repeat(KILL_ROUNDS) {
            refresh()
            val left = (descendants + root.toHandle()).filter { it.isAlive }
            if (left.isEmpty()) return
            left.forEach { it.destroyForcibly() }
            awaitExit(left, KILL_WAIT)
        }
    }

    private fun awaitExit(handles: List<ProcessHandle>, limit: Duration) {
        CompletableFuture.allOf(*handles.map { it.onExit() }.toTypedArray())
            .completeOnTimeout(null, limit.toMillis(), TimeUnit.MILLISECONDS)
            .join()
    }

    companion object {
        /** RLIMIT_AS 로는 막을 수 없다. Chromium 과 V8 은 쓰지 않는 가상 주소를 크게 잡는다. */
        val memoryReadable = Files.isReadable(PROC.resolve("self/status"))

        /** 그 사이 끝난 프로세스는 0 이다. */
        private fun memoryOf(pid: Long): Long {
            val directory = PROC.resolve(pid.toString())
            return sum(directory.resolve("smaps_rollup"), "Pss_Anon:", "Pss_Shmem:")
                ?: sum(directory.resolve("status"), "RssAnon:")
                ?: 0
        }

        /** [names] 의 값을 바이트로 더한다. 읽을 수 없거나 그 이름이 없으면 null. */
        private fun sum(file: Path, vararg names: String): Long? = try {
            Files.readAllLines(file).map { it.split(Regex("\\s+")) }.filter { it.first() in names }
                .takeIf { it.isNotEmpty() }?.sumOf { it[1].toLong() * 1024 }
        } catch (_: IOException) {
            null
        }
    }
}

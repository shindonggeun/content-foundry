package foundry.domainlayer.render.adapter.out.remotion

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

private const val MIB = 1024L * 1024
private val onLinux = System.getProperty("os.name") == "Linux"

/**
 * Chromium 은 임시 폴더에 유닉스 소켓을 만들고, 그 경로가 107바이트를 넘으면 이유를 알기 어렵게 죽는다.
 * `/render-12345678/tmp` 와 `/org.chromium.Chromium.123456/SingletonSocket` 이 뒤에 붙는다.
 */
private const val MAX_WORK_ROOT_BYTES = 107 - 20 - 45

/**
 * 한도의 근거는 `docs/infra-integration.md` 의 "권장 한도" 다. 렌더 하나를 기준으로 잰 값이라, [concurrency] 를 늘리면
 * 메모리와 디스크도 그만큼 더 필요하다. 디스크는 시작할 때 비어 있는 크기만 보고 다른 렌더가 앞으로 쓸 몫은 빼지 않는다.
 *
 * @param workerDir `workers/render`. Remotion 은 작업 폴더를 기준으로 Chromium 을 찾는다
 * @param workRoot 작업 폴더를 만드는 곳. 메모리(tmpfs)에 두지 않고 다른 용도와 나눠 쓰지 않는다. Linux 에서는 42바이트까지다
 * @param browserExecutable null 이면 Remotion 이 고정한 Chromium 을 쓴다
 * @param memoryLimitBytes 실행기와 자손의 합. 컨테이너 한도(4GiB)보다 작아야 OOM killer 보다 먼저 멈춘다
 * @param tabs 프레임을 그리는 탭 수. 메모리는 이 수를 따라 는다
 */
class RemotionSettings(
    val workerDir: Path,
    val workRoot: Path,
    val command: List<String> = listOf("node", "scripts/render-job.mjs"),
    val browserExecutable: Path? = null,
    val timeout: Duration = Duration.ofMinutes(15),
    val memoryLimitBytes: Long = 3584 * MIB,
    val tabs: Int = 4,
    val concurrency: Int = 1,
    val minFreeBytes: Long = 4096 * MIB,
) {
    init {
        require(workerDir.isAbsolute && Files.isDirectory(workerDir)) { "렌더 실행기의 폴더가 없습니다: $workerDir" }
        require(workRoot.isAbsolute) { "작업 폴더의 위치는 절대 경로로 적습니다: $workRoot" }
        require(!onLinux || workRoot.toString().toByteArray().size <= MAX_WORK_ROOT_BYTES) {
            "작업 폴더의 위치가 ${MAX_WORK_ROOT_BYTES}바이트를 넘어 Chromium 을 띄울 수 없습니다: $workRoot"
        }
        require(browserExecutable == null || browserExecutable.isAbsolute) { "브라우저는 절대 경로로 적습니다: $browserExecutable" }
        require(command.isNotEmpty() && command.none { it.isBlank() }) { "실행 명령이 비었습니다" }
        require(timeout.isPositive) { "제한 시간은 0보다 커야 합니다" }
        require(memoryLimitBytes > 0) { "메모리 한도는 0보다 커야 합니다" }
        require(tabs > 0 && concurrency > 0) { "탭 수와 동시 실행 수는 1 이상입니다" }
        require(minFreeBytes >= 0) { "비어 있어야 하는 디스크는 음수일 수 없습니다" }
    }
}

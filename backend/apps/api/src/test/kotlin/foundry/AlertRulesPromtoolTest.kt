package foundry

import foundry.support.Contracts
import foundry.support.EnabledWithDockerOrOnCi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile

/** 규칙의 문법과 울리는 조건을 Prometheus 의 도구로 확인한다. */
@Testcontainers
@EnabledWithDockerOrOnCi
class AlertRulesPromtoolTest {
    @Test
    fun `alerts fire when they should and stay quiet otherwise`() {
        assertPasses("check", "rules", "content-foundry.rules.yml")
        assertPasses("test", "rules", "content-foundry.rules.test.yml")
    }

    private fun assertPasses(vararg arguments: String) {
        val result = prometheus.execInContainer("sh", "-c", "cd /rules && promtool ${arguments.joinToString(" ")}")
        assertEquals(0, result.exitCode, result.stdout + result.stderr)
    }

    private companion object {
        @Container
        @JvmStatic
        val prometheus: GenericContainer<*> = GenericContainer(DockerImageName.parse("prom/prometheus:v3.8.1"))
            .withCopyFileToContainer(MountableFile.forHostPath(Contracts.dir.resolve("prometheus").path), "/rules")
            .withExposedPorts(9090)
    }
}

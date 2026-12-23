package foundry.support

import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.testcontainers.DockerClientFactory

/**
 * 컨테이너 테스트를 Docker 가 있거나 CI 일 때만 돌린다. `@Testcontainers` 와 함께 붙인다.
 *
 * `disabledWithoutDocker = true` 는 쓰지 않는다. CI 에서 Docker 를 못 찾아도 조용히 건너뛰고 성공으로 끝나기 때문이다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@ExtendWith(DockerOrCiCondition::class)
annotation class EnabledWithDockerOrOnCi

class DockerOrCiCondition : ExecutionCondition {
    override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult =
        evaluate(System.getenv("CI")) { DockerClientFactory.instance().isDockerAvailable }

    companion object {
        fun evaluate(ci: String?, dockerAvailable: () -> Boolean): ConditionEvaluationResult = when {
            ci.toBoolean() -> ConditionEvaluationResult.enabled("CI: Docker 가 없으면 컨테이너 기동에서 실패한다")
            dockerAvailable() -> ConditionEvaluationResult.enabled("Docker 있음")
            else -> ConditionEvaluationResult.disabled("Docker 없음. CI 에서 실행된다")
        }
    }
}

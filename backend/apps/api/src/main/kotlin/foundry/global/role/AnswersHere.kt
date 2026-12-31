package foundry.global.role

import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.env.Profiles
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * 글 공급사를 부르는 빈. API 와, 조사를 실행하는 곳으로 정한 worker(`foundry.research.run-on`)에만 만든다.
 * 실행하는 곳이 바뀌면 여기만 고친다.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Conditional(AnsweringRole::class)
annotation class AnswersHere

internal class AnsweringRole : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean {
        val environment = context.environment
        if (environment.acceptsProfiles(Profiles.of("api"))) return true
        if (!environment.acceptsProfiles(Profiles.of("worker"))) return false
        return when (environment.getProperty(RUN_ON).orEmpty()) {
            "worker" -> true
            "", "off" -> false
            else -> throw IllegalArgumentException("$RUN_ON 은 off 나 worker 여야 합니다")
        }
    }

    private companion object {
        const val RUN_ON = "foundry.research.run-on"
    }
}

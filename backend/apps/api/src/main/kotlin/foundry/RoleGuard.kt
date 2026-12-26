package foundry

import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * 역할 프로필이 없거나, 오타가 섞였거나, worker 나 cli 를 다른 역할과 함께 켜면 기동을 멈춘다.
 * 다른 빈보다 먼저 실행되므로 잘못된 구성으로 DB migration 이나 웹 서버가 시작되지 않는다.
 */
@Component
class RoleGuard : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        val profiles = environment.activeProfiles.ifEmpty { environment.defaultProfiles }.toSet()
        val unknown = profiles - ROLES - ENVIRONMENTS
        val roles = profiles intersect ROLES
        check(unknown.isEmpty()) { "모르는 프로필입니다: $unknown. 역할은 $ROLES, 환경은 $ENVIRONMENTS 입니다" }
        check(roles.isNotEmpty()) { "spring.profiles.active 에 $ROLES 중 하나가 필요합니다" }
        check(roles.size == 1 || roles.none { it in STANDALONE }) { "$STANDALONE 는 다른 역할과 함께 켤 수 없습니다: $roles" }
    }

    private companion object {
        /** cli 는 `java -jar api.jar chatgpt …` 가 켠다. 웹 서버와 migration 없이 명령 하나만 실행한다. */
        val ROLES = setOf("api", "orchestrator", "worker", "cli")
        val STANDALONE = setOf("worker", "cli")

        /** 아직 쓰는 설정은 없다. 새 환경 프로필은 여기에 더해야 기동한다. */
        val ENVIRONMENTS = setOf("dev", "test", "prod")
    }
}

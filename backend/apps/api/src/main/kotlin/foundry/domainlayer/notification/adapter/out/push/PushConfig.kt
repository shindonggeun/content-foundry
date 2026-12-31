package foundry.domainlayer.notification.adapter.out.push

import foundry.domainlayer.notification.adapter.`in`.schedule.PushLoop
import foundry.domainlayer.notification.adapter.out.metrics.MeteredPushGateway
import foundry.domainlayer.notification.application.port.out.PushKeys
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.service.NotificationRetention
import foundry.domainlayer.notification.application.service.PushDispatcher
import foundry.domainlayer.notification.application.service.StopNotices
import foundry.global.metrics.ExternalCallMetrics
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.EnvironmentAware
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.stereotype.Component
import java.time.Duration

private const val PUBLIC_KEY = "foundry.push.vapid.public-key"

/** 키가 로그에 찍히지 않게 data class 로 두지 않는다. */
@ConfigurationProperties("foundry.push.vapid")
class VapidProperties(val publicKey: String, val privateKey: String, val subject: String) {
    /** 셋은 함께 있거나 함께 비어 있어야 한다. */
    val missing: List<String>
        get() = mapOf(
            "PUSH_VAPID_PUBLIC_KEY" to publicKey,
            "PUSH_VAPID_PRIVATE_KEY" to privateKey,
            "PUSH_VAPID_SUBJECT" to subject,
        ).filterValues { it.isBlank() }.keys.toList()

    val enabled: Boolean get() = missing.isEmpty()
}

@ConfigurationProperties("foundry.push")
class PushSettings(val pollInterval: Duration, val claimTtl: Duration, val requestTimeout: Duration) {
    init {
        // 짧으면 보내는 중인 행을 다른 프로세스가 다시 잡아 한 번 더 보낸다
        require(claimTtl >= requestTimeout.multipliedBy(3)) { "foundry.push.claim-ttl 은 request-timeout 의 3배 이상이어야 합니다" }
    }
}

@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(VapidProperties::class, PushSettings::class)
class PushConfig {
    @Bean
    fun pushLoop(
        push: PushStore,
        stops: StopNotices,
        retention: NotificationRetention,
        vapid: VapidProperties,
        settings: PushSettings,
        calls: ExternalCallMetrics,
    ): PushLoop {
        val dispatcher = vapid.takeIf { it.enabled }?.let {
            val signer = VapidSigner(it.publicKey, it.privateKey, it.subject)
            val gateway = MeteredPushGateway(webPushGateway(signer, settings.requestTimeout), calls)
            PushDispatcher(push, gateway, signer.keyId, settings.claimTtl)
        }
        return PushLoop(dispatcher, settings.pollInterval, stops::scan, retention::purge)
    }
}

/** API 는 보내지 않으므로 개인 키를 읽지 않는다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
class PushKeyConfig {
    @Bean
    fun pushKeys(@Value("\${$PUBLIC_KEY}") publicKey: String): PushKeys = VapidPublicKey(publicKey)
}

/** 일부만 적었거나 틀린 키면 DB 에 연결하기 전에 기동을 멈춘다. 메시지에 값을 적지 않는다. 푸시를 다루지 않는 worker 는 보지 않는다. */
@Component
@Profile("api | orchestrator")
class PushSettingsGuard : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        try {
            if (environment.acceptsProfiles(Profiles.of("orchestrator"))) {
                val vapid = Binder.get(environment).bind("foundry.push.vapid", VapidProperties::class.java).get()
                val missing = vapid.missing
                check(missing.size in setOf(0, 3)) { "PUSH_VAPID_* 세 개는 모두 적거나 모두 비웁니다. 빠진 이름: $missing" }
                if (vapid.enabled) VapidSigner(vapid.publicKey, vapid.privateKey, vapid.subject)
            } else {
                VapidPublicKey(environment.getRequiredProperty(PUBLIC_KEY))
            }
        } catch (invalid: IllegalArgumentException) {
            throw IllegalStateException(invalid.message)
        }
    }
}

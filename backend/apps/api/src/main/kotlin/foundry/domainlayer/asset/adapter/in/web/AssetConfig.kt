package foundry.domainlayer.asset.adapter.`in`.web

import foundry.domainlayer.asset.application.service.TempUploadSweeper
import foundry.domainlayer.asset.application.service.TransferLimits
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/** 예약은 API 에서만 켠다. 예약 작업이 있으면 할 일이 없는 역할이 끝나지 않는다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableScheduling
class AssetConfig {
    @Bean
    fun transferLimits() = TransferLimits()
}

@Component
@Profile("api")
class TempUploadSchedule(private val sweeper: TempUploadSweeper) {
    @Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    fun run() = sweeper.sweep()
}

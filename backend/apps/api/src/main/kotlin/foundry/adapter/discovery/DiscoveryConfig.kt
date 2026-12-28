package foundry.adapter.discovery

import foundry.application.channel.ProductionSettingsStore
import foundry.application.connection.ConnectionStore
import foundry.application.discovery.CandidateRecorder
import foundry.application.discovery.DiscoveryHandler
import foundry.application.discovery.DiscoveryRunStore
import foundry.application.discovery.DiscoverySchedule
import foundry.application.discovery.FeedOutcome
import foundry.application.discovery.FeedPort
import foundry.application.discovery.TopicCandidateStore
import foundry.application.discovery.TopicSourceStore
import foundry.application.job.JobCompletion
import foundry.application.job.JobStore
import foundry.application.job.OutboxStore
import foundry.application.topic.TopicStore
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration

@ConfigurationProperties("foundry.discovery")
class DiscoverySettings(val pollInterval: Duration)

@Configuration(proxyBeanMethods = false)
@Profile("orchestrator")
@EnableConfigurationProperties(DiscoverySettings::class)
class DiscoveryScheduleConfig {
    @Bean
    fun discoverySchedule(
        settings: ProductionSettingsStore,
        connections: ConnectionStore,
        runs: DiscoveryRunStore,
        jobs: JobStore,
        outbox: OutboxStore,
        transactions: TransactionOperations,
    ) = DiscoverySchedule(settings, connections, runs, jobs, outbox, transactions)

    @Bean
    fun discoveryScheduleLoop(schedule: DiscoverySchedule, settings: DiscoverySettings) =
        DiscoveryScheduleLoop(schedule, settings.pollInterval)
}

@Configuration(proxyBeanMethods = false)
@Profile("worker")
class DiscoveryWorkerConfig {
    /** 주소를 검사하고 접속하는 코드(#108)가 들어올 때까지 모든 출처를 실패로 끝낸다. 접속하는 코드를 두 벌 두지 않는다. */
    @Bean
    fun feeds() = FeedPort { FeedOutcome.Failed("FEED_READER_UNAVAILABLE") }

    @Bean
    fun discoveryHandler(
        sources: TopicSourceStore,
        runs: DiscoveryRunStore,
        candidates: TopicCandidateStore,
        recorder: CandidateRecorder,
        topics: TopicStore,
        settings: ProductionSettingsStore,
        feeds: FeedPort,
        completion: JobCompletion,
        transactions: TransactionOperations,
    ) = DiscoveryHandler(sources, runs, candidates, recorder, topics, settings, feeds, completion, transactions)
}

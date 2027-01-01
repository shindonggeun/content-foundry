package foundry.domainlayer.discovery.adapter.out.feed

import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.discovery.adapter.`in`.schedule.DiscoveryScheduleLoop
import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.discovery.application.port.out.FeedPort
import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.application.port.out.TopicSourceStore
import foundry.domainlayer.discovery.application.service.CandidateRecorder
import foundry.domainlayer.discovery.application.service.DiscoveryHandler
import foundry.domainlayer.discovery.application.service.DiscoverySchedule
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
import foundry.domainlayer.discovery.application.service.ResearchRecorder
import foundry.domainlayer.discovery.application.service.ResearchSteps
import foundry.domainlayer.discovery.application.service.ScheduledResearch
import foundry.domainlayer.discovery.application.service.SealedResearchReader
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.search.adapter.out.http.webGet
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.application.service.TopicReader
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
    @Bean
    fun feeds(): FeedPort = FeedReader(webGet())

    @Bean
    fun scheduledResearch(
        acceptance: ResearchAcceptance,
        connections: ConnectionStore,
        access: ChannelAccess,
        jobs: JobStore,
        outbox: OutboxStore,
        runs: ResearchRunStore,
    ) = ScheduledResearch(acceptance, connections, access, jobs, outbox, runs)

    @Bean
    fun discoveryHandler(
        sources: TopicSourceStore,
        runs: DiscoveryRunStore,
        candidates: TopicCandidateStore,
        recorder: CandidateRecorder,
        topics: TopicStore,
        settings: ProductionSettingsStore,
        research: ScheduledResearch,
        feeds: FeedPort,
        completion: JobCompletion,
        transactions: TransactionOperations,
    ) = DiscoveryHandler(sources, runs, candidates, recorder, topics, settings, research, feeds, completion, transactions)

    /** 작업의 lease 를 확인하므로 작업을 실행하는 worker 에만 있다. */
    @Bean
    fun researchSteps(
        topics: TopicReader,
        runs: ResearchRunStore,
        research: ResearchReader,
        approvals: EvidenceApprovals,
        recorder: ResearchRecorder,
        sealed: SealedResearchReader,
        completion: JobCompletion,
        transactions: TransactionOperations,
    ) = ResearchSteps(topics, runs, research, approvals, recorder, sealed, completion, transactions)
}

package foundry.support

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.application.service.RevisionClaims
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.discovery.application.service.EvidenceApprovals
import foundry.domainlayer.discovery.application.service.NewEvidenceDecision
import foundry.domainlayer.discovery.application.service.SealedResearchReader
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.appendCommand
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.getBean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * 콘텐츠 하나와 그 대본의 주장 연결, 근거와 대본의 승인, 승인을 가리키는 작업. API 가 없는 역할에서도 쓰게 유스케이스를 직접 부른다.
 * 대본의 작업을 만드는 API 는 아직 없다(#51). [actor] 는 채널의 OWNER 다.
 */
class ReviewedScript(beans: BeanFactory, private val actor: Actor, private val channel: UUID) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val service = beans.getBean<ContentService>()
    private val claims = beans.getBean<RevisionClaims>()
    private val approvals = beans.getBean<ScriptApprovals>()
    private val evidence = beans.getBean<EvidenceApprovals>()
    private val evidenceDecisions = beans.getBean<EvidenceDecisions>()
    private val sealed = beans.getBean<SealedResearchReader>()
    private val settings = beans.getBean<ProductionSettingsService>()
    private val jobs = beans.getBean<JobStore>()
    private val outbox = beans.getBean<OutboxStore>()
    private val transactions = beans.getBean<TransactionTemplate>()
    private lateinit var current: RevisionSummary

    /** 다음 변경이 If-Match 로 보낼 버전. */
    var version = 1
        private set

    val topic: UUID = UUID.randomUUID()
    val content: UUID = run {
        beans.getBean<TopicStore>().insert(topic, channel, NewTopic("주제", brief = null), TopicStatus.DISCOVERED)
        checkNotNull(beans.getBean<ContentStore>().insert(UUID.randomUUID(), topic, ContentState.DRAFT)).id
    }

    /** 새 revision 을 저장한다. [draft] 를 주지 않으면 부를 때마다 내용이 다르다. */
    fun edit(draft: RevisionDraft = sampleDraft.copy(title = "제목 ${UUID.randomUUID()}")): RevisionSummary =
        change { service.addRevision(channel, content, version, draft, actor.userId, "trace") }

    /** 현재 revision 의 연결 전체를 바꾼다. [researchRevision] 은 [research] 로 먼저 봉인한다. */
    fun link(vararg entries: ClaimEntry, researchRevision: Int = 1): RevisionSummary =
        change { replaceLinks(entries.toList(), researchRevision) }

    /** 부르는 쪽의 트랜잭션에서 실행한다. */
    fun replaceLinks(
        entries: List<ClaimEntry>, researchRevision: Int = 1, revision: UUID = current.id, version: Int = this.version,
    ): Content = claims.replace(channel, content, revision, version, researchRevision, entries, actor.userId, "trace")

    /** 커밋하고, 바뀐 현재 revision 과 버전을 기억한다. */
    fun change(action: () -> Content): RevisionSummary {
        val changed = checkNotNull(transactions.execute { action() })
        version = changed.version
        return checkNotNull(changed.currentRevision).also { current = it }
    }

    /** 의견만 담아 봉인한 조사 회차. 근거가 없어도 승인할 수 있다. 연결은 주장의 판정을 보지 않는다. */
    fun research(researchRevision: Int, claims: List<ClaimRef> = List(2) { ClaimRef(UUID.randomUUID(), 1) }): List<ClaimRef> {
        val pack = arrayOf<Any>(channel, topic, researchRevision)
        transactions.executeWithoutResult {
            jdbc.sql("INSERT INTO claim_packs (channel_id, topic_id, research_revision) VALUES (?, ?, ?)").params(*pack).update()
            claims.forEachIndexed { index, claim ->
                jdbc.sql(
                    """
                    INSERT INTO claim_pack_claims
                        (channel_id, topic_id, research_revision, claim_position, claim_id, claim_version, statement, scope,
                         claim_type)
                    VALUES (?, ?, ?, ?, ?, ?, ?, '범위', 'OPINION')
                    """,
                ).params(*pack, index + 1, claim.claimId, claim.version, "주장 $index").update()
            }
            jdbc.sql("INSERT INTO claim_pack_seals (channel_id, topic_id, research_revision) VALUES (?, ?, ?)").params(*pack).update()
        }
        return claims
    }

    /** 주제의 가장 최근 조사 회차 [researchRevision] 에 결정한다. 근거 승인의 ID 를 돌려준다. */
    fun decideEvidence(decision: ApprovalDecision = ApprovalDecision.APPROVE, researchRevision: Int = 1): UUID {
        lateinit var decided: UUID
        val hash = checkNotNull(sealed.find(ResearchRevision(channel, topic, researchRevision))).subjectHash
        val seen = evidenceDecisions.findLatest(channel, topic)?.id
        val request = IdempotentRequest("decideEvidence", randomKey(), stableHash("test"))
        evidence.decide(actor, topic, NewEvidenceDecision(decision, researchRevision, hash, seen), request, "trace") {
            decided = it.id
            StoredResponse(201, "{}")
        }
        return decided
    }

    /** 검수를 요청한 상태로 바꾸고 결정한다. 결정의 ID 를 돌려준다. */
    fun decide(revision: RevisionSummary, decision: ApprovalDecision = ApprovalDecision.APPROVE): UUID {
        jdbc.setContentState(content, ContentState.AWAITING_SCRIPT_REVIEW)
        return submit(revision, decision)
    }

    /** 음성 방식을 다른 것으로 바꾸고, 검수를 지난 [revision] 을 고치지 않고 다시 승인한다(P3-36). 결정의 ID 를 돌려준다. */
    fun reapproveWithOtherVoice(revision: RevisionSummary): UUID {
        val before = settings.get(actor, channel)
        val other = VoiceSource.entries.single { it != before.values.voiceSource }
        val values = before.values.copy(chosenVoiceSource = other, voiceId = "fake-ko")
        val saved = settings.save(actor, channel, before.version, values, "trace")
        return submit(revision, productionSettingsVersion = saved.version)
    }

    /** 지금 상태에서 [revision] 을 본 대로 결정한다. 근거 승인은 지금 유효한 것을 본 것으로 한다. */
    fun submit(
        revision: RevisionSummary, decision: ApprovalDecision = ApprovalDecision.APPROVE, productionSettingsVersion: Int? = null,
    ): UUID {
        lateinit var decided: UUID
        val reviewed = NewScriptDecision(
            decision, revision.revisionNo, approvals.subjectHash(channel, revision),
            productionSettingsVersion = productionSettingsVersion,
        )
        val request = IdempotentRequest("decideScript", randomKey(), stableHash("test"))
        approvals.decide(actor, revision.id, reviewed, request, "trace") {
            decided = it.id
            StoredResponse(201, "{}")
        }
        version++
        return decided
    }

    /** [approval] 이 유효한지 보지 않고 작업과 실행 명령을 커밋한다. 무엇을 하는 작업인지 상관없으면 발굴의 종류로 만든다. */
    fun start(
        revision: RevisionSummary,
        approval: UUID,
        input: Map<String, String> = mapOf("requestId" to "${UUID.randomUUID()}"),
        type: JobType = JobType.DISCOVERY_RUN,
        id: UUID = UUID.randomUUID(),
    ): Job {
        val target = JobRevision(content, revision.id, revision.revisionNo, approval)
        val job = NewJob(id, channel, type, input, "trace-${UUID.randomUUID()}", target)
        return checkNotNull(transactions.execute { jobs.insertReady(job).also { outbox.appendCommand(it) } })
    }
}

/**
 * 아직 API 로 만들 수 없는 결정을 넣고 ID 를 돌려준다. [no] 는 이 revision 에 내린 결정의 순번이다.
 * [settings] 는 [approvedSettings] 로 읽은 제작 설정이고, 없으면 V30 전의 승인처럼 비운다.
 */
fun JdbcClient.insertDecision(
    channel: UUID, revision: UUID, revisionNo: Int, subjectHash: String, no: Int, decision: String, actor: UUID,
    settings: Map<String, Any?> = emptyMap(),
): UUID {
    val id = UUID.randomUUID()
    val row = settings + mapOf(
        "id" to id, "channel_id" to channel, "kind" to "SCRIPT", "subject_id" to revision, "revision_id" to revision,
        "subject_version" to revisionNo, "subject_hash" to subjectHash, "decision_no" to no, "decision" to decision,
        "actor_id" to actor, "trace_id" to "trace",
    )
    sql("INSERT INTO approvals (${row.keys.joinToString()}) VALUES (${row.keys.joinToString { "?" }})")
        .params(row.values.toList()).update()
    return id
}

package foundry.support

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.scriptSubjectHash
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
 * 콘텐츠 하나와 그 대본의 승인, 승인을 가리키는 작업. API 가 없는 역할에서도 쓰게 유스케이스를 직접 부른다.
 * 운영에서 대본의 작업을 만드는 종류는 아직 없어(#46, #48) 발굴의 종류로 만든다. [actor] 는 채널의 OWNER 다.
 */
class ReviewedScript(beans: BeanFactory, private val actor: Actor, private val channel: UUID) {
    private val jdbc = beans.getBean<JdbcClient>()
    private val service = beans.getBean<ContentService>()
    private val approvals = beans.getBean<ScriptApprovals>()
    private val jobs = beans.getBean<JobStore>()
    private val outbox = beans.getBean<OutboxStore>()
    private val transactions = beans.getBean<TransactionTemplate>()
    private var version = 1

    val content: UUID = run {
        val topic = UUID.randomUUID()
        beans.getBean<TopicStore>().insert(topic, channel, NewTopic("주제", brief = null), TopicStatus.DISCOVERED)
        checkNotNull(beans.getBean<ContentStore>().insert(UUID.randomUUID(), topic, ContentState.DRAFT)).id
    }

    /** 새 revision 을 저장한다. [draft] 를 주지 않으면 부를 때마다 내용이 다르다. */
    fun edit(draft: RevisionDraft = sampleDraft.copy(title = "제목 ${UUID.randomUUID()}")): RevisionSummary {
        val edited = transactions.execute { service.addRevision(channel, content, version, draft, actor.userId, "trace") }
        version = checkNotNull(edited).version
        return checkNotNull(edited.currentRevision)
    }

    /** 검수를 요청한 상태로 바꾸고 결정한다. 결정의 ID 를 돌려준다. */
    fun decide(revision: RevisionSummary, decision: ApprovalDecision = ApprovalDecision.APPROVE): UUID {
        jdbc.setContentState(content, ContentState.AWAITING_SCRIPT_REVIEW)
        lateinit var decided: UUID
        val reviewed =
            NewScriptDecision(decision, revision.revisionNo, scriptSubjectHash(revision.id, revision.contentHash))
        val request = IdempotentRequest("decideScript", randomKey(), stableHash("test"))
        approvals.decide(actor, revision.id, reviewed, request, "trace") {
            decided = it.id
            StoredResponse(201, "{}")
        }
        version++
        return decided
    }

    /** [approval] 이 유효한지 보지 않고 작업과 실행 명령을 커밋한다. */
    fun start(
        revision: RevisionSummary,
        approval: UUID,
        input: Map<String, String> = mapOf("requestId" to "${UUID.randomUUID()}"),
    ): Job {
        val target = JobRevision(content, revision.id, revision.revisionNo, approval)
        val job = NewJob(UUID.randomUUID(), channel, JobType.DISCOVERY_RUN, input, "trace-${UUID.randomUUID()}", target)
        return checkNotNull(transactions.execute { jobs.insertReady(job).also { outbox.appendCommand(it) } })
    }
}

/** 아직 API 로 만들 수 없는 결정을 넣고 ID 를 돌려준다. [no] 는 이 revision 에 내린 결정의 순번이다. */
fun JdbcClient.insertDecision(
    channel: UUID, revision: UUID, revisionNo: Int, subjectHash: String, no: Int, decision: String, actor: UUID,
): UUID {
    val id = UUID.randomUUID()
    sql(
        """
        INSERT INTO approvals
            (id, channel_id, kind, subject_id, revision_id, subject_version, subject_hash, decision_no, decision,
             actor_id, trace_id)
        VALUES (?, ?, 'SCRIPT', ?, ?, ?, ?, ?, ?, ?, 'trace')
        """,
    ).params(id, channel, revision, revision, revisionNo, subjectHash, no, decision, actor).update()
    return id
}

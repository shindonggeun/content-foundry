package foundry.domainlayer.render.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ArchiveStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.count
import foundry.support.randomSlug
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.OffsetDateTime
import java.util.UUID

/** P3-41: V37 의 주제 승인, 제작 승인, 제작과 완성본. P3-56: V43 의 최종 영상 승인. 앱이 만들지 않는 행도 DB 가 거절하는지 SQL 로 확인한다. */
@PostgresApiTest
class ProductionTablesPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val archives: ArchiveStore,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val mine = Review()

    /** 대본을 승인하고 조사 회차를 봉인한 콘텐츠 하나. */
    private inner class Review(val channel: UUID = newChannel()) {
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel).apply { research(1) }
        val topic = script.topic
        val revision = script.edit()
        val scriptApproval = script.decide(revision)

        fun approval(kind: String, vararg changes: Pair<String, Any?>): Map<String, Any?> {
            val subject = if (kind == "PRODUCTION") revision.id else topic
            val column = mapOf("PRODUCTION" to "revision_id", "TOPIC" to "approved_topic_id", "EVIDENCE" to "topic_id").getValue(kind)
            return mapOf(
                "id" to UUID.randomUUID(), "channel_id" to channel, "kind" to kind, "subject_id" to subject, column to subject,
                "subject_version" to 1, "subject_hash" to HASH, "decision_no" to 1, "decision" to "APPROVE",
                "actor_id" to owner.id, "trace_id" to "trace",
            ) + changes
        }

        fun approve(kind: String, vararg changes: Pair<String, Any?>): UUID =
            approval(kind, *changes).let { insert("approvals", it); it["id"] as UUID }

        /** 부를 때마다 새 제작 승인을 묶는다. */
        fun production(no: Int = 1): Map<String, Any?> = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "content_id" to script.content, "revision_id" to revision.id,
            "production_no" to no, "topic_approval_id" to approve("TOPIC", "decision_no" to no),
            "evidence_approval_id" to approve("EVIDENCE", "decision_no" to no), "script_approval_id" to scriptApproval,
            "production_approval_id" to approve("PRODUCTION", "decision_no" to no),
        )

        fun job(production: Any?, vararg changes: Pair<String, Any?>): UUID {
            val id = UUID.randomUUID()
            val row = mapOf(
                "id" to id, "channel_id" to channel, "subject_type" to "REVISION", "subject_id" to revision.id,
                "subject_version" to 1, "revision_id" to revision.id, "script_approval_id" to scriptApproval,
                "type" to "RENDER_FINAL", "parameter_hash" to stableHash("$id"), "status" to "READY", "trace_id" to "trace",
                "input" to """{"productionId":"$production"}""",
            )
            insert("jobs", row + changes)
            return id
        }

        fun video(vararg changes: Pair<String, Any?>): UUID {
            val id = UUID.randomUUID()
            val now = OffsetDateTime.now()
            val row = mapOf(
                "id" to id, "channel_id" to channel, "kind" to "VIDEO", "media_type" to "video/mp4",
                "object_key" to "channels/$channel/assets/$id/original.mp4", "sha256" to "a".repeat(64), "size_bytes" to 1L,
                "duration_ms" to 5000, "source_mode" to "LOCAL", "rights_status" to "REVIEW_REQUIRED", "status" to "READY",
                "ready_at" to now, "expires_at" to now.plusDays(1),
            )
            insert("assets", row + changes)
            return id
        }

        fun render(production: Map<String, Any?>): Map<String, Any?> = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "production_id" to production["id"], "job_id" to job(production["id"]),
            "asset_id" to video(), "timeline_sha256" to "b".repeat(64), "check_record" to "{}",
        )

        /** 제작 하나를 완성하고 완성본의 ID 를 돌려준다. */
        fun finish(): UUID = render(production().also { insert("productions", it) }).also { insert("renders", it) }["id"] as UUID

        fun finalVideo(render: UUID): Map<String, Any?> =
            approval("TOPIC", "kind" to "FINAL_VIDEO", "subject_id" to render, "render_id" to render) - "approved_topic_id"
    }

    @Test
    fun `a topic approval names only its topic`() {
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("approvals_$constraint") { mine.approve("TOPIC", *changes) }
        refused("subject", "approved_topic_id" to null)
        refused("subject", "subject_id" to UUID.randomUUID())
        refused("subject", "subject_version" to 2)
        refused("subject", "topic_id" to mine.topic)
        refused("subject", "revision_id" to mine.revision.id)
        refused("subject", "kind" to "EVIDENCE")
        // 다른 채널의 주제
        Review().topic.let { refused("topic_fk", "approved_topic_id" to it, "subject_id" to it) }
        refused("production_settings_complete", *jdbc.approvedSettings(mine.channel).toList().toTypedArray())
        mine.approve("TOPIC")
        refused("subject_decision_no_key")
        mine.approve("TOPIC", "decision_no" to 2, "decision" to "REJECT")
    }

    @Test
    fun `a production approval names only its revision`() {
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("approvals_$constraint") { mine.approve("PRODUCTION", *changes) }
        refused("subject", "revision_id" to null)
        refused("subject", "subject_id" to UUID.randomUUID())
        refused("subject", "topic_id" to mine.topic)
        refused("subject", "approved_topic_id" to mine.topic)
        refused("revision_fk", "subject_version" to 2)
        Review().revision.id.let { refused("revision_fk", "revision_id" to it, "subject_id" to it) }
        refused("production_settings_complete", *jdbc.approvedSettings(mine.channel).toList().toTypedArray())
        refused("kind", "kind" to "RENDER")
        // 같은 revision 의 대본 승인과 순번을 따로 센다
        mine.approve("PRODUCTION")
        refused("subject_decision_no_key")
    }

    @Test
    fun `a production binds four approvals of its own content`() {
        val production = mine.production()
        val sibling = Review(mine.channel)
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("productions_$constraint") { insert("productions", production + changes) }

        // 같은 채널의 다른 주제에 한 승인. 종류와 결정은 맞다
        refused("follow_approvals", "topic_approval_id" to sibling.approve("TOPIC"))
        refused("follow_approvals", "evidence_approval_id" to sibling.approve("EVIDENCE"))
        // 다른 revision 의 승인은 트리거가 아니라 FK 가 거절한다
        refused("script_approval_fk", "script_approval_id" to sibling.scriptApproval)
        refused("production_approval_fk", "production_approval_id" to sibling.approve("PRODUCTION"))
        // 자리가 바뀐 승인
        refused("follow_approvals", "script_approval_id" to production["production_approval_id"])
        refused("follow_approvals", "production_approval_id" to production["script_approval_id"])
        refused("follow_approvals", "topic_approval_id" to production["evidence_approval_id"])
        // 반려한 결정
        listOf("TOPIC" to "topic", "EVIDENCE" to "evidence", "PRODUCTION" to "production").forEach { (kind, column) ->
            val rejected = mine.approve(kind, "decision_no" to 9, "decision" to "REJECT")
            refused("follow_approvals", "${column}_approval_id" to rejected)
        }
        listOf(0, 2).forEach { refused("in_order", "production_no" to it) }
        refused("follow_approvals", "content_id" to sibling.script.content)
        assertEquals(0, jdbc.count("productions WHERE channel_id = '${mine.channel}'"))

        insert("productions", production)
        refused("approvals_key", "id" to UUID.randomUUID(), "production_no" to 2)
        val next = mine.production(2)
        listOf(1, 3).forEach { no -> assertRejected("productions_in_order") { insert("productions", next + ("production_no" to no)) } }
        insert("productions", next)
        // 같은 내용이라도 새로 확인하면 앞 번호와 겹치지 않는 제작이 된다
        assertEquals(2, jdbc.count("productions WHERE content_id = '${mine.script.content}'"))
    }

    @Test
    fun `a production is made only for the current revision`() {
        val production = mine.production()
        mine.script.edit()
        assertRejected("productions_follow_approvals") { insert("productions", production) }
    }

    /** 대본 승인은 V20 의 FK 로 revision 까지 묶이지만, 반려한 결정과 다른 채널은 여기서 막는다. */
    @Test
    fun `a production cannot use a rejected script or cross channels`() {
        val production = mine.production()
        val other = Review()
        assertRejected("productions_follow_approvals") {
            insert("productions", production + ("script_approval_id" to mine.rejectedScript()))
        }
        assertRejected("productions_follow_approvals") { insert("productions", other.production() + ("channel_id" to mine.channel)) }
        listOf("topic", "evidence").forEach { column ->
            val foreign = other.approve(column.uppercase(), "decision_no" to 5)
            assertRejected("productions_follow_approvals") { insert("productions", production + ("${column}_approval_id" to foreign)) }
        }
    }

    @Test
    fun `an archived content takes no production`() {
        val production = mine.production()
        val archive = "UPDATE contents SET archived_at = %s WHERE id = '${mine.script.content}'"
        jdbc.sql(archive.format("now()")).update()
        val failure = assertThrows(RuntimeException::class.java) { insert("productions", production) }
        assertTrue(archives.isArchivedWrite(failure), "$failure")
        jdbc.sql(archive.format("NULL")).update()
        insert("productions", production)
    }

    @Test
    fun `a production has one render made by its own job`() {
        val production = mine.production().also { insert("productions", it) }
        val id = production["id"]
        val render = mine.render(production)
        val other = Review()
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("renders_$constraint") { insert("renders", render + changes) }

        refused("follow_production", "job_id" to mine.job(id, "type" to "DISCOVERY_RUN"))
        refused("follow_production", "job_id" to other.job(id))
        refused("follow_production", "job_id" to Review(mine.channel).job(id))
        // 같은 revision 을 다시 승인한 뒤의 작업
        refused("follow_production", "job_id" to mine.job(id, "script_approval_id" to mine.approvedAgain()))
        // 같은 대본 승인의 다른 제작과, 제작을 적지 않은 작업
        refused("follow_production", "job_id" to mine.job(UUID.randomUUID()))
        refused("follow_production", "job_id" to mine.job(id, "input" to "{}"))
        refused("follow_production", "production_id" to UUID.randomUUID())
        refused("asset_is_video", "asset_id" to other.video())
        refused("asset_is_video", "asset_id" to mine.video("status" to "PENDING", "ready_at" to null))
        refused("asset_is_video", "asset_id" to mine.video("kind" to "AUDIO", "media_type" to "audio/wav"))
        refused("asset_is_video", "asset_id" to mine.video("source_mode" to "MANUAL_IMPORT"))
        refused("timeline_sha256_format", "timeline_sha256" to "B".repeat(64))
        refused("check_record", "check_record" to "[]")
        assertEquals(0, jdbc.count("renders WHERE channel_id = '${mine.channel}'"))

        insert("renders", render)
        refused("production_key", "id" to UUID.randomUUID(), "job_id" to mine.job(id), "asset_id" to mine.video())
        val next = mine.production(2).also { insert("productions", it) }
        assertRejected("renders_asset_key") { insert("renders", mine.render(next) + ("asset_id" to render["asset_id"])) }
        assertRejected("renders_follow_production") { insert("renders", mine.render(next) + ("job_id" to render["job_id"])) }
        insert("renders", mine.render(next))
    }

    /** V43. 앱은 지금 제작의 완성본인지와 해시를 본다. DB 는 다른 완성본이나 다른 종류의 승인으로 읽힐 행을 막는다. */
    @Test
    fun `a final video approval names only its render`() {
        val render = mine.finish()
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("approvals_$constraint") { insert("approvals", mine.finalVideo(render) + changes) }
        refused("subject", "subject_id" to UUID.randomUUID())
        refused("subject", "topic_id" to mine.topic)
        refused("subject", "approved_topic_id" to mine.topic)
        refused("subject", "revision_id" to mine.revision.id)
        refused("subject", "kind" to "SCRIPT")
        for (kind in listOf("PRODUCTION", "TOPIC", "EVIDENCE")) {
            assertRejected("approvals_subject") { mine.approve(kind, "decision_no" to 5, "render_id" to render) }
        }
        // 다른 채널의 완성본, 없는 완성본, 그 제작이 아닌 번호
        listOf(Review().finish(), UUID.randomUUID(), null).forEach { refused("follow_render", "render_id" to it, "subject_id" to it) }
        refused("follow_render", "subject_version" to 2)
        refused("production_settings_complete", *jdbc.approvedSettings(mine.channel).toList().toTypedArray())

        val approval = mine.finalVideo(render).also { insert("approvals", it) }
        refused("subject_decision_no_key")
        insert("approvals", mine.finalVideo(render) + mapOf("decision_no" to 2, "decision" to "REJECT"))
        // 이 승인을 대본이나 제작의 승인으로 쓰지 못한다
        assertRejected("jobs_script_approval_fk") { mine.job(null, "script_approval_id" to approval["id"]) }
        val next = mine.production(2)
        listOf("topic", "evidence", "script", "production").forEach {
            assertRejected("productions_follow_approvals") { insert("productions", next + ("${it}_approval_id" to approval["id"])) }
        }
    }

    @Test
    fun `an archived content or channel takes no final video approval`() {
        val render = mine.finish()
        for ((table, id) in listOf("contents" to mine.script.content, "channels" to mine.channel)) {
            val archive = "UPDATE $table SET archived_at = %s WHERE id = '$id'"
            jdbc.sql(archive.format("now()")).update()
            val failure = assertThrows(RuntimeException::class.java) { insert("approvals", mine.finalVideo(render)) }
            assertTrue(archives.isArchivedWrite(failure), "$failure")
            jdbc.sql(archive.format("NULL")).update()
        }
        insert("approvals", mine.finalVideo(render))
    }

    @Test
    fun `productions and renders never change`() {
        val production = mine.production().also { insert("productions", it) }
        insert("renders", mine.render(production))
        listOf("productions", "renders").forEach { table ->
            listOf("UPDATE $table SET created_at = now()", "DELETE FROM $table").forEach {
                assertRejected("append-only table: $table") { jdbc.sql("$it WHERE channel_id = ?").param(mine.channel).update() }
            }
            assertRejected("append-only table: ") { jdbc.sql("TRUNCATE $table CASCADE").update() }
        }
    }

    private fun Review.rejectedScript(): UUID = script.decide(revision, ApprovalDecision.REJECT)

    private fun Review.approvedAgain(): UUID = script.decide(revision)

    /** 의도한 제약이 거절했는지 이름으로 확인한다. */
    private fun assertRejected(constraint: String, change: () -> Unit) {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
    }

    private fun insert(table: String, row: Map<String, Any?>) {
        val values = row.keys.joinToString { if (it == "check_record" || it == "input") "CAST(? AS jsonb)" else "?" }
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES ($values)").params(row.values.toList()).update()
    }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        insert("channels", mapOf("id" to it, "slug" to randomSlug(), "locale" to "ko-KR", "zone_id" to "Asia/Seoul"))
        jdbc.addMember(it, owner, "OWNER")
    }

    private companion object {
        val HASH = stableHash("a")
    }
}

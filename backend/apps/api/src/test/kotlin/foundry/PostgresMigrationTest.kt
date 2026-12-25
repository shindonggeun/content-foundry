package foundry

import foundry.application.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestUser
import foundry.support.randomKey
import foundry.support.randomSlug
import foundry.support.readTopicManifest
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** P0-02 와 V2, V3: 빈 PostgreSQL 에 migration 을 적용하고, 앱을 거치지 않아도 DB 가 잘못된 행을 거절한다. */
@PostgresApiTest
class PostgresMigrationTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val flyway: Flyway,
) {
    private class Json(val text: String)

    @Test
    fun `migrations apply once to an empty database`() {
        assertEquals("3", flyway.info().current().version.version)
        assertEquals(0, flyway.migrate().migrationsExecuted)
    }

    @Test
    fun `channel slug rules are enforced by the database`() {
        val slug = randomSlug()
        channel(slug)
        assertRejected("channels_slug_key") { channel(slug) }
        assertRejected("channels_slug_check") { channel("Not Valid") }
    }

    @Test
    fun `users and members are checked`() {
        val user = user()
        assertRejected("users_login_id_format") { insert("users", userRow() + ("login_id" to "Upper-Case")) }
        val hash = userRow()["password_hash"].toString()
        listOf("plain", "{noop}plain", "{bcrypt}plain", hash.removePrefix("{bcrypt}"), hash.replace("$10$", "$99$")).forEach {
            assertRejected("users_password_hash_bcrypt") { insert("users", userRow() + ("password_hash" to it)) }
        }
        val member = mapOf("channel_id" to channel(), "user_id" to user, "role" to "EDITOR")
        assertRejected("channel_members_role") { insert("channel_members", member + ("role" to "ADMIN")) }
        insert("channel_members", member)
        assertRejected("channel_members_pkey") { insert("channel_members", member + ("role" to "OWNER")) }
    }

    @Test
    fun `job state and lease agree`() {
        val channel = channel()
        assertRejected("jobs_status") { insert("jobs", job(channel) + ("status" to "DONE")) }
        assertRejected("jobs_subject") { insert("jobs", job(channel) + ("subject_type" to "TOPIC")) }
        assertRejected("jobs_subject") { insert("jobs", job(channel) + ("subject_id" to channel())) }
        assertRejected("jobs_lease") { insert("jobs", job(channel) + ("status" to "RUNNING")) }
        val lease = mapOf("lease_token" to UUID.randomUUID(), "worker_id" to "worker-1")
        assertRejected("jobs_lease") { insert("jobs", job(channel) + ("status" to "RUNNING") + lease) }

        val job = insertJob(channel)
        val leased = "UPDATE jobs SET lease_token = ?, lease_until = now(), worker_id = 'worker-1' WHERE id = ?"
        assertRejected("jobs_lease") { jdbc.sql(leased).params(UUID.randomUUID(), job).update() }
        val running = leased.replace("SET ", "SET status = 'RUNNING', ")
        assertEquals(1, jdbc.sql(running).params(UUID.randomUUID(), job).update())
    }

    @Test
    fun `business key allows one job per channel, subject, step and parameters`() {
        val channel = channel()
        val job = job(channel)
        insert("jobs", job)
        assertRejected("jobs_business_key") { insert("jobs", job + ("id" to UUID.randomUUID())) }
        insert("jobs", job + ("id" to UUID.randomUUID()) + ("subject_version" to 1))
        val other = channel()
        insert("jobs", job + ("id" to UUID.randomUUID()) + ("channel_id" to other) + ("subject_id" to other))
    }

    @Test
    fun `rows cannot point at a job of another channel`() {
        val (channel, other) = List(2) { channel() }
        val (job, sibling, foreign) = listOf(insertJob(channel), insertJob(channel), insertJob(other))
        fun dependency(id: UUID, on: UUID) = mapOf("channel_id" to channel, "job_id" to id, "depends_on_job_id" to on)

        insert("job_dependencies", dependency(job, sibling))
        assertRejected("job_dependencies_depends_on_fk") { insert("job_dependencies", dependency(job, foreign)) }
        assertRejected("job_dependencies_job_fk") { insert("job_dependencies", dependency(foreign, job)) }
        assertRejected("job_dependencies_no_self") { insert("job_dependencies", dependency(job, job)) }

        assertRejected("job_attempts_job_fk") { insert("job_attempts", attempt(channel, foreign)) }
        insert("job_attempts", attempt(channel, job))
        assertRejected("job_attempts_job_attempt_key") { insert("job_attempts", attempt(channel, job)) }
        assertRejected("job_attempts_end") { insert("job_attempts", attempt(channel, sibling) + ("outcome" to "SUCCEEDED")) }

        assertRejected("outbox_events_job_fk") { insert("outbox_events", outbox(channel, foreign)) }
    }

    @Test
    fun `outbox holds one event per job, generation and type`() {
        val channel = channel()
        val job = insertJob(channel)
        insert("outbox_events", outbox(channel, job))
        assertRejected("outbox_events_semantic_key") { insert("outbox_events", outbox(channel, job)) }
        // 작업이 없는 이벤트는 봉투의 jobId 도 null 이다
        repeat(2) { insert("outbox_events", outbox(channel, job = null)) }

        val event = outbox(channel, insertJob(channel))
        listOf(outbox(channel, insertJob(channel), generation = null), outbox(channel, job = null, generation = 1)).forEach {
            assertRejected("outbox_events_job_generation") { insert("outbox_events", it) }
        }
        assertRejected("outbox_events_sent") { insert("outbox_events", event + ("status" to "SENT")) }
    }

    @Test
    fun `outbox stores the topic without its environment`() {
        val channel = channel()
        readTopicManifest().keys.flatMap { listOf(it, "$it.dlt") }.forEach { suffix ->
            insert("outbox_events", outbox(channel, job = null) + ("topic_suffix" to suffix))
        }
        listOf("content-foundry.dev.job.discovery.v1", "job.discovery", "job.discovery.v1.dlt.dlt", "dev.job.v1").forEach {
            assertRejected("outbox_events_topic_format") {
                insert("outbox_events", outbox(channel, job = null) + ("topic_suffix" to it))
            }
        }
    }

    /** 정상 봉투에서 한 필드만 바꾸거나 빼서 비교를 하나씩 확인한다. */
    @ParameterizedTest
    @ValueSource(strings = ["eventId", "eventType", "channelId", "jobId", "dispatchGeneration"])
    fun `envelope must match its row`(field: String) {
        val channel = channel()
        val event = outbox(channel, insertJob(channel))
        val envelope = Contracts.json.readTree((event.getValue("envelope") as Json).text) as ObjectNode
        val changed = when (field) {
            "eventType" -> envelope.deepCopy().put(field, "OTHER_EVENT")
            "dispatchGeneration" -> envelope.deepCopy().put(field, 2)
            else -> envelope.deepCopy().put(field, UUID.randomUUID().toString())
        }
        listOf(changed, envelope.deepCopy().putNull(field), envelope.deepCopy().without(field)).forEach {
            assertRejected("outbox_events_envelope_matches") {
                insert("outbox_events", event + ("envelope" to Json(it.toString())))
            }
        }
        insert("outbox_events", event)
    }

    @Test
    fun `inbox accepts an event once per consumer role`() {
        val event = mapOf("consumer_role" to "discovery-v1", "event_id" to UUID.randomUUID(), "outcome" to "ACCEPTED")
        insert("inbox_events", event)
        assertRejected("inbox_events_pkey") { insert("inbox_events", event) }
        insert("inbox_events", event + ("consumer_role" to "research-v1"))
        assertRejected("inbox_events_reason") {
            insert("inbox_events", event + ("event_id" to UUID.randomUUID()) + ("outcome" to "IGNORED"))
        }
    }

    @Test
    fun `idempotency scope treats a missing channel as one scope`() {
        val request = mapOf(
            "id" to UUID.randomUUID(), "actor_id" to user(), "channel_id" to null, "operation" to "createChannel",
            "idempotency_key" to randomKey(), "request_hash" to stableHash("a"),
        )
        fun again(vararg changes: Pair<String, Any?>) =
            insert("idempotent_requests", request + ("id" to UUID.randomUUID()) + changes)
        insert("idempotent_requests", request)
        assertRejected("idempotent_requests_scope_key") { again() }
        again("channel_id" to channel())
        again("operation" to "startDiscoveryRun")
        again("actor_id" to user())
        val key = "idempotency_key" to randomKey()
        assertRejected("idempotent_requests_response") { again(key, "response_status" to 409, "response_body" to "{}") }
        assertRejected("idempotent_requests_response") { again(key, "response_status" to 201) }
        assertRejected("idempotent_requests_response") { again(key, "response_body" to "{}") }
    }

    @Test
    fun `approvals and audit log are append only`() {
        val (user, channel) = user() to channel()
        insert(
            "approvals",
            mapOf(
                "id" to UUID.randomUUID(), "channel_id" to channel, "kind" to "SCRIPT", "subject_id" to UUID.randomUUID(),
                "subject_version" to 1, "subject_hash" to stableHash("a"), "decision" to "APPROVE", "actor_id" to user,
                "trace_id" to "trace",
            ),
        )
        insert(
            "audit_log",
            mapOf(
                "id" to UUID.randomUUID(), "actor_id" to user, "channel_id" to channel, "action" to "CHANNEL_CREATED",
                "entity_type" to "CHANNEL", "entity_id" to channel, "trace_id" to "trace",
            ),
        )
        listOf("approvals", "audit_log").forEach { table ->
            val change = "UPDATE $table SET trace_id = 'changed' WHERE channel_id = ?"
            assertRejected("append-only table: $table") { jdbc.sql(change).param(channel).update() }
            val removal = "DELETE FROM $table WHERE channel_id = ?"
            assertRejected("append-only table: $table") { jdbc.sql(removal).param(channel).update() }
            assertRejected("append-only table: $table") { jdbc.sql("TRUNCATE $table").update() }
        }
    }

    @Test
    fun `recovery scans use partial indexes`() {
        val conditions = mapOf(
            "jobs_retry_due_idx" to "RETRY_WAIT",
            "jobs_lease_expiry_idx" to "RUNNING",
            "outbox_events_pending_idx" to "PENDING",
            "assets_pending_expiry_idx" to "PENDING",
            "assets_unpurged_idx" to "PENDING",
        )
        conditions.forEach { (index, status) ->
            val definition = jdbc.sql("SELECT indexdef FROM pg_indexes WHERE indexname = ?")
                .param(index).query(String::class.java).single()
            assertTrue("WHERE" in definition && "'$status'" in definition, definition)
        }
    }

    @Test
    fun `asset rows describe one possible file`() {
        val channel = channel()
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("assets", asset(channel) + changes) }

        rejected("assets_kind", "kind" to "TEXT")
        rejected("assets_media_type", "media_type" to "image/png")
        rejected("assets_media_type", "kind" to "AUDIO")
        rejected("assets_duration_required", "duration_ms" to null)
        rejected("assets_duration", "duration_ms" to 0)
        listOf(0L, 5L * 1024 * 1024 * 1024 + 1).forEach { rejected("assets_size", "size_bytes" to it) }
        listOf("A".repeat(64), "a".repeat(63)).forEach { rejected("assets_sha256_format", "sha256" to it) }
        rejected("assets_source_mode", "source_mode" to "PAID")
        rejected("assets_rights_status", "rights_status" to "OK")
        rejected("assets_mock_not_publishable", "source_mode" to "MOCK", "rights_status" to "CLEARED")
        rejected("assets_status", "status" to "DONE")
        rejected("assets_ready", "status" to "READY")
        rejected("assets_ready", "ready_at" to EPOCH)
        rejected("assets_purged", "temp_purged_at" to EPOCH)
        rejected("assets_expiry", "expires_at" to EPOCH)
        assertRejected("assets_channel_id_fkey") { insert("assets", asset(UUID.randomUUID())) }

        insert("assets", asset(channel) + mapOf("kind" to "IMAGE", "media_type" to "image/png", "duration_ms" to null))
        insert("assets", asset(channel) + mapOf("source_mode" to "MOCK", "rights_status" to "NOT_PUBLISHABLE"))
    }

    /** 다른 채널이나 다른 asset 의 위치를 가리키는 행은 만들 수 없다. */
    @Test
    fun `object keys belong to their own channel and asset`() {
        val channel = channel()
        val row = asset(channel)
        val id = row.getValue("id")
        val other = UUID.randomUUID()
        listOf(
            "channels/$other/assets/$id/original.mp4", "channels/$channel/assets/$other/original.mp4",
            "channels/$channel/assets/$id/original.MP4", "channels/$channel/assets/$id/original",
            "x/channels/$channel/assets/$id/original.mp4", "uploads/$channel/$id/$other",
        ).forEach { assertRejected("assets_object_key_format") { insert("assets", row + ("object_key" to it)) } }
        listOf(
            "uploads/$other/$id/$other", "uploads/$channel/$other/$other", "uploads/$channel/$id/x",
            "channels/$channel/assets/$id/original.mp4",
        ).forEach { assertRejected("assets_temp_key_format") { insert("assets", row + ("temp_key" to it)) } }
        insert("assets", row + ("temp_key" to "uploads/$channel/$id/$other"))
    }

    @Test
    fun `asset identity never changes and a finished asset stays finished`() {
        val channel = channel()
        val id = asset(channel).let { insert("assets", it); it.getValue("id") }
        fun update(change: String) = jdbc.sql("UPDATE assets SET $change WHERE id = ?").param(id).update()
        fun assertFrozen(change: String) = assertRejected("asset identity is immutable: $id") { update(change) }

        val identity = listOf(
            "id = gen_random_uuid()", "channel_id = '${channel()}'", "kind = 'AUDIO'", "media_type = 'audio/mp4'",
            "object_key = object_key || 'x'", "sha256 = repeat('b', 64)", "size_bytes = 2", "source_mode = 'LOCAL'",
        )
        identity.forEach(::assertFrozen)
        fun tempKey() = "temp_key = 'uploads/$channel/$id/${UUID.randomUUID()}'"
        repeat(2) { assertEquals(1, update(tempKey())) }
        assertEquals(1, update("status = 'READY', ready_at = now()"))

        (identity + tempKey() + "status = 'PENDING', ready_at = NULL" + "status = 'EXPIRED', ready_at = NULL").forEach(::assertFrozen)
        assertEquals(1, update("temp_purged_at = now(), rights_status = 'CLEARED'"))
    }

    /** 의도한 제약이 거절했는지 이름으로 확인한다. */
    private fun assertRejected(constraint: String, change: () -> Any?) {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
    }

    private fun insert(table: String, row: Map<String, Any?>) {
        val values = row.values.joinToString { if (it is Json) "CAST(? AS jsonb)" else "?" }
        jdbc.sql("INSERT INTO $table (${row.keys.joinToString()}) VALUES ($values)")
            .params(row.values.map { if (it is Json) it.text else it }).update()
    }

    private fun userRow() = TestUser.random().let {
        mapOf("id" to it.id, "login_id" to it.loginId, "password_hash" to "{bcrypt}\$2a\$10\$" + "a".repeat(53))
    }

    private fun user(): UUID = userRow().let { insert("users", it); it["id"] as UUID }

    private fun channel(slug: String = randomSlug()): UUID = UUID.randomUUID().also {
        insert("channels", mapOf("id" to it, "slug" to slug, "locale" to "ko-KR", "zone_id" to "Asia/Seoul"))
    }

    private fun job(channel: UUID, id: UUID = UUID.randomUUID()) = mapOf(
        "id" to id, "channel_id" to channel, "subject_type" to "CHANNEL", "subject_id" to channel,
        "subject_version" to 0, "type" to "DISCOVERY_RUN", "parameter_hash" to stableHash(id.toString()),
        "status" to "READY", "trace_id" to "trace",
    )

    private fun insertJob(channel: UUID): UUID = UUID.randomUUID().also { insert("jobs", job(channel, it)) }

    private fun asset(channel: UUID, id: UUID = UUID.randomUUID()): Map<String, Any?> = mapOf(
        "id" to id, "channel_id" to channel, "kind" to "VIDEO", "media_type" to "video/mp4",
        "object_key" to "channels/$channel/assets/$id/original.mp4", "sha256" to "a".repeat(64), "size_bytes" to 1L,
        "duration_ms" to 1000, "source_mode" to "MANUAL_IMPORT", "rights_status" to "REVIEW_REQUIRED",
        "status" to "PENDING", "expires_at" to OffsetDateTime.now().plusDays(1),
    )

    private fun attempt(channel: UUID, job: UUID) = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "job_id" to job, "attempt_no" to 1,
        "dispatch_generation" to 1, "worker_id" to "worker-1", "trace_id" to "trace",
    )

    private fun outbox(channel: UUID, job: UUID?, generation: Int? = job?.let { 1 }): Map<String, Any?> {
        val id = UUID.randomUUID()
        val envelope = mapOf(
            "eventId" to id, "eventType" to "DISCOVERY_RUN_REQUESTED", "channelId" to channel, "jobId" to job,
            "dispatchGeneration" to generation,
        )
        return mapOf(
            "event_id" to id, "channel_id" to channel, "topic_suffix" to "job.discovery.v1",
            "partition_key" to id.toString(), "event_type" to "DISCOVERY_RUN_REQUESTED", "job_id" to job,
            "dispatch_generation" to generation, "envelope" to Json(Contracts.json.writeValueAsString(envelope)),
        )
    }

    private companion object {
        val EPOCH: OffsetDateTime = Instant.EPOCH.atOffset(ZoneOffset.UTC)
    }
}

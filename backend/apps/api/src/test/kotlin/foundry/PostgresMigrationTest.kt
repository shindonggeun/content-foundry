package foundry

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.hash.sha256Hex
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestUser
import foundry.support.approvedSettings
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.randomKey
import foundry.support.randomSlug
import foundry.support.readTopicManifest
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** P0-02 와 V2, V3, V5, V8, V10, V11, V12, V14, V19, V20, V21, V33, V34, V35, V36, V37, V41, V42, V43, V44: 빈 PostgreSQL 에 migration 을 적용하고, 앱을 거치지 않아도 DB 가 잘못된 행을 거절한다. */
@PostgresApiTest
class PostgresMigrationTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val flyway: Flyway,
    transactions: PlatformTransactionManager,
) {
    private class Json(val text: String)

    private val transaction = TransactionTemplate(transactions)

    @Test
    fun `migrations apply once to an empty database`() {
        val info = flyway.info()
        // 번호를 적지 않는다. migration 을 더할 때마다 고치지 않게 한다
        assertEquals(emptyList<String>(), info.all().filterNot { it.state.isApplied }.map { it.script })
        assertEquals(info.all().maxOf { it.version }, info.current().version)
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
    fun `channel names are checked`() {
        fun named(name: String) = insert(
            "channels",
            mapOf("id" to UUID.randomUUID(), "slug" to randomSlug(), "name" to name, "locale" to "ko-KR", "zone_id" to "Asia/Seoul"),
        )
        listOf("", " ", "\t\n", "\u3000").forEach { assertRejected("channels_name_not_blank") { named(it) } }
        assertRejected("value too long for type character varying(100)") { named("가".repeat(101)) }
        // 길이는 글자로 세고, 다른 채널과 같은 이름도 받는다
        repeat(2) { named("\uD83C\uDFAC".repeat(100)) }
        // INSERT 의 NULL 은 트리거가 채우고 CHECK 는 NULL 을 막지 않는다
        val channel = channel()
        assertRejected("null value in column \"name\"") {
            jdbc.sql("UPDATE channels SET name = NULL WHERE id = ?").param(channel).update()
        }
    }

    /** 이름을 모르는 이전 앱과 새 schema 가 함께 도는 동안에도 채널이 만들어지고 이름이 있어야 한다. */
    @Test
    fun `channels written by the previous version are named after their slug`() = inSchema { schema, migrate ->
        migrate("20")
        // channel() 은 name 을 적지 않아 이전 앱의 INSERT 와 같다
        using(schema) { channel() }
        migrate("21")
        assertEquals(1, jdbc.count("$schema.channels WHERE name = slug"))
        using(schema) { channel() }
        assertEquals(2, jdbc.count("$schema.channels WHERE name = slug"))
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
    fun `two step login and throttle rows are checked`() {
        val user = user()
        val mfa = mapOf("user_id" to user, "key_id" to "0123456789abcdef", "secret_ciphertext" to ByteArray(48))
        assertRejected("user_mfa_key_id_format") { insert("user_mfa", mfa + ("key_id" to "KEY")) }
        assertRejected("user_mfa_secret_length") { insert("user_mfa", mfa + ("secret_ciphertext" to ByteArray(20))) }
        assertRejected("user_mfa_step") { insert("user_mfa", mfa + ("last_used_step" to -1)) }
        val code = mapOf("user_id" to user, "code_hash" to stableHash("a"))
        assertRejected("mfa_recovery_codes_user_id_fkey") { insert("mfa_recovery_codes", code) }
        insert("user_mfa", mfa)
        assertRejected("mfa_recovery_codes_hash_format") { insert("mfa_recovery_codes", code + ("code_hash" to "plain")) }
        insert("mfa_recovery_codes", code)

        val key = stableHash(user.toString())
        val attempts = mapOf("scope" to "MFA", "key_hash" to key, "failures" to 1, "blocked_until" to OffsetDateTime.now())
        fun throttle(vararg changes: Pair<String, Any>) = insert("auth_throttles", attempts + changes)
        assertRejected("auth_throttles_scope") { throttle("scope" to "OTHER") }
        assertRejected("auth_throttles_key_format") { throttle("key_hash" to "plain") }
        assertRejected("auth_throttles_failures") { throttle("failures" to -1) }
        throttle()
        assertRejected("auth_throttles_pkey") { throttle() }
    }

    @Test
    fun `production settings keep to their limits`() {
        val channel = channel()
        val settings = mapOf("channel_id" to channel, "version" to 2)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("${PRODUCTION_SETTINGS}_$constraint") { insert(PRODUCTION_SETTINGS, settings + changes) }
        rejected("version", "version" to 0)
        // 채널을 넣을 때 version 1 이 함께 생긴다
        rejected("pkey", "version" to 1)
        rejected("voice_format", "voice_id" to "Fake")
        rejected("preset_format", "caption_preset_id" to "a--b")
        rejected("duration", "target_duration_seconds" to 29)
        rejected("duration", "target_duration_seconds" to 61)
        rejected("scene_count", "target_scene_count" to 1, "target_duration_seconds" to 30)
        rejected("scene_count", "target_scene_count" to 21, "target_duration_seconds" to 60)
        rejected("scene_length", "target_scene_count" to 2)
        rejected("scene_length", "target_scene_count" to 16)
        rejected("daily_count", "daily_topic_count" to 0)
        rejected("daily_count", "daily_topic_count" to 4)
        rejected("voice_source", "voice_source" to "NARRATION")
        listOf("discovery_time", "default_publish_time").forEach { rejected("minutes", it to LocalTime.of(7, 0, 1)) }
        val (image, video) = "IMAGE_CENTRIC" to "AI_VIDEO_INCLUDED"
        listOf(emptyArray(), arrayOf("MANUAL"), arrayOf(image, null), arrayOf(image, image), arrayOf(image, video, image))
            .forEach { rejected("modes", "production_mode_priority" to it) }
        // Java 값으로는 넣을 수 없는 것들. 24:00 은 다른 시각으로 읽히고, 첫 자리가 1 이 아닌 배열은 중복 비교를 빠져나간다
        listOf(
            Triple("minutes", "discovery_time", "24:00"),
            Triple("minutes", "default_publish_time", "24:00"),
            Triple("modes", "production_mode_priority", "[0:1]={$image,$image}"),
        ).forEach { (constraint, column, value) ->
            assertRejected("${PRODUCTION_SETTINGS}_$constraint") {
                jdbc.sql("INSERT INTO $PRODUCTION_SETTINGS (channel_id, version, $column) VALUES (?, 2, '$value')")
                    .param(channel).update()
            }
        }

        insert(PRODUCTION_SETTINGS, settings + ("production_mode_priority" to arrayOf(video, image)))
        listOf("UPDATE $PRODUCTION_SETTINGS SET voice_id = 'a'", "DELETE FROM $PRODUCTION_SETTINGS").forEach {
            assertRejected("append-only table") { jdbc.sql("$it WHERE channel_id = ?").param(channel).update() }
        }
        assertRejected("append-only table") { jdbc.sql("TRUNCATE $PRODUCTION_SETTINGS").update() }
    }

    /** V8 과 V14 를 적용하기 전에 만든 채널도 기본값을 갖는다. */
    @Test
    fun `existing channels receive the default settings and templates`() = inSchema { schema, migrate ->
        // 물음표를 붙이면 그 번호의 파일이 없어도 그 앞까지 적용한다
        migrate("7?")
        // 뒤에 더해진 컬럼이 아직 없는 schema 라 channel() 을 쓰지 않는다
        val channel = UUID.randomUUID()
        jdbc.sql("INSERT INTO $schema.channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(channel, randomSlug()).update()
        migrate("8")
        val versions = jdbc.sql("SELECT version FROM $schema.$PRODUCTION_SETTINGS WHERE channel_id = ? AND created_by IS NULL")
            .param(channel).query(Int::class.java).list()
        assertEquals(listOf(1), versions)

        migrate("14")
        fun templates(schema: String, channel: UUID) = jdbc
            .sql(
                """
                SELECT name || chr(10) || body FROM $schema.prompt_templates t
                JOIN $schema.prompt_template_versions v ON v.channel_id = t.channel_id AND v.template_id = t.id
                WHERE t.channel_id = ? AND t.created_by IS NULL AND v.created_by IS NULL AND v.version = 1
                ORDER BY t.created_at DESC
                """,
            ).param(channel).query(String::class.java).list()
        val backfilled = templates(schema, channel)
        assertEquals(5, backfilled.size)
        assertEquals(templates("public", channel()), backfilled, "새 채널과 같은 순서다")
    }

    @Test
    fun `prompt templates and writing styles are checked`() {
        val (channel, other) = List(2) { channel() }
        val template = templateRow(channel).also { insert("prompt_templates", it) }
        val version = versionRow(template)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("prompt_template_versions_$constraint") { insert("prompt_template_versions", version + changes) }
        rejected("template_fk", "channel_id" to other)
        rejected("version", "version" to 0)
        rejected("not_blank", "name" to " ")
        rejected("not_blank", "body" to " \n")
        insert("prompt_template_versions", version)
        rejected("pkey", "body" to "다른 본문")

        val style = mapOf(
            "channel_id" to channel, "version" to 1, "tone" to "말투", "audience" to "시청자", "avoid" to arrayOf("a"),
            "created_by" to user(),
        )
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("channel_writing_styles_$constraint") { insert("channel_writing_styles", style + changes) }
        refused("version", "version" to 0)
        refused("not_blank", "tone" to " ")
        refused("not_blank", "audience" to "")
        refused("avoid", "avoid" to Array(21) { "$it" })
        refused("avoid", "avoid" to arrayOf("a", null))
        refused("avoid", "avoid" to arrayOf(arrayOf("a"), arrayOf("b")))
        insert("channel_writing_styles", style + ("avoid" to emptyArray<String>()))
        refused("pkey")
    }

    /** 메시지가 가리키는 버전은 나중에 고치거나 지울 수 없다. 템플릿은 보관만 할 수 있다. */
    @Test
    fun `template versions and writing styles are append only`() {
        val channel = channel()
        val template = templateRow(channel).also { insert("prompt_templates", it) }
        insert("prompt_template_versions", versionRow(template))
        val style = mapOf(
            "channel_id" to channel, "version" to 1, "tone" to "말투", "audience" to "시청자", "avoid" to emptyArray<String>(),
            "created_by" to user(),
        )
        insert("channel_writing_styles", style)
        fun change(sql: String) = jdbc.sql("$sql WHERE channel_id = ?").param(channel).update()
        assertEquals(6, change("UPDATE prompt_templates SET archived_at = now()"))
        listOf("UPDATE prompt_templates SET created_at = now()", "DELETE FROM prompt_templates").forEach {
            assertRejected("append-only table: prompt_templates") { change(it) }
        }
        mapOf("prompt_template_versions" to "body", "channel_writing_styles" to "tone").forEach { (table, column) ->
            assertRejected("append-only table: $table") { change("UPDATE $table SET $column = '고침'") }
            assertRejected("append-only table: $table") { change("DELETE FROM $table") }
        }
        listOf("prompt_templates", "prompt_template_versions", "channel_writing_styles").forEach {
            // 가리키는 테이블이 있으면 CASCADE 없이는 다른 오류가 먼저 난다
            assertRejected("append-only table: ") { jdbc.sql("TRUNCATE $it CASCADE").update() }
        }
    }

    @Test
    fun `only questions point at a template version of their channel`() {
        val (channel, other) = List(2) { channel() }
        val (mine, foreign) = listOf(channel, other).map { owner ->
            val template = templateRow(owner).also { insert("prompt_templates", it) }
            insert("prompt_template_versions", versionRow(template))
            mapOf("template_id" to template["id"], "template_version" to 1)
        }
        val (question, answer) = turnRows(conversationRow(channel).also { insert("conversations", it) })
        fun refused(constraint: String, row: Map<String, Any?>) =
            assertRejected("conversation_messages_$constraint") { insert("conversation_messages", row) }
        refused("template_fk", question + foreign)
        refused("template_fk", question + mine + ("template_version" to 2))
        refused("template", question + mine + ("template_version" to null))
        refused("template", question + mine + ("template_id" to null))
        refused("template", answer + mine)
        insert("conversation_messages", question + mine)
        assertRejected("append-only table: conversation_messages") {
            jdbc.sql("UPDATE conversation_messages SET template_id = NULL, template_version = NULL WHERE id = ?")
                .param(question["id"]).update()
        }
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
    fun `provider connection state agrees with consent and revocation`() {
        // 행이 하나뿐이라 다른 테스트가 남긴 것부터 지운다
        jdbc.sql("DELETE FROM provider_connections").update()
        val connection = mapOf(
            "provider" to "CHATGPT", "connection_id" to UUID.randomUUID(), "status" to "CONNECTED", "connected_by" to user(),
        )
        val consent = "scheduled_use_consented_at" to OffsetDateTime.now()
        val revocation = "remote_revocation" to "CONFIRMED"
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("provider_connections", connection + changes) }
        rejected("provider_connections_provider", "provider" to "OTHER")
        rejected("provider_connections_status", "status" to "UNKNOWN")
        rejected("provider_connections_remote_revocation", "status" to "DISCONNECTED", "remote_revocation" to "MAYBE")
        rejected("provider_connections_disconnected", "status" to "DISCONNECTED")
        rejected("provider_connections_disconnected", revocation)
        rejected("provider_connections_disconnected", "status" to "RELOGIN_REQUIRED", revocation)
        rejected("provider_connections_consent", "status" to "RELOGIN_REQUIRED", consent)
        rejected("provider_connections_consent", "status" to "DISCONNECTED", revocation, consent)
        rejected("provider_connections_connected_by_fkey", "connected_by" to UUID.randomUUID())
        insert("provider_connections", connection + consent)
        rejected("provider_connections_pkey", "connection_id" to UUID.randomUUID())
        jdbc.sql("DELETE FROM provider_connections").update()
    }

    @Test
    fun `conversations and messages are checked`() {
        val (channel, other) = List(2) { channel() }
        val conversation = conversationRow(channel)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("conversations", conversation + changes) }
        rejected("conversations_content_fk", "content_id" to content(other))
        rejected("conversations_title_not_blank", "title" to " ")
        rejected("conversations_message_count", "message_count" to 2)
        insert("conversations", conversation)

        val (question, answer) = turnRows(conversation)
        val ended = answer + mapOf("id" to UUID.randomUUID(), "alive_until" to null, "finished_at" to OffsetDateTime.now())
        fun refused(constraint: String, row: Map<String, Any?>, vararg changes: Pair<String, Any?>) =
            assertRejected("conversation_messages_$constraint") { insert("conversation_messages", row + changes) }
        refused("conversation_fk", question, "channel_id" to other)
        refused("role", question, "role" to "SYSTEM")
        refused("seq", question, "seq" to 0)
        refused("user", question, "body" to " ")
        refused("user", question, "body" to "가".repeat(10_001))
        refused("user", question, "provider" to "FAKE")
        refused("answer", answer, "provider" to "OTHER")
        refused("answer", answer, "model" to null)
        refused("answer", answer, "alive_until" to null)
        refused("answer", answer, "reason" to "RESPONSE_LOST")
        refused("answer", ended, "state" to "STREAMING")
        refused("answer", ended, "state" to "COMPLETED", "body" to " ")
        refused("answer", ended, "state" to "STOPPED")
        refused("answer", ended, "state" to "INTERRUPTED")
        refused("answer", ended, "state" to "FAILED", "reason" to "NOT_SENT", "body" to "부분")
        refused("answer", ended, "state" to "COMPLETED", "body" to "가".repeat(100_001))

        insert("conversation_messages", question)
        insert("conversation_messages", answer)
        refused("conversation_seq_key", ended, "state" to "COMPLETED", "body" to "답")
        refused("streaming_key", answer, "id" to UUID.randomUUID(), "seq" to 4)
    }

    /** 공급사에 보낸 질문과 끝난 답변은 나중에 고칠 수 없다. */
    @Test
    fun `questions and ended answers never change`() {
        val conversation = conversationRow(channel()).also { insert("conversations", it) }
        val (question, answer) = turnRows(conversation)
        listOf(question, answer).forEach { insert("conversation_messages", it) }
        val fixed = "append-only table: conversation_messages"
        fun update(set: String, id: Any?) =
            jdbc.sql("UPDATE conversation_messages SET $set WHERE id = ?").param(id).update()

        assertRejected(fixed) { update("body = '고침'", question["id"]) }
        listOf("model = 'other'", "seq = 3", "omitted_messages = 1").forEach { assertRejected(fixed) { update(it, answer["id"]) } }
        assertEquals(1, update("body = '받는 중'", answer["id"]))
        val finish = "state = 'COMPLETED', body = '답', alive_until = NULL, finished_at = clock_timestamp()"
        assertEquals(1, update(finish, answer["id"]))
        assertRejected(fixed) { update("body = '고침'", answer["id"]) }
        assertRejected(fixed) { jdbc.sql("DELETE FROM conversation_messages WHERE id = ?").param(answer["id"]).update() }
        // web_* 가 가리키므로 CASCADE 가 없으면 트리거보다 먼저 FK 에 걸린다
        assertRejected(fixed) { jdbc.sql("TRUNCATE conversation_messages CASCADE").update() }
    }

    @Test
    fun `approvals and audit log are append only`() {
        val (user, channel) = user() to channel()
        insert("approvals", approvalRow(channel, revision(channel, content(channel)), user))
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
            // 작업이 approvals 를 가리켜 CASCADE 없이는 다른 오류가 먼저 난다
            assertRejected("append-only table: $table") { jdbc.sql("TRUNCATE $table CASCADE").update() }
        }
    }

    @Test
    fun `script approvals belong to one revision and are numbered`() {
        val (channel, other) = List(2) { channel() }
        val (revision, foreign) = listOf(channel, other).map { revision(it, content(it)) }
        val approval = approvalRow(channel, revision, user())
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("approvals_$constraint") { insert("approvals", approval + changes) }
        rejected("subject", "revision_id" to null)
        rejected("subject", "subject_id" to UUID.randomUUID())
        rejected("revision_fk", "subject_id" to foreign, "revision_id" to foreign)
        rejected("revision_fk", "subject_version" to 2)
        rejected("decision_no", "decision_no" to 0)
        insert("approvals", approval)
        rejected("subject_decision_no_key", "id" to UUID.randomUUID(), "decision" to "REJECT")
        insert("approvals", approval + ("id" to UUID.randomUUID()) + ("decision_no" to 2) + ("decision" to "REJECT"))
    }

    @Test
    fun `revision jobs name their revision and its approval`() {
        val (channel, other) = List(2) { channel() }
        val (revision, sibling) = List(2) { revision(channel, content(channel)) }
        val foreign = revision(other, content(other))
        val user = user()
        fun approval(channel: UUID, revision: UUID): UUID =
            approvalRow(channel, revision, user).let { insert("approvals", it); it["id"] as UUID }
        val approval = approval(channel, revision)
        val job = job(channel) + mapOf(
            "subject_type" to "REVISION", "subject_id" to revision, "subject_version" to 1, "revision_id" to revision,
            "script_approval_id" to approval,
        )
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("jobs_$constraint") { insert("jobs", job + changes) }
        rejected("subject", "revision_id" to null)
        rejected("subject", "script_approval_id" to null)
        rejected("subject", "subject_id" to sibling)
        rejected("subject", "revision_id" to null, "script_approval_id" to null)
        rejected("subject", "subject_type" to "CHANNEL", "subject_id" to channel)
        rejected("subject", "subject_type" to "CHANNEL", "subject_id" to channel, "revision_id" to null)
        rejected("subject", "subject_type" to "CHANNEL", "subject_id" to channel, "script_approval_id" to null)
        rejected("subject", "topic_id" to topic(channel))
        rejected("revision_fk", "subject_version" to 2)
        rejected("revision_fk", "subject_id" to foreign, "revision_id" to foreign)
        rejected("script_approval_fk", "script_approval_id" to UUID.randomUUID())
        rejected("script_approval_fk", "script_approval_id" to approval(channel, sibling))
        rejected("script_approval_fk", "script_approval_id" to approval(other, foreign))
        insert("jobs", job)
    }

    @Test
    fun `topic jobs name their topic and nothing else`() {
        val (channel, other) = List(2) { channel() }
        val (topic, sibling) = List(2) { topic(channel) }
        val foreign = topic(other)
        val revision = revision(channel, content(channel))
        val approval = approvalRow(channel, revision, user()).also { insert("approvals", it) }["id"]
        val job = topicJob(channel, topic)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("jobs_$constraint") { insert("jobs", job + changes) }
        rejected("subject", "topic_id" to null)
        rejected("subject", "subject_id" to sibling)
        rejected("subject", "subject_id" to channel)
        rejected("subject", "subject_type" to "CHANNEL")
        rejected("subject", "subject_type" to "CHANNEL", "subject_id" to channel)
        rejected("subject", "revision_id" to revision)
        rejected("subject", "script_approval_id" to approval)
        rejected("subject", "revision_id" to revision, "script_approval_id" to approval)
        // 조사 작업은 주제만 대상으로 한다
        rejected("subject", "subject_type" to "CHANNEL", "subject_id" to channel, "topic_id" to null)
        rejected("topic_fk", "subject_id" to foreign, "topic_id" to foreign)
        rejected("topic_fk", "subject_id" to channel, "topic_id" to channel)
        rejected("subject_version", "subject_version" to -1)
        // 봉인한 회차가 없어도 되고, 접수할 때의 회차를 적는다
        insert("jobs", job)
        insert("jobs", topicJob(channel, sibling) + ("subject_version" to 3))
    }

    /** 사람을 기다리는 작업도 끝나지 않은 것이다. 다시 열 때도 같은 제약이 막는다. */
    @Test
    fun `a topic has one unfinished research job`() {
        val channel = channel()
        val topic = topic(channel)
        fun add(status: String, vararg changes: Pair<String, Any?>): UUID =
            (topicJob(channel, topic) + ("status" to status) + changes).let { insert("jobs", it); it["id"] as UUID }
        val ended = listOf("SUCCEEDED", "FAILED", "CANCELLED").map { add(it) }
        val open = add("READY")
        val lease = mapOf("lease_token" to UUID.randomUUID(), "worker_id" to "worker-1", "lease_until" to EPOCH)
        val unfinished = JobStatus.entries.map { it.name } - listOf("SUCCEEDED", "FAILED", "CANCELLED")
        unfinished.forEach { status ->
            val leased = if (status == "RUNNING") lease.toList().toTypedArray() else emptyArray()
            jdbc.sql("UPDATE jobs SET status = 'FAILED' WHERE id = ?").param(open).update()
            val waiting = add(status, *leased)
            assertRejected("jobs_open_topic_research_key") { add("READY") }
            assertRejected("jobs_open_topic_research_key") {
                jdbc.sql("UPDATE jobs SET status = 'READY' WHERE id = ?").param(ended[1]).update()
            }
            jdbc.sql("DELETE FROM jobs WHERE id = ?").param(waiting).update()
        }
        add("READY")
        // 다른 주제와 다른 종류는 막지 않는다
        insert("jobs", topicJob(channel, topic(channel)))
        add("READY", "type" to "OTHER_TOPIC_JOB")
    }

    /** V41 은 jobs 의 CHECK 를 바꾼다. 있던 작업이 맞아야 하고, topic_id 를 모르는 이전 앱도 새 schema 에서 작업을 만든다. */
    @Test
    fun `jobs written by the previous version still fit after V41`() = inSchema { schema, migrate ->
        migrate("40")
        fun writePrevious() = using(schema) {
            val channel = channel()
            insertJob(channel)
            val revision = revision(channel, content(channel))
            val approval = approvalRow(channel, revision, user()).also { insert("approvals", it) }
            insert(
                "jobs",
                job(channel) + mapOf(
                    "subject_type" to "REVISION", "subject_id" to revision, "subject_version" to 1, "revision_id" to revision,
                    "script_approval_id" to approval["id"],
                ),
            )
        }
        writePrevious()
        migrate("41")
        writePrevious()
        assertEquals(
            listOf(2, 2), listOf("CHANNEL", "REVISION").map { jdbc.count("$schema.jobs WHERE topic_id IS NULL AND subject_type = ?", it) },
        )
    }

    /** 작업의 종류와 주제, 회차가 실행과 같은지는 DB 가 보지 않는다. 접수가 작업에서 옮겨 적는다. */
    @Test
    fun `research runs keep to their channel, conversation and revision`() {
        val run = Research()
        val other = Research()
        run.rejected("pkey", "id" to run.insert())
        run.rejected("job_fk", "id" to UUID.randomUUID())
        run.rejected("job_fk", "id" to other.job())
        run.rejected("topic_fk", "topic_id" to other.topic)
        run.rejected("requested_by_fkey", "requested_by" to UUID.randomUUID())
        run.rejected("base", "base_research_revision" to -1)
        run.rejected("started_by", "started_by" to "SYSTEM")
        listOf("requested_by", "started_by", "stage", "base_research_revision").forEach {
            assertRejected("null value in column \"$it\"") { insert("research_runs", run.row() + (it to null)) }
        }

        run.rejected("conversation_fk", "conversation_id" to other.conversation)
        // 대화가 비면 메시지의 FK 는 보지 않는다
        val sibling = Research(run.channel)
        val columns = mapOf("open_message" to run.waiting(), "claims_message" to emptyMap(), "draft_message" to emptyMap())
        columns.forEach { (name, waiting) ->
            val told = arrayOf("conversation_id" to run.conversation, *waiting.toList().toTypedArray())
            run.rejected("messages", *told, "conversation_id" to null, "${name}_id" to run.answer)
            run.rejected("${name}_fk", *told, "${name}_id" to UUID.randomUUID())
            run.rejected("${name}_fk", *told, "${name}_id" to sibling.answer)
            run.rejected("${name}_fk", *told, "${name}_id" to other.answer)
        }
        run.insert("conversation_id" to run.conversation)
        run.rejected("conversation_key", "conversation_id" to run.conversation)

        // 회차 1 은 다른 주제에만 있다
        sibling.save()
        run.rejected("revision_fk", "research_revision" to 1)
        run.rejected("revision", "research_revision" to 0)
        run.rejected("revision", "research_revision" to 2)
        run.rejected("revision", "base_research_revision" to 1, "research_revision" to 1)
    }

    /** CHECK 는 결과가 NULL 이면 통과시킨다. 빈 값마다 새지 않는지 본다. */
    @Test
    fun `research run states agree`() {
        val run = Research()
        run.save()
        listOf("", "C", "collect", "검색 중").forEach { run.rejected("format", "stage" to it) }
        run.rejected("format", *run.held("https://news.example"))
        run.rejected("rewrites", "rewrite_count" to -1)
        run.rejected("rewrites", "rewrite_count" to 3)

        val told = "conversation_id" to run.conversation
        run.rejected("open", told, "open_message_id" to run.answer)
        run.rejected("open", told, "open_generation" to 1)
        run.rejected("open", told, "open_message_id" to run.answer, "open_generation" to 0)

        run.rejected("outcome", "outcome" to "FAILED", "ended_at" to EPOCH)
        run.rejected("ended", "ended_at" to EPOCH)
        run.rejected("ended", "hold_reason" to "TOPIC_CLOSED")
        run.rejected("ended", "held_claims" to HELD_CLAIMS)
        run.rejected("ended", *run.held("TOPIC_CLOSED"), "ended_at" to null)
        run.rejected("ended", *run.held("TOPIC_CLOSED"), "hold_reason" to null)
        run.rejected("ended", *run.held("TOPIC_CLOSED"), told, *run.waiting().toList().toTypedArray())
        run.rejected("ended", *run.completed(), "ended_at" to null)
        run.rejected("ended", *run.completed(), "hold_reason" to "TOPIC_CLOSED")
        run.rejected("ended", *run.completed(), "held_claims" to HELD_CLAIMS)

        // 마친 단계와 완료는 언제나 함께 있다
        run.rejected("completed", "stage" to "DONE")
        run.rejected("completed", *run.held("TOPIC_CLOSED"), "stage" to "DONE")
        run.rejected("completed", *run.completed(), "stage" to "DRAFT")
        listOf("claims_message_id", "research_revision", "draft_message_id").forEach {
            run.rejected("completed", *run.completed(), it to null)
        }

        run.rejected("held_claims", *run.held("UNSUPPORTED_CLAIMS"))
        listOf("null", "{}", "[]", "\"주장\"", (0..100).joinToString(",", "[", "]")).forEach {
            run.rejected("held_claims", *run.held("UNSUPPORTED_CLAIMS"), "held_claims" to Json(it))
            run.rejected("held_claims", *run.held("RESEARCH_CHANGED"), "held_claims" to Json(it))
        }
        listOf(run.held("UNSUPPORTED_CLAIMS", HELD_CLAIMS), run.held("RESEARCH_CHANGED"), run.completed()).forEach { run.insert(*it) }
        // 회차 하나는 실행 하나가 저장한다
        run.rejected("revision_key", "research_revision" to 1)
    }

    /** 끝난 실행은 고칠 수 없으므로 읽지 못하는 항목은 넣을 때 막는다. */
    @Test
    fun `held claims keep a readable shape`() {
        val run = Research()
        fun claims(vararg changes: Pair<String, String?>): Json {
            val fields = mapOf("claim" to "0", "evidence" to "1", "reason" to "\"QUOTE_NOT_FOUND\"", "statement" to "\"주장\"") + changes
            return Json(fields.filterValues { it != null }.entries.joinToString(",", "[{", "}]") { (name, value) -> "\"$name\":$value" })
        }
        val wrong = listOf("claim", "evidence", "reason", "statement").flatMap { listOf(claims(it to null), claims(it to "[null]")) } +
            listOf("claim", "reason", "statement").map { claims(it to "null") } +
            listOf("claim", "evidence").flatMap { name -> listOf("-1", "0.5", "2147483648", "\"0\"").map { claims(name to it) } } +
            listOf("\"\"", "\"검색 중\"", "1").map { claims("reason" to it) } +
            listOf(Json("[1]"), Json("[${HELD_CLAIMS.text}]"), Json(HELD_CLAIMS.text.dropLast(1) + ",{}]")) +
            claims("statement" to "\"${"가".repeat(20_000)}\"")
        wrong.forEach { run.rejected("held_claims_shape", *run.held("UNSUPPORTED_CLAIMS", it)) }
        listOf(claims("evidence" to "null"), claims("statement" to "\"${"가".repeat(2000)}\"", "later" to "{}"))
            .forEach { run.insert(*run.held("UNSUPPORTED_CLAIMS", it)) }
    }

    /** 요청을 보내고 받고, 한 번 다시 쓰고, 회차를 저장하고, 초안까지 마친다. 끝난 뒤에는 아무것도 바뀌지 않는다. */
    @Test
    fun `a research run moves forward and is fixed once it ended`() {
        val run = Research()
        val id = run.insert()
        val fixed = "append-only table: research_runs"
        fun update(set: String, vararg values: Any?) =
            jdbc.sql("UPDATE research_runs SET $set WHERE id = ?").params(listOf(*values, id)).update()
        val other = Research(run.channel)
        listOf(
            "id" to other.job(), "topic_id" to other.topic, "base_research_revision" to 1, "started_by" to "SCHEDULE",
            "requested_by" to user(), "created_at" to EPOCH,
        ).forEach { (column, value) -> assertRejected(fixed) { update("$column = ?", value) } }
        assertRejected(fixed) { update("channel_id = ?", Research().channel) }

        val answer = run.answer
        val send = "open_message_id = ?, open_generation = ?"
        assertEquals(1, update("conversation_id = ?, $send", run.conversation, answer, 1))
        val received = "claims_message_id = open_message_id, open_message_id = NULL, open_generation = NULL"
        assertEquals(1, update("stage = 'VERIFY', $received"))
        assertEquals(1, update("stage = 'REWRITE', rewrite_count = 1"))
        assertEquals(1, update(send, answer, 2))
        assertEquals(1, update("stage = 'VERIFY', $received"))
        run.save()
        assertEquals(1, update("stage = 'DRAFT', research_revision = 1"))
        assertEquals(1, update("stage = 'DONE', draft_message_id = ?, outcome = 'COMPLETED', ended_at = now()", answer))

        listOf("updated_at = now()", "stage = 'DRAFT', outcome = NULL, ended_at = NULL", "stage = stage")
            .forEach { assertRejected(fixed) { update(it) } }
        fun delete(run: UUID) = jdbc.sql("DELETE FROM research_runs WHERE id = ?").param(run).update()
        assertRejected(fixed) { delete(id) }
        assertRejected(fixed) { jdbc.sql("TRUNCATE research_runs").update() }
        assertEquals(1, delete(other.insert()))
    }

    /** V42 는 새 테이블만 더한다. 이전 앱은 실행 행 없이 조사 작업을 만들고, 대화와 회차도 그대로 쓴다. */
    @Test
    fun `rows written by the previous version still fit after V42`() = inSchema { schema, migrate ->
        migrate("41")
        fun writePrevious() = using(schema) {
            val channel = channel()
            val topic = topic(channel)
            insertJob(channel)
            insert("jobs", topicJob(channel, topic))
            insertResearch(channel, topic, 1, UUID.randomUUID())
            val (question, answer) = turnRows(conversationRow(channel).also { insert("conversations", it) })
            listOf(question, answer).forEach { insert("conversation_messages", it) }
        }
        writePrevious()
        migrate("42")
        writePrevious()
        val tables = listOf("jobs WHERE type = 'TOPIC_RESEARCH'", "claim_pack_seals", "conversations", "research_runs")
        assertEquals(listOf(2, 2, 2, 0), tables.map { jdbc.count("$schema.$it") })
    }

    /** V44 는 새 테이블만 더한다. 이전 앱은 영상의 권리를 기록하지 않고, 음원의 기록과 파일의 상태는 그대로 쓴다. */
    @Test
    fun `rows written by the previous version still fit after V44`() = inSchema { schema, migrate ->
        migrate("42")
        fun writePrevious() = using(schema) {
            val channel = channel()
            sceneAsset(channel)
            val row = trackRow(channel).also { insert("audio_tracks", it) }
            insert("audio_track_rights", rightsRow(channel, row["id"] as UUID))
            jdbc.sql("UPDATE assets SET rights_status = 'CLEARED' WHERE id = ?").param(row["asset_id"]).update()
        }
        writePrevious()
        migrate("44")
        writePrevious()
        val tables = listOf(
            "audio_track_rights", "assets WHERE rights_status = 'CLEARED'",
            "assets WHERE kind = 'VIDEO' AND rights_status = 'REVIEW_REQUIRED'", "asset_rights",
        )
        assertEquals(listOf(2, 2, 2, 0), tables.map { jdbc.count("$schema.$it") })
    }

    /** 롤백한 이전 앱과 새 schema 가 함께 도는 동안에도 발굴 작업이 만들어져야 한다. */
    @Test
    fun `jobs written by the previous version still fit after V20`() = inSchema { schema, migrate ->
        migrate("15")
        // job() 은 새 컬럼을 적지 않아 이전 앱의 INSERT 와 같다
        fun insertPrevious() = using(schema) { insertJob(channel()) }
        insertPrevious()
        migrate("20")
        insertPrevious()
        val fits = "$schema.jobs WHERE subject_type = 'CHANNEL' AND revision_id IS NULL AND script_approval_id IS NULL"
        assertEquals(2, jdbc.count(fits))
    }

    @Test
    fun `V20 stops when approvals already exist`() = inSchema { schema, migrate ->
        migrate("15")
        using(schema) {
            insert("approvals", approvalRow(channel(), UUID.randomUUID(), user()) - listOf("revision_id", "decision_no"))
        }
        val failure = assertThrows(FlywayException::class.java) { migrate("20") }
        assertTrue("approvals_not_empty" in failure.message.orEmpty(), failure.message)
        val added = "information_schema.columns WHERE table_schema = ? AND column_name IN ('revision_id', 'decision_no') " +
            "AND table_name IN ('approvals', 'jobs')"
        assertEquals(0, jdbc.count(added, schema))
        assertEquals(1, jdbc.count("$schema.approvals"))
    }

    /** 이미 정한 한도를 말없이 낮추지 않는다. 다른 단위의 큰 한도는 그대로 둔다. */
    @Test
    fun `V33 stops when a character limit is already over the cap`() = inSchema { schema, migrate ->
        migrate("32")
        val account = mapOf("id" to UUID.randomUUID(), "provider" to "FAKE", "label" to "시험", "source_mode" to "MOCK")
        using(schema) {
            insert("provider_accounts", account)
            val pool = mapOf(
                "account_id" to account["id"], "pool_kind" to "TOTAL", "period_key" to "all", "starts_at" to EPOCH,
                "ends_at" to EPOCH.plusYears(99), "period_unit" to "NONE", "reset_timezone" to "UTC", "app_limit" to 500_001,
                "created_at" to EPOCH,
            )
            listOf("CHARACTERS", "IMAGES").forEach { insert("quota_pools", pool + ("id" to UUID.randomUUID()) + ("unit" to it)) }
        }
        val failure = assertThrows(FlywayException::class.java) { migrate("33") }
        assertTrue("CHARACTERS 한도를 정리한 뒤" in failure.message.orEmpty(), failure.message)
        assertEquals(2, jdbc.count("$schema.quota_pools WHERE app_limit = 500001"))

        jdbc.sql("UPDATE $schema.quota_pools SET app_limit = 500000 WHERE unit = 'CHARACTERS'").update()
        migrate("33")
        assertEquals(1, jdbc.count("$schema.quota_pools WHERE unit = 'IMAGES' AND app_limit = 500001"))
    }

    /** V34 는 있던 두 테이블에 UNIQUE 를 더한다. 같은 주제의 콘텐츠 둘과 회차를 넘어 이어 쓴 주장이 걸리지 않아야 한다. */
    @Test
    fun `contents and research written by the previous version still fit after V34`() = inSchema { schema, migrate ->
        migrate("33")
        val claim = UUID.randomUUID()
        lateinit var channel: UUID
        lateinit var topic: UUID
        fun writePrevious(vararg researchRevisions: Int) = using(schema) {
            repeat(2) { revision(channel, contentRow(channel, topic).let { insert("contents", it); it["id"] as UUID }) }
            researchRevisions.forEach { insertResearch(channel, topic, it, claim, UUID.randomUUID()) }
        }
        using(schema) {
            channel = channel()
            topic = topic(channel)
        }
        writePrevious(1, 2)
        migrate("34")
        writePrevious(3)
        assertEquals(4 to 6, jdbc.count("$schema.contents") to jdbc.count("$schema.claim_pack_claims"))
    }

    /** V35 는 approvals 의 CHECK 를 바꾼다. 제작 설정을 함께 적은 승인과 반려, 그 승인을 가리키는 작업이 있어도 적용돼야 한다. */
    @Test
    fun `script approvals written by the previous version still fit after V35`() = inSchema { schema, migrate ->
        migrate("34")
        lateinit var channel: UUID
        lateinit var topic: UUID
        fun writePrevious() = using(schema) {
            channel = channel()
            topic = topic(channel)
            val revision = revision(channel, contentRow(channel, topic).let { insert("contents", it); it["id"] as UUID })
            val approval = approvalRow(channel, revision, user()) + jdbc.approvedSettings(channel)
            insert("approvals", approval)
            insert("approvals", approvalRow(channel, revision, user()) + mapOf("decision_no" to 2, "decision" to "REJECT"))
            insert(
                "jobs",
                job(channel) + mapOf(
                    "subject_type" to "REVISION", "subject_id" to revision, "subject_version" to 1, "revision_id" to revision,
                    "script_approval_id" to approval["id"],
                ),
            )
            insertResearch(channel, topic, 1, UUID.randomUUID())
        }
        writePrevious()
        migrate("35")
        writePrevious()
        assertEquals(4, jdbc.count("$schema.approvals WHERE kind = 'SCRIPT' AND topic_id IS NULL"))
        assertEquals(2, jdbc.count("$schema.approvals WHERE production_settings_version = 1 AND decision = 'APPROVE'"))
        using(schema) {
            val evidence = mapOf("kind" to "EVIDENCE", "subject_id" to topic, "topic_id" to topic, "revision_id" to null)
            insert("approvals", approvalRow(channel, topic, user()) + evidence)
        }
    }

    /**
     * V36 은 있던 행을 채우지 않는다. 음성 방식을 고르지 않은 채널에서는 이전 앱이 새 schema 에서도 그대로 저장하고,
     * 앞에서 받은 승인으로 줄 계획을 넣을 수 있어야 한다.
     */
    @Test
    fun `rows written by the previous version still fit after V36`() = inSchema { schema, migrate ->
        migrate("35")
        fun writePrevious(voice: String?): Map<String, Any?> {
            lateinit var approval: Map<String, Any?>
            using(schema) {
                val channel = channel()
                insert(PRODUCTION_SETTINGS, mapOf("channel_id" to channel, "version" to 2, "voice_id" to voice))
                val revision = revision(channel, content(channel))
                approval = approvalRow(channel, revision, user()) + jdbc.approvedSettings(channel)
                insert("approvals", approval)
                insert("approvals", approvalRow(channel, revision, user()) + mapOf("decision_no" to 2, "decision" to "REJECT"))
                // V30 전의 승인에는 제작 설정이 없다
                insert("approvals", approvalRow(channel, revision, user()) + ("decision_no" to 3))
                val topic = topic(channel)
                insertResearch(channel, topic, 1, UUID.randomUUID())
                val evidence = mapOf("kind" to "EVIDENCE", "subject_id" to topic, "topic_id" to topic, "revision_id" to null)
                insert("approvals", approvalRow(channel, topic, user()) + evidence)
                insert("scene_videos", sceneVideoRow(channel, revision))
                replaceSceneVideo(channel, revision)
            }
            return approval
        }
        fun insertTrack(approval: Map<String, Any?>) = using(schema) {
            val (channel, revision) = approval["channel_id"] to approval["revision_id"]
            val track = mapOf(
                "id" to UUID.randomUUID(), "channel_id" to channel, "revision_id" to revision,
                "script_approval_id" to approval["id"], "voice_id" to approval["voice_id"], "line_count" to 1,
                "input_hash" to stableHash("track"),
            )
            insert("narration_tracks", track)
            insert(
                "narration_track_lines",
                mapOf(
                    "track_id" to track["id"], "line_no" to 1, "channel_id" to channel, "scene_id" to sceneOf(revision),
                    "display_text" to "자막", "narration_text" to "내레이션", "spoken_text" to "내레이션",
                    "line_key" to stableHash("line"),
                ),
            )
        }
        val before = writePrevious("fake-ko")
        writePrevious(voice = null)
        migrate("36")
        val after = writePrevious("fake-ko")
        listOf(before, after).forEach(::insertTrack)

        val unrecorded = mapOf(
            PRODUCTION_SETTINGS to "voice_source IS NULL", "approvals" to "voice_source IS NULL",
            "scene_videos" to "audio_asset_id IS NULL AND voice_checked_asset_id IS NULL",
        )
        assertEquals(listOf(6, 12, 3), unrecorded.map { (table, isEmpty) -> jdbc.count("$schema.$table WHERE $isEmpty") })
        assertEquals(2, jdbc.count("$schema.approvals WHERE voice_id = 'fake-ko'"))
    }

    /** V37 은 approvals 의 CHECK 를 바꾼다. 음성 방식까지 적은 대본 승인, 반려, 근거 승인, 그 승인의 작업이 있어도 적용돼야 한다. */
    @Test
    fun `approvals written by the previous version still fit after V37`() = inSchema { schema, migrate ->
        migrate("36")
        fun writePrevious() = using(schema) {
            val channel = channel()
            insert(PRODUCTION_SETTINGS, mapOf("channel_id" to channel, "version" to 2, "voice_source" to "SCENE_VIDEO"))
            val topic = topic(channel)
            val revision = revision(channel, contentRow(channel, topic).let { insert("contents", it); it["id"] as UUID })
            val approval = approvalRow(channel, revision, user()) + jdbc.approvedSettings(channel) + ("voice_source" to "SCENE_VIDEO")
            insert("approvals", approval)
            insert("approvals", approvalRow(channel, revision, user()) + mapOf("decision_no" to 2, "decision" to "REJECT"))
            insertResearch(channel, topic, 1, UUID.randomUUID())
            val evidence = mapOf("kind" to "EVIDENCE", "subject_id" to topic, "topic_id" to topic, "revision_id" to null)
            insert("approvals", approvalRow(channel, topic, user()) + evidence)
            insert(
                "jobs",
                job(channel) + mapOf(
                    "subject_type" to "REVISION", "subject_id" to revision, "subject_version" to 1, "revision_id" to revision,
                    "script_approval_id" to approval["id"],
                ),
            )
        }
        writePrevious()
        migrate("37")
        writePrevious()
        assertEquals(6, jdbc.count("$schema.approvals WHERE approved_topic_id IS NULL"))
        assertEquals(2, jdbc.count("$schema.jobs WHERE script_approval_id IS NOT NULL"))
    }

    /** V43 은 approvals 의 CHECK 를 바꾸고 renders 를 가리키는 FK 를 더한다. 네 종류의 승인과 제작, 완성본이 있어도 적용돼야 한다. */
    @Test
    fun `approvals and renders written by the previous version still fit after V43`() = inSchema { schema, migrate ->
        migrate("42")
        lateinit var channel: UUID
        lateinit var render: UUID
        fun writePrevious() = using(schema) {
            channel = channel()
            val topic = topic(channel)
            val content = contentRow(channel, topic).also { insert("contents", it) }["id"] as UUID
            val revision = revision(channel, content)
            jdbc.sql("UPDATE contents SET current_revision_id = ? WHERE id = ?").params(revision, content).update()
            insertResearch(channel, topic, 1, UUID.randomUUID())
            fun approve(kind: String, no: Int = 1, decision: String = "APPROVE"): UUID {
                val column = mapOf("TOPIC" to "approved_topic_id", "EVIDENCE" to "topic_id").getOrDefault(kind, "revision_id")
                val subject = if (column == "revision_id") revision else topic
                val row = approvalRow(channel, subject, user()) - "revision_id" +
                    mapOf("kind" to kind, column to subject, "decision_no" to no, "decision" to decision)
                insert("approvals", row)
                return row["id"] as UUID
            }
            val approvals = listOf("TOPIC", "EVIDENCE", "SCRIPT", "PRODUCTION").associateWith { approve(it) }
            val production = UUID.randomUUID()
            insert(
                "productions",
                mapOf("id" to production, "channel_id" to channel, "content_id" to content, "revision_id" to revision, "production_no" to 1) +
                    approvals.mapKeys { "${it.key.lowercase()}_approval_id" },
            )
            val job = job(channel) + mapOf(
                "subject_type" to "REVISION", "subject_id" to revision, "subject_version" to 1, "revision_id" to revision,
                "script_approval_id" to approvals["SCRIPT"], "type" to "RENDER_FINAL", "input" to Json("""{"productionId":"$production"}"""),
            )
            insert("jobs", job)
            render = UUID.randomUUID()
            val now = OffsetDateTime.now()
            insert(
                "assets",
                mapOf(
                    "id" to render, "channel_id" to channel, "kind" to "VIDEO", "media_type" to "video/mp4",
                    "object_key" to "channels/$channel/assets/$render/original.mp4", "sha256" to "a".repeat(64), "size_bytes" to 1L,
                    "duration_ms" to 5000, "source_mode" to "LOCAL", "rights_status" to "REVIEW_REQUIRED", "status" to "READY",
                    "ready_at" to now, "expires_at" to now.plusDays(1),
                ),
            )
            insert(
                "renders",
                mapOf(
                    "id" to render, "channel_id" to channel, "production_id" to production, "job_id" to job["id"], "asset_id" to render,
                    "timeline_sha256" to "b".repeat(64), "check_record" to Json("{}"),
                ),
            )
            approvals.keys.forEach { approve(it, no = 2, decision = "REJECT") }
        }
        writePrevious()
        val before = channel to render
        migrate("43")
        writePrevious()
        assertEquals(16, jdbc.count("$schema.approvals WHERE render_id IS NULL"))
        // 앞 버전이 만든 완성본도 승인할 수 있다
        listOf(before, channel to render).forEach { (channel, render) ->
            using(schema) {
                insert("approvals", approvalRow(channel, render, user()) + mapOf("kind" to "FINAL_VIDEO", "revision_id" to null, "render_id" to render))
            }
        }
    }

    /** 완성본을 적는 worker 는 승인을 읽은 뒤 완성본을 넣는다. V43 이 renders 를 먼저 잠그면 서로를 기다린다. */
    @Test
    fun `V43 does not hold the renders while it waits for the approvals`() = inSchema { schema, migrate ->
        migrate("42")
        TestPostgres.connect().use { worker ->
            worker.autoCommit = false
            worker.createStatement().execute("SELECT 1 FROM $schema.approvals")
            val migration = CompletableFuture.runAsync { migrate("43") }
            await().atMost(Duration.ofSeconds(10)).until { worker.blocksAnother() }
            // 완성본을 넣을 때 잡는 잠금이다. migration 이 쥐고 있으면 기다리지 않고 실패한다
            worker.createStatement().execute("LOCK TABLE $schema.renders IN ROW EXCLUSIVE MODE NOWAIT")
            worker.commit()
            migration.join()
        }
        assertEquals(0, jdbc.count("$schema.approvals WHERE render_id IS NOT NULL"))
    }

    /** P3-34. 방식을 모르는 이전 앱의 저장이 고른 방식을 지우면 다음 승인이 틀린 방식으로 고정된다. */
    @Test
    fun `settings saved without a voice source do not erase the chosen one`() {
        val (untouched, chosen) = List(2) { channel() }
        fun save(channel: UUID, version: Int, source: String?) =
            insert(PRODUCTION_SETTINGS, mapOf("channel_id" to channel, "version" to version, "voice_id" to "fake-ko", "voice_source" to source))
        save(chosen, 2, "SCENE_VIDEO")
        assertRejected("channel_production_settings_keep_voice_source") { save(chosen, 3, null) }
        save(chosen, 3, "APP_SPEECH")
        assertRejected("channel_production_settings_keep_voice_source") { save(chosen, 4, null) }
        (2..3).forEach { save(untouched, it, null) }
    }

    /** P3-34. 승인에는 그 설정 버전의 방식만 적힌다. 방식을 고른 채널에서 이전 앱이 한 승인도 거절한다. */
    @Test
    fun `an approval keeps the voice source of its settings`() {
        val (untouched, chosen) = List(2) { channel() }
        insert(PRODUCTION_SETTINGS, mapOf("channel_id" to chosen, "version" to 2, "voice_id" to "fake-ko", "voice_source" to "SCENE_VIDEO"))
        fun approval(channel: UUID) =
            approvalRow(channel, revision(channel, content(channel)), user()) + jdbc.approvedSettings(channel)
        val (default, video) = approval(untouched) to approval(chosen)
        val mismatch = "approval does not match channel production settings"
        assertRejected(mismatch) { insert("approvals", default + ("voice_source" to "SCENE_VIDEO")) }
        assertRejected(mismatch) { insert("approvals", video) }
        assertRejected(mismatch) { insert("approvals", video + ("voice_source" to "APP_SPEECH")) }
        insert("approvals", default)
        insert("approvals", video + ("voice_source" to "SCENE_VIDEO"))

        // 반려와 설정을 적지 않은 승인에는 방식만 적을 수 없다
        val bare = approvalRow(chosen, video["revision_id"] as UUID, user()) + mapOf("decision_no" to 2, "voice_source" to "SCENE_VIDEO")
        listOf("APPROVE", "REJECT").forEach { decision ->
            assertRejected("approvals_production_settings_complete") { insert("approvals", bare + ("decision" to decision)) }
        }
        // 설정에 없는 값은 앞의 트리거가 먼저 거절한다. 트리거를 끈 트랜잭션에서 확인하고 되돌린다
        assertRejected("approvals_voice_source") {
            transaction.executeWithoutResult {
                jdbc.sql("ALTER TABLE approvals DISABLE TRIGGER approval_production_settings").update()
                insert("approvals", video + mapOf("id" to UUID.randomUUID(), "decision_no" to 2, "voice_source" to "NARRATION"))
            }
        }
    }

    @Test
    fun `a checked voice needs the recorded sound of the same file`() {
        val channel = channel()
        val revision = revision(channel, content(channel))
        val video = sceneVideoRow(channel, revision)
        val file = video["asset_id"]
        fun rejected(vararg changes: Pair<String, Any?>) =
            assertRejected("scene_videos_voice_needs_audio") { insert("scene_videos", video + changes) }
        rejected("voice_checked_asset_id" to file)
        rejected("voice_checked_asset_id" to file, "audio_asset_id" to sceneAsset(channel))
        insert("scene_videos", video + mapOf("audio_asset_id" to file, "voice_checked_asset_id" to file))
        // 이전 앱은 파일만 바꾼다. 앞의 기록은 남지만 가리키는 파일이 달라진다
        replaceSceneVideo(channel, revision)
        assertEquals(1, jdbc.count("scene_videos WHERE channel_id = ? AND audio_asset_id <> asset_id", channel))
    }

    @Test
    fun `topics and contents are checked`() {
        val channel = channel()
        assertRejected("topics_status") { insert("topics", topicRow(channel) + ("status" to "DRAFT")) }
        listOf("title", "brief").forEach { column ->
            listOf("", " \n").forEach {
                assertRejected("topics_text_not_blank") { insert("topics", topicRow(channel) + (column to it)) }
            }
        }
        val topic = topic(channel)
        val content = contentRow(channel, topic)
        assertRejected("contents_state") { insert("contents", content + ("state" to "TRIAGED")) }
        assertRejected("contents_version") { insert("contents", content + ("version" to 0)) }
        // 한 주제에 콘텐츠가 여러 개일 수 있다
        repeat(2) { insert("contents", contentRow(channel, topic)) }
    }

    @Test
    fun `code knows every topic and content state the database allows`() {
        val names = mapOf("topics_status" to TopicStatus.entries, "contents_state" to ContentState.entries)
        names.forEach { (constraint, entries) ->
            val check = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?")
                .param(constraint).query(String::class.java).single()
            val states = Regex("'([A-Z_]+)'").findAll(check).map { it.groupValues[1] }.toSet()
            assertEquals(entries.map { it.name }.toSet(), states)
        }
    }

    @Test
    fun `revisions and scenes are checked`() {
        val channel = channel()
        val content = content(channel)
        val revision = revisionRow(channel, content)
        fun rejectedRevision(constraint: String, change: Pair<String, Any?>) =
            assertRejected(constraint) { insertRevision(revision + change) }
        rejectedRevision("content_revisions_revision_no", "revision_no" to 0)
        rejectedRevision("content_revisions_title_not_blank", "title" to " ")
        rejectedRevision("content_revisions_scene_count", "scene_count" to 0)
        rejectedRevision("content_revisions_scene_count", "scene_count" to 61)
        rejectedRevision("content_revisions_hash_format", "content_hash" to "A".repeat(64))

        fun rejectedScene(constraint: String, change: Pair<String, Any?>) =
            assertRejected(constraint) { insertRevision(revision) { it + change } }
        rejectedScene("scenes_seq", "seq" to 0)
        rejectedScene("scenes_duration", "duration_ms" to 0)
        rejectedScene("scenes_duration", "duration_ms" to 60_001)
        listOf("narration", "caption", "image_prompt", "video_prompt").forEach {
            rejectedScene("scenes_text_not_blank", it to " ")
        }

        insertRevision(revision)
        val again = revision + ("id" to UUID.randomUUID())
        assertRejected("content_revisions_content_revision_no_key") { insertRevision(again) }
        insertRevision(again + ("revision_no" to 2))
    }

    /** 커밋된 revision 에는 빈 자리도 남는 자리도 없다. 있으면 저장된 해시와 내용이 어긋난다. */
    @Test
    fun `scenes fill exactly the places of their revision`() {
        val channel = channel()
        val revision = revisionRow(channel, content(channel)) + ("scene_count" to 2)
        // 장면 없이 자동 커밋하거나 하나만 넣고 커밋한다
        assertRejected("content_revisions_scenes_complete") { insert("content_revisions", revision) }
        assertRejected("content_revisions_scenes_complete") { insertRevision(revision, seqs = listOf(2)) }
        assertRejected("scenes_seq_within_revision") { insertRevision(revision, seqs = listOf(1, 3)) }
        // 한 문장으로 넣으면 장면을 넣을 때 revision 이 아직 보이지 않는다
        assertRejected("content_revisions_scenes_complete") {
            jdbc.sql(
                """
                WITH r AS (
                    INSERT INTO content_revisions (id, channel_id, content_id, revision_no, title, scene_count, content_hash)
                    VALUES (:id, :channelId, :contentId, 1, '제목', 2, :hash)
                )
                INSERT INTO scenes (id, channel_id, revision_id, seq, duration_ms, narration, caption)
                SELECT gen_random_uuid(), :channelId, :id, seq, 1000, '읽는 문구', '화면 문구' FROM unnest(ARRAY[1, 3]) AS seq
                """,
            )
                .param("id", revision["id"]).param("channelId", channel).param("contentId", revision["content_id"])
                .param("hash", stableHash("a")).update()
        }
        assertRejected("scenes_revision_seq_key") { insertRevision(revision, seqs = listOf(1, 1)) }

        insertRevision(revision, seqs = listOf(2, 1))
        val id = revision["id"] as UUID
        assertRejected("scenes_seq_within_revision") { insert("scenes", sceneRow(channel, id, seq = 3)) }
        assertRejected("scenes_revision_seq_key") { insert("scenes", sceneRow(channel, id, seq = 2)) }
    }

    @Test
    fun `content rows cannot point at another channel or another content`() {
        val (channel, other) = List(2) { channel() }
        assertRejected("contents_topic_fk") { insert("contents", contentRow(channel, topic(other))) }
        val (content, sibling, foreign) = listOf(content(channel), content(channel), content(other))
        assertRejected("content_revisions_content_fk") { insertRevision(revisionRow(channel, foreign)) }
        assertRejected("scenes_revision_fk") {
            insertRevision(revisionRow(channel, content)) { it + ("channel_id" to other) }
        }

        val point = "UPDATE contents SET current_revision_id = ? WHERE id = ?"
        listOf(revision(channel, sibling), revision(other, foreign), UUID.randomUUID()).forEach {
            assertRejected("contents_current_revision_fk") { jdbc.sql(point).params(it, content).update() }
        }
        assertEquals(1, jdbc.sql(point).params(revision(channel, content), content).update())
    }

    @Test
    fun `revisions and scenes are append only`() {
        val channel = channel()
        revision(channel, content(channel))
        mapOf("content_revisions" to "title", "scenes" to "narration").forEach { (table, column) ->
            val change = "UPDATE $table SET $column = 'changed' WHERE channel_id = ?"
            assertRejected("append-only table: $table") { jdbc.sql(change).param(channel).update() }
            val removal = "DELETE FROM $table WHERE channel_id = ?"
            assertRejected("append-only table: $table") { jdbc.sql(removal).param(channel).update() }
        }
        // 가리키는 테이블이 있어 CASCADE 없이는 다른 오류가 먼저 난다
        assertRejected("append-only table: scenes") { jdbc.sql("TRUNCATE scenes CASCADE").update() }
        assertRejected("append-only table: ") { jdbc.sql("TRUNCATE content_revisions CASCADE").update() }
    }

    /** V22 의 출처. */
    @Test
    fun `revision source names an answer of its conversation and never changes`() {
        val (channel, other) = List(2) { channel() }
        val source = revisionSourceRow(channel, revision(channel, content(channel)))
        val sibling = revisionSourceRow(channel, revision(channel, content(channel)))
        val foreign = revisionSourceRow(other, revision(other, content(other)))
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("content_revision_sources_$constraint") { insert("content_revision_sources", source + changes) }
        rejected("revision_fk", "revision_id" to foreign["revision_id"])
        // 같은 채널이어도 다른 대화의 메시지는 적지 못한다
        rejected("message_fk", "message_id" to sibling["message_id"])
        rejected("message_fk", "conversation_id" to sibling["conversation_id"])
        rejected("message_fk", "conversation_id" to foreign["conversation_id"], "message_id" to foreign["message_id"])
        rejected("scene_fk", "scene_seq" to 2)
        rejected("template", "template_id" to UUID.randomUUID())
        rejected("template", "template_version" to 1)
        rejected("template", "template_id" to UUID.randomUUID(), "template_version" to 0)
        val imported = arrayOf("provider" to null, "model" to null, "imported_from" to "GEMINI")
        rejected("model", "model" to null)
        rejected("model", "imported_from" to "GEMINI")
        rejected("model", *imported, "model" to "gemini-1")
        rejected("model", "provider" to null, "model" to null)
        rejected("format", "provider" to "fake")
        rejected("format", "model" to "fake text")
        rejected("format", *imported, "imported_from" to "gemini")
        val template = arrayOf("template_id" to UUID.randomUUID(), "template_version" to 1)
        rejected("import", *imported, *template)

        insert("content_revision_sources", source + template + ("scene_seq" to 1))
        rejected("pkey")
        insert("content_revision_sources", sibling + imported)

        val fixed = "append-only table: content_revision_sources"
        listOf("UPDATE content_revision_sources SET scene_seq = NULL", "DELETE FROM content_revision_sources").forEach {
            assertRejected(fixed) { jdbc.sql("$it WHERE channel_id = ?").param(channel).update() }
        }
        assertRejected(fixed) { jdbc.sql("TRUNCATE content_revision_sources").update() }
    }

    @Test
    fun `scans use partial indexes`() {
        val conditions = mapOf(
            "jobs_retry_due_idx" to "RETRY_WAIT",
            "jobs_lease_expiry_idx" to "RUNNING",
            "outbox_events_pending_idx" to "PENDING",
            "assets_pending_expiry_idx" to "PENDING",
            "assets_unpurged_idx" to "PENDING",
            "push_deliveries_due_idx" to "PENDING",
            "web_page_reads_latest_idx" to "OK",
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

    @Test
    fun `notification rows are checked`() {
        val row = notification(channel())
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("notifications", row + changes) }

        rejected("notifications_kind", "kind" to "NEWS")
        rejected("notifications_scope", "channel_id" to null)
        // 계정 단위 알림은 채널의 자원을 가리키지 않는다
        rejected("notifications_subject", "channel_id" to null, "kind" to "RELOGIN_REQUIRED")
        rejected("notifications_subject", "subject_type" to "NONE")
        rejected("notifications_subject", "subject_id" to null)
        rejected("notifications_subject", "subject_type" to "RENDER")
        insert("notifications", row)
        rejected("notifications_event_id_key", "id" to UUID.randomUUID())

        val user = user()
        val mute = mapOf("user_id" to user, "kind" to "NEWS")
        assertRejected("notification_mutes_kind") { insert("notification_mutes", mute) }
        val hours = mapOf("user_id" to user, "start_minute" to 0, "end_minute" to 1439, "zone_id" to "Asia/Seoul")
        listOf("start_minute" to -1, "end_minute" to 1440).forEach {
            assertRejected("notification_quiet_hours_minutes") { insert("notification_quiet_hours", hours + it) }
        }
        assertRejected("notification_quiet_hours_range") { insert("notification_quiet_hours", hours + ("end_minute" to 0)) }
        insert("notification_quiet_hours", hours)
    }

    @Test
    fun `push subscriptions and deliveries are checked`() {
        val subscription = subscription(user())
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("push_subscriptions", subscription + changes) }

        rejected("push_subscriptions_endpoint_format", "endpoint" to "http://fcm.googleapis.com/x")
        rejected("push_subscriptions_endpoint_hash_format", "endpoint_hash" to "x")
        rejected("push_subscriptions_p256dh_format", "p256dh" to "x")
        rejected("push_subscriptions_auth_format", "auth" to "x")
        rejected("push_subscriptions_vapid_key_id_format", "vapid_key_id" to "x")
        insert("push_subscriptions", subscription)
        rejected("push_subscriptions_endpoint_hash_key", "id" to UUID.randomUUID())

        val notification = notification(channel()).also { insert("notifications", it) }
        val delivery = mapOf(
            "notification_id" to notification["id"], "subscription_id" to subscription["id"], "expires_at" to EPOCH,
        )
        fun rejectedDelivery(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("push_deliveries", delivery + changes) }

        rejectedDelivery("push_deliveries_status", "status" to "UNKNOWN", "finished_at" to EPOCH)
        rejectedDelivery("push_deliveries_attempt", "attempt" to -1)
        rejectedDelivery("push_deliveries_finished", "status" to "SENT")
        rejectedDelivery("push_deliveries_finished", "finished_at" to EPOCH)
        rejectedDelivery("push_deliveries_claim", "claim_token" to UUID.randomUUID())
        rejectedDelivery(
            "push_deliveries_claim",
            "status" to "SENT", "finished_at" to EPOCH, "claim_token" to UUID.randomUUID(), "claim_until" to EPOCH,
        )
        // 오류 코드만 적는다. 주소나 응답 본문은 형식에 맞지 않는다
        listOf("https://fcm.googleapis.com/x", "bad jwt").forEach {
            rejectedDelivery("push_deliveries_error_format", "last_error" to it)
        }
        insert("push_deliveries", delivery)
        rejectedDelivery("push_deliveries_pkey")
    }

    @Test
    fun `code knows every notification value the database allows`() {
        val kinds = NotificationKind.entries.map { it.name }
        val expected = mapOf(
            "notifications_kind" to kinds,
            "notification_mutes_kind" to kinds,
            "notifications_scope" to NotificationKind.entries.filter { it.accountWide }.map { it.name },
            "notifications_subject" to SubjectType.entries.map { it.name },
            "push_deliveries_status" to DeliveryStatus.entries.map { it.name },
        )
        expected.forEach { (constraint, names) ->
            val definition = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?")
                .param(constraint).query(String::class.java).single()
            assertEquals(names.toSet(), Regex("'(\\w+)'").findAll(definition).map { it.groupValues[1] }.toSet(), constraint)
        }
    }

    @Test
    fun `audio track rows describe one music or one effect`() {
        val channel = channel()
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("audio_tracks", trackRow(channel) + changes) }
        rejected("audio_tracks_kind", "kind" to "VOICE")
        rejected("audio_tracks_title_not_blank", "title" to " ")
        listOf("", "Calm", "calm-", "calm music").forEach { rejected("audio_tracks_mood_format", "mood" to it) }
        listOf(19, 301).forEach { rejected("audio_tracks_bpm", "bpm" to it) }
        listOf(-71, 1).forEach { rejected("audio_tracks_loudness", "loudness_lufs" to it) }
        rejected("audio_tracks_effect_purpose", "effect_purpose" to "INTRO")
        listOf("mood" to null, "loudness_lufs" to null, "effect_purpose" to "EMPHASIS", "kind" to "EFFECT").forEach {
            rejected("audio_tracks_kind_fields", it)
        }
        val effect = arrayOf("kind" to "EFFECT", "effect_purpose" to "TRANSITION", "mood" to null, "loudness_lufs" to null)
        listOf("mood" to "calm", "bpm" to 90, "loudness_lufs" to -17, "effect_purpose" to null).forEach {
            rejected("audio_tracks_kind_fields", *effect, it)
        }
        insert("audio_tracks", trackRow(channel) + effect)

        val row = trackRow(channel)
        insert("audio_tracks", row)
        assertRejected("audio_tracks_asset_id_key") { insert("audio_tracks", row + ("id" to UUID.randomUUID())) }
    }

    @Test
    fun `only a finished audio file of the channel becomes a track`() {
        val (channel, other) = List(2) { channel() }
        assertRejected("audio_tracks_asset_fk") { insert("audio_tracks", trackRow(channel, readyAsset(other, "AUDIO"))) }
        listOf(
            readyAsset(channel, "IMAGE"),
            asset(channel).let { insert("assets", it + AUDIO); it["id"] as UUID },
            UUID.randomUUID(),
        ).forEach {
            assertRejected("audio_tracks_asset_ready_audio") { insert("audio_tracks", trackRow(channel, it)) }
        }
    }

    @Test
    fun `rights records are checked`() {
        val (channel, other) = List(2) { channel() }
        val track = track(channel)
        val row = rightsRow(channel, track)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("audio_track_rights", row + changes) }
        rejected("audio_track_rights_decision", "decision" to "REVIEW_REQUIRED")
        rejected("audio_track_rights_seq", "seq" to 0)
        listOf("license_name", "source", "attribution_text", "note").forEach {
            rejected("audio_track_rights_text_not_blank", it to " ")
        }
        val required = listOf("license_name", "source", "evidence_asset_id")
        required.forEach { rejected("audio_track_rights_decision_fields", it to null) }
        val refused = mapOf("decision" to "NOT_PUBLISHABLE") + required.associateWith { null }
        val leftovers = required.map { it to row[it] } +
            listOf("attribution_text" to "문구", "expires_at" to OffsetDateTime.now().plusDays(1))
        leftovers.forEach { (column, value) ->
            rejected("audio_track_rights_decision_fields", *(refused + (column to value)).toList().toTypedArray())
        }
        rejected("audio_track_rights_expiry", "expires_at" to EPOCH, "confirmed_at" to EPOCH)
        rejected("audio_track_rights_confirmed_by_fkey", "confirmed_by" to UUID.randomUUID())
        rejected("audio_track_rights_track_fk", "track_id" to track(other))
        rejected("audio_track_rights_evidence_fk", "evidence_asset_id" to readyAsset(other, "IMAGE"))
        val pending = asset(channel).let { insert("assets", it + IMAGE); it["id"] }
        val mock = asset(channel) + IMAGE +
            mapOf("status" to "READY", "ready_at" to EPOCH, "source_mode" to "MOCK", "rights_status" to "NOT_PUBLISHABLE")
        insert("assets", mock)
        listOf(pending, readyAsset(channel, "AUDIO"), mock["id"]).forEach {
            rejected("audio_track_rights_evidence_ready_image", "evidence_asset_id" to it)
        }

        insert("audio_track_rights", row)
        rejected("audio_track_rights_track_seq_key", "id" to UUID.randomUUID())
        insert("audio_track_rights", row + refused + mapOf("id" to UUID.randomUUID(), "seq" to 2))
    }

    @Test
    fun `video rights records are checked`() {
        val (channel, other) = List(2) { channel() }
        val row = videoRightsRow(channel)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("asset_rights_$constraint") { insert("asset_rights", row + changes) }
        rejected("decision", "decision" to "REVIEW_REQUIRED")
        rejected("seq", "seq" to 0)
        listOf("tool_name", "license_name", "source", "attribution_text", "note").forEach {
            rejected("text_not_blank", it to " ")
        }
        val required = listOf("tool_name", "license_name", "source", "evidence_asset_id")
        required.forEach { rejected("decision_fields", it to null) }
        val withdrawn = mapOf("decision" to "NOT_PUBLISHABLE") + required.associateWith { null }
        val leftovers = required.map { it to row[it] } +
            listOf("attribution_text" to "문구", "expires_at" to OffsetDateTime.now().plusDays(1))
        leftovers.forEach { rejected("decision_fields", *(withdrawn + it).toList().toTypedArray()) }
        rejected("expiry", "expires_at" to EPOCH, "confirmed_at" to EPOCH)
        rejected("confirmed_by_fkey", "confirmed_by" to UUID.randomUUID())
        rejected("asset_fk", "asset_id" to sceneAsset(other))
        rejected("evidence_fk", "evidence_asset_id" to readyAsset(other, "IMAGE"))

        insert("asset_rights", row)
        rejected("asset_seq_key", "id" to UUID.randomUUID())
        insert("asset_rights", row + withdrawn + mapOf("id" to UUID.randomUUID(), "seq" to 2))
        // 증빙 하나를 여러 영상에 쓴다
        insert("asset_rights", row + mapOf("id" to UUID.randomUUID(), "asset_id" to sceneAsset(channel)))
    }

    /** 앱을 거치지 않아도 모의 영상과 완성본은 권리를 기록할 수 없고, 가져온 이미지만 증빙이다. */
    @Test
    fun `video rights point at an imported video and an imported image`() {
        val channel = channel()
        val row = videoRightsRow(channel)
        val withdrawn = mapOf("decision" to "NOT_PUBLISHABLE") +
            listOf("tool_name", "license_name", "source", "evidence_asset_id").associateWith { null }
        val ready = mapOf("status" to "READY", "ready_at" to EPOCH)
        val mock = mapOf("source_mode" to "MOCK", "rights_status" to "NOT_PUBLISHABLE")
        fun file(changes: Map<String, Any?>): Any? = asset(channel).let { insert("assets", it + changes); it["id"] }

        listOf(
            file(ready + mock), file(ready + ("source_mode" to "LOCAL")), file(ready + ("source_mode" to "OFFICIAL_API")),
            file(emptyMap()), file(mapOf("status" to "EXPIRED")), readyAsset(channel, "AUDIO"), readyAsset(channel, "IMAGE"),
            UUID.randomUUID(),
        ).forEach { video ->
            listOf(row, row + withdrawn).forEach {
                assertRejected("asset_rights_asset_imported_video") { insert("asset_rights", it + ("asset_id" to video)) }
            }
        }
        listOf(
            file(IMAGE), file(IMAGE + ready + mock), file(IMAGE + ready + ("source_mode" to "LOCAL")),
            file(IMAGE + ready + ("source_mode" to "OFFICIAL_API")), readyAsset(channel, "AUDIO"), row["asset_id"], UUID.randomUUID(),
        ).forEach {
            assertRejected("asset_rights_evidence_imported_image") { insert("asset_rights", row + ("evidence_asset_id" to it)) }
        }
        insert("asset_rights", row)
    }

    @Test
    fun `video rights are append only and keep their files`() {
        val channel = channel()
        val row = videoRightsRow(channel)
        insert("asset_rights", row)
        assertRejected("append-only table: asset_rights") {
            jdbc.sql("UPDATE asset_rights SET note = 'changed' WHERE channel_id = ?").param(channel).update()
        }
        assertRejected("append-only table: asset_rights") {
            jdbc.sql("DELETE FROM asset_rights WHERE channel_id = ?").param(channel).update()
        }
        assertRejected("append-only table: asset_rights") { jdbc.sql("TRUNCATE asset_rights").update() }
        mapOf("asset_id" to "asset_rights_asset_fk", "evidence_asset_id" to "asset_rights_evidence_fk").forEach { (column, constraint) ->
            assertRejected(constraint) { jdbc.sql("DELETE FROM assets WHERE id = ?").param(row[column]).update() }
        }
    }

    @Test
    fun `sound plans belong to one content and use its own sounds`() {
        val (channel, other) = List(2) { channel() }
        val content = content(channel)
        val plan = planRow(channel, content, revision(channel, content))
        fun rejectedPlan(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insert("sound_plans", plan + changes) }
        rejectedPlan("sound_plans_plan_no", "plan_no" to 0)
        rejectedPlan("sound_plans_hash_format", "input_hash" to "A".repeat(64))
        rejectedPlan("sound_plans_content_fk", "channel_id" to other)
        rejectedPlan("sound_plans_revision_fk", "revision_id" to content(channel).let { revision(channel, it) })
        listOf(-1, 121).forEach { rejectedPlan("sound_plans_item_count", "item_count" to it) }

        val music = itemRow(channel, plan["id"], track(channel))
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected(constraint) { insertPlan(plan, music + changes) }
        rejected("sound_plan_items_role", "role" to "VOICE", "seq" to 1)
        listOf(listOf("seq" to 1), listOf("seq" to -1), listOf("role" to "EFFECT")).forEach {
            rejected("sound_plan_items_seq", *it.toTypedArray())
        }
        rejected("sound_plan_items_start", "start_ms" to 1)
        listOf(-1, 60_001).forEach { rejected("sound_plan_items_start", "role" to "EFFECT", "seq" to 1, "start_ms" to it) }
        listOf(-41, 1).forEach { rejected("sound_plan_items_gain", "gain_db" to it) }
        rejected("sound_plan_items_plan_fk", "channel_id" to other, "track_id" to track(other))
        rejected("sound_plan_items_track_fk", "track_id" to track(other))
        // 음악을 효과음 자리에 넣는다
        rejected("sound_plan_items_track_fk", "role" to "EFFECT", "seq" to 1)
        assertRejected("sound_plan_items_pkey") { insertPlan(plan + ("item_count" to 2), music, music) }
        insertPlan(plan, music)
        rejectedPlan("sound_plans_content_plan_no_key", "id" to UUID.randomUUID())
    }

    /** 승인이 계획 ID 에 묶이므로 커밋된 계획의 항목은 늘지도 빠지지도 않는다. */
    @Test
    fun `sound plan is committed with all its items`() {
        val channel = channel()
        val content = content(channel)
        val plan = planRow(channel, content, revision(channel, content))
        val music = itemRow(channel, plan["id"], track(channel))
        val effect = trackRow(channel) + mapOf("kind" to "EFFECT", "effect_purpose" to "EMPHASIS", "mood" to null, "loudness_lufs" to null)
        insert("audio_tracks", effect)
        val item = music + mapOf("role" to "EFFECT", "seq" to 1, "track_id" to effect["id"])
        assertRejected("sound_plans_items_complete") { insertPlan(plan) }
        assertRejected("sound_plans_items_complete") { insertPlan(plan + ("item_count" to 2), music) }
        assertRejected("sound_plan_items_within_plan") { insertPlan(plan, music, item) }

        insertPlan(plan, music)
        assertRejected("sound_plan_items_within_plan") { insert("sound_plan_items", item) }
        val silent = plan + mapOf("id" to UUID.randomUUID(), "plan_no" to 2, "item_count" to 0)
        insertPlan(silent)
        assertRejected("sound_plan_items_within_plan") { insert("sound_plan_items", item + ("plan_id" to silent["id"])) }
    }

    @Test
    fun `audio library is append only`() {
        val channel = channel()
        val (track, content) = track(channel) to content(channel)
        insert("audio_track_rights", rightsRow(channel, track))
        val plan = planRow(channel, content, revision(channel, content))
        insertPlan(plan, itemRow(channel, plan["id"], track))
        val columns = mapOf(
            "audio_tracks" to "title = 'changed'", "audio_track_rights" to "note = 'changed'",
            "sound_plans" to "plan_no = 2", "sound_plan_items" to "gain_db = 0",
        )
        columns.forEach { (table, change) ->
            assertRejected("append-only table: $table") {
                jdbc.sql("UPDATE $table SET $change WHERE channel_id = ?").param(channel).update()
            }
            assertRejected("append-only table: $table") {
                jdbc.sql("DELETE FROM $table WHERE channel_id = ?").param(channel).update()
            }
            // 가리키는 테이블이 있으면 CASCADE 없이는 다른 오류가 먼저 난다
            assertRejected("append-only table: ") { jdbc.sql("TRUNCATE $table CASCADE").update() }
        }
    }

    @Test
    fun `discovery runs and source results are checked`() {
        val (channel, other) = List(2) { channel() }
        val job = insertJob(channel)
        val run = mapOf("id" to job, "channel_id" to channel, "run_date" to LocalDate.EPOCH)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("discovery_runs_$constraint") { insert("discovery_runs", run + changes) }
        rejected("job_fk", "id" to UUID.randomUUID())
        rejected("job_fk", "channel_id" to other)
        rejected("outcome", "pick_outcome" to "DONE", "waiting_count" to 0, "picked_at" to EPOCH)
        rejected("picked", "waiting_count" to 0)
        rejected("picked", "pick_outcome" to "PICKED", "waiting_count" to 0)
        rejected("picked", "pick_outcome" to "PICKED", "picked_at" to EPOCH)
        rejected("picked", "pick_outcome" to "SUPERSEDED", "waiting_count" to 0, "picked_at" to EPOCH)
        rejected("waiting", "pick_outcome" to "PICKED", "waiting_count" to -1, "picked_at" to EPOCH)
        insert("discovery_runs", run)
        rejected("channel_date_key", "id" to insertJob(channel))

        val source = sourceRow(channel).also { insert("topic_sources", it) }
        val result = mapOf(
            "job_id" to job, "channel_id" to channel, "source_id" to source["id"], "status" to "SUCCEEDED", "item_count" to 1,
        )
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("discovery_source_results_$constraint") { insert("discovery_source_results", result + changes) }
        refused("job_fk", "job_id" to UUID.randomUUID())
        refused("source_fk", "source_id" to sourceRow(other).also { insert("topic_sources", it) }["id"])
        refused("status", "error_code" to "FEED_HTTP_ERROR")
        refused("status", "status" to "FAILED")
        refused("status", "item_count" to null)
        refused("error_format", "status" to "FAILED", "item_count" to null, "error_code" to "https://news.example")
        refused("items", "item_count" to -1)
        insert("discovery_source_results", result)
        refused("pkey")
    }

    @Test
    fun `topic sources and candidates are checked`() {
        val (channel, other) = List(2) { channel() }
        val source = sourceRow(channel).also { insert("topic_sources", it) }
        fun refused(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("topic_sources_$constraint") { insert("topic_sources", source + ("id" to UUID.randomUUID()) + changes) }
        refused("name_not_blank", "name" to " ")
        refused("url_format", "url" to "http://news.example/rss")
        refused("hash_format", "url_hash" to "a")
        refused("active_url_key")
        insert("topic_sources", source + mapOf("id" to UUID.randomUUID(), "archived_at" to EPOCH))

        val candidate = candidateRow(channel)
        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("topic_candidates_$constraint") { insert("topic_candidates", candidate + changes) }
        val chosen = arrayOf("status" to "SELECTED", "topic_id" to topic(channel), "selected_at" to EPOCH, "selected_by" to user())
        rejected("text_not_blank", "question" to " ")
        rejected("text_not_blank", "memo" to "\n")
        rejected("hash_format", "question_hash" to "a")
        rejected("status", "status" to "PICKED")
        rejected("score", "known_points" to 26)
        rejected("score", "known_maximum" to 101)
        rejected("score", "score_components" to Json("[]"))
        rejected("selection", "status" to "SELECTED")
        rejected("selection", "selected_at" to EPOCH)
        rejected("selection", *chosen, "status" to "OPEN")
        rejected("selection", *chosen, "selected_at" to null)
        rejected("selection", *chosen, "selected_by" to null)
        rejected("selection", *chosen, "selected_run_id" to UUID.randomUUID())
        rejected("topic_fk", *chosen, "topic_id" to topic(other))
        rejected("run_fk", *chosen, "selected_by" to null, "selected_run_id" to UUID.randomUUID())
        insert("topic_candidates", candidate + chosen)
        rejected("question_key", "id" to UUID.randomUUID())
        rejected("topic_key", *chosen, "id" to UUID.randomUUID(), "question_hash" to stableHash("다른 질문"))
        // 확인한 10/25 는 50, 남은 75 는 만점의 40% 로 본다
        assertEquals(200, jdbc.sql("SELECT rank_points FROM topic_candidates WHERE id = ?").param(candidate["id"]).query(Int::class.java).single())
    }

    @Test
    fun `discovery signals are checked and never change`() {
        val (channel, other) = List(2) { channel() }
        val candidate = candidateRow(channel).also { insert("topic_candidates", it) }
        val source = sourceRow(channel).also { insert("topic_sources", it) }
        val rss = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to channel, "candidate_id" to candidate["id"], "kind" to "RSS",
            "source_id" to source["id"], "item_hash" to stableHash("1"), "title" to "제목",
        )
        val manual = rss + mapOf("kind" to "MANUAL", "source_id" to null, "item_hash" to null, "created_by" to user())
        fun rejected(constraint: String, row: Map<String, Any?>, vararg changes: Pair<String, Any?>) =
            assertRejected("discovery_signals_$constraint") { insert("discovery_signals", row + changes) }
        rejected("candidate_fk", rss, "candidate_id" to candidateRow(other).also { insert("topic_candidates", it) }["id"])
        rejected("source_fk", rss, "source_id" to sourceRow(other).also { insert("topic_sources", it) }["id"])
        rejected("kind", manual, "kind" to "TREND")
        rejected("origin", rss, "item_hash" to null)
        rejected("origin", rss, "created_by" to user())
        rejected("origin", manual, "source_id" to source["id"], "item_hash" to stableHash("1"))
        rejected("origin", manual, "created_by" to null)
        rejected("hash_format", rss, "item_hash" to "a")
        rejected("title_not_blank", rss, "title" to " ")
        rejected("link_format", rss, "link" to "javascript:alert(1)")
        rejected("ratings", rss, "ratings" to Json("""{"INTEREST":1}"""))
        listOf("""{"INTEREST":6}""", """{"INTEREST":null}""", """{"INTEREST":"5"}""", """{"INTEREST":[5]}""", "[5]").forEach {
            rejected("ratings", manual, "ratings" to Json(it))
        }
        insert("discovery_signals", rss)
        rejected("item_key", rss, "id" to UUID.randomUUID())
        insert("discovery_signals", manual + mapOf("id" to UUID.randomUUID(), "ratings" to Json("""{"INTEREST":0}""")))
        listOf("UPDATE discovery_signals SET title = '고침'", "DELETE FROM discovery_signals").forEach {
            assertRejected("append-only table: discovery_signals") { jdbc.sql("$it WHERE channel_id = ?").param(channel).update() }
        }
        assertRejected("append-only table: discovery_signals") { jdbc.sql("TRUNCATE discovery_signals").update() }
    }

    private fun sourceRow(channel: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "name" to "출처", "url" to "https://news.example/rss",
        "url_hash" to stableHash("url"), "created_by" to user(),
    )

    private fun candidateRow(channel: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "question" to "질문", "question_hash" to stableHash("질문"),
        "score_version" to "score-v1", "score_components" to Json("{}"), "known_points" to 10, "known_maximum" to 25,
    )

    /** 의도한 제약이 거절했는지 이름으로 확인한다. */
    private fun assertRejected(constraint: String, change: () -> Any?) {
        val failure = assertThrows(DataIntegrityViolationException::class.java) { change() }
        val reason = failure.mostSpecificCause.message.orEmpty()
        assertTrue(""""$constraint"""" in reason || reason.startsWith("ERROR: $constraint"), reason)
    }

    /** 다른 테스트의 행과 섞이지 않는 빈 schema 에서 migration 을 원하는 번호까지만 적용한다. */
    private fun inSchema(check: (schema: String, migrate: (String) -> Unit) -> Unit) {
        val schema = "migration_${UUID.randomUUID().toString().replace("-", "")}"
        try {
            check(schema) { target ->
                Flyway.configure().configuration(flyway.configuration)
                    .schemas(schema).createSchemas(true).target(target).load().migrate()
            }
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS $schema CASCADE").update()
        }
    }

    /** 트리거까지 이 schema 의 테이블을 쓰게 한다. */
    private fun using(schema: String, write: () -> Unit) = transaction.executeWithoutResult {
        jdbc.sql("SET LOCAL search_path = $schema").update()
        write()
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

    private fun topicRow(channel: UUID) =
        mapOf("id" to UUID.randomUUID(), "channel_id" to channel, "title" to "주제", "status" to "TRIAGED")

    private fun topic(channel: UUID): UUID = topicRow(channel).let { insert("topics", it); it["id"] as UUID }

    private fun contentRow(channel: UUID, topic: UUID) =
        mapOf("id" to UUID.randomUUID(), "channel_id" to channel, "topic_id" to topic, "state" to "DRAFT")

    private fun content(channel: UUID): UUID =
        contentRow(channel, topic(channel)).let { insert("contents", it); it["id"] as UUID }

    private fun conversationRow(channel: UUID) =
        mapOf("id" to UUID.randomUUID(), "channel_id" to channel, "created_by" to user())

    private fun templateRow(channel: UUID) =
        mapOf("id" to UUID.randomUUID(), "channel_id" to channel, "created_by" to user())

    private fun versionRow(template: Map<String, Any?>) = mapOf(
        "channel_id" to template["channel_id"], "template_id" to template["id"], "version" to 1, "name" to "이름",
        "body" to "본문", "created_by" to template["created_by"],
    )

    /** 질문과 받는 중인 답변. */
    private fun turnRows(conversation: Map<String, Any?>): Pair<Map<String, Any?>, Map<String, Any?>> {
        val question = mapOf(
            "id" to UUID.randomUUID(), "channel_id" to conversation["channel_id"], "conversation_id" to conversation["id"],
            "seq" to 1, "role" to "USER", "body" to "질문",
        )
        return question to question + mapOf(
            "id" to UUID.randomUUID(), "seq" to 2, "role" to "ASSISTANT", "body" to "", "state" to "STREAMING",
            "provider" to "FAKE", "model" to "fake-text-1", "omitted_messages" to 0, "alive_until" to OffsetDateTime.now(),
        )
    }

    private fun revisionRow(channel: UUID, content: UUID) = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "content_id" to content, "revision_no" to 1,
        "title" to "제목", "scene_count" to 1, "content_hash" to stableHash("a"),
    )

    private fun sceneRow(channel: UUID, revision: UUID, seq: Int) = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "revision_id" to revision, "seq" to seq,
        "duration_ms" to 5000, "narration" to "내레이션", "caption" to "자막",
    )

    /** 장면은 revision 과 같은 트랜잭션에서 넣어야 커밋된다. [seqs] 마다 장면 하나를 [change] 로 바꿔 넣는다. */
    private fun insertRevision(
        revision: Map<String, Any?>,
        seqs: List<Int> = listOf(1),
        change: (Map<String, Any?>) -> Map<String, Any?> = { it },
    ) = transaction.executeWithoutResult {
        insert("content_revisions", revision)
        seqs.forEach { insert("scenes", change(sceneRow(revision["channel_id"] as UUID, revision["id"] as UUID, it))) }
    }

    private fun revision(channel: UUID, content: UUID): UUID =
        revisionRow(channel, content).let { insertRevision(it); it["id"] as UUID }

    /** 근거 없는 사실 주장만 담아 봉인한 조사 회차. */
    private fun insertResearch(channel: UUID, topic: UUID, number: Int, vararg claims: UUID) {
        val pack = mapOf("channel_id" to channel, "topic_id" to topic, "research_revision" to number)
        insert("claim_packs", pack)
        val fact = pack + mapOf("claim_version" to 1, "statement" to "주장", "scope" to "범위", "claim_type" to "FACT")
        claims.forEachIndexed { index, claim ->
            insert("claim_pack_claims", fact + mapOf("claim_position" to index + 1, "claim_id" to claim))
        }
        insert("claim_pack_seals", pack)
    }

    /** 새 대화의 답변으로 만들었다고 적는다. */
    private fun revisionSourceRow(channel: UUID, revision: UUID): Map<String, Any?> {
        val conversation = conversationRow(channel).also { insert("conversations", it) }
        val (question, answer) = turnRows(conversation)
        listOf(question, answer).forEach { insert("conversation_messages", it) }
        return mapOf(
            "revision_id" to revision, "channel_id" to channel, "conversation_id" to conversation["id"],
            "message_id" to answer["id"], "provider" to answer["provider"], "model" to answer["model"],
        )
    }

    /** 첫 revision 에 내린 첫 결정. */
    private fun approvalRow(channel: UUID, revision: UUID, actor: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "kind" to "SCRIPT", "subject_id" to revision,
        "revision_id" to revision, "subject_version" to 1, "subject_hash" to stableHash("a"), "decision_no" to 1,
        "decision" to "APPROVE", "actor_id" to actor, "trace_id" to "trace",
    )

    private fun notification(channel: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "event_id" to UUID.randomUUID(), "channel_id" to channel, "kind" to "PUBLISHED",
        "subject_type" to "CONTENT", "subject_id" to UUID.randomUUID(), "occurred_at" to EPOCH,
    )

    private fun subscription(user: UUID): Map<String, Any?> = UUID.randomUUID().let {
        val endpoint = "https://fcm.googleapis.com/fcm/send/$it"
        mapOf(
            "id" to it, "user_id" to user, "endpoint" to endpoint, "endpoint_hash" to sha256Hex(endpoint.toByteArray()),
            "p256dh" to "A".repeat(87), "auth" to "A".repeat(22), "vapid_key_id" to "0123456789abcdef",
        )
    }

    private fun job(channel: UUID, id: UUID = UUID.randomUUID()) = mapOf(
        "id" to id, "channel_id" to channel, "subject_type" to "CHANNEL", "subject_id" to channel,
        "subject_version" to 0, "type" to "DISCOVERY_RUN", "parameter_hash" to stableHash(id.toString()),
        "status" to "READY", "trace_id" to "trace",
    )

    private fun topicJob(channel: UUID, topic: UUID) =
        job(channel) + mapOf("subject_type" to "TOPIC", "subject_id" to topic, "topic_id" to topic, "type" to "TOPIC_RESEARCH")

    /** 주제 하나의 조사 작업과 실행. 대화에는 질문과 답변이 하나씩 있다. */
    private inner class Research(val channel: UUID = channel()) {
        val topic: UUID = topic(channel)
        private val talk = conversationRow(channel).also { insert("conversations", it) }
        val conversation = talk["id"]
        val answer = turnRows(talk).let { (question, answer) ->
            listOf(question, answer).forEach { insert("conversation_messages", it) }
            answer["id"]
        }
        private val requester = user()

        /** 끝난 작업이라 주제마다 하나라는 제약에 걸리지 않는다. */
        fun job(): UUID = topicJob(channel, topic).let { insert("jobs", it + ("status" to "SUCCEEDED")); it["id"] as UUID }

        /** 접수가 넣는 행. */
        fun row() = mapOf(
            "id" to job(), "channel_id" to channel, "topic_id" to topic, "base_research_revision" to 0, "started_by" to "USER",
            "requested_by" to requester,
        )

        fun waiting() = mapOf("open_message_id" to answer, "open_generation" to 1)

        fun held(reason: String, claims: Json? = null) =
            arrayOf<Pair<String, Any?>>("outcome" to "HELD", "hold_reason" to reason, "held_claims" to claims, "ended_at" to EPOCH)

        /** 회차 1 을 봉인한다. */
        fun save() = transaction.executeWithoutResult { insertResearch(channel, topic, 1, UUID.randomUUID()) }

        /** 회차 1 을 먼저 [save] 로 봉인해야 한다. */
        fun completed() = arrayOf(
            "stage" to "DONE", "conversation_id" to conversation, "claims_message_id" to answer, "research_revision" to 1,
            "draft_message_id" to answer, "outcome" to "COMPLETED", "ended_at" to EPOCH,
        )

        fun insert(vararg changes: Pair<String, Any?>): UUID =
            (row() + changes).let { insert("research_runs", it); it["id"] as UUID }

        fun rejected(constraint: String, vararg changes: Pair<String, Any?>) =
            assertRejected("research_runs_$constraint") { insert("research_runs", row() + changes) }
    }

    private fun insertJob(channel: UUID): UUID = UUID.randomUUID().also { insert("jobs", job(channel, it)) }

    private fun asset(channel: UUID, id: UUID = UUID.randomUUID()): Map<String, Any?> = mapOf(
        "id" to id, "channel_id" to channel, "kind" to "VIDEO", "media_type" to "video/mp4",
        "object_key" to "channels/$channel/assets/$id/original.mp4", "sha256" to "a".repeat(64), "size_bytes" to 1L,
        "duration_ms" to 1000, "source_mode" to "MANUAL_IMPORT", "rights_status" to "REVIEW_REQUIRED",
        "status" to "PENDING", "expires_at" to OffsetDateTime.now().plusDays(1),
    )

    private fun readyAsset(channel: UUID, kind: String): UUID = asset(channel).let {
        insert("assets", it + (if (kind == "AUDIO") AUDIO else IMAGE) + mapOf("status" to "READY", "ready_at" to EPOCH))
        it["id"] as UUID
    }

    /** 첫 장면을 채우는 영상. */
    private fun sceneAsset(channel: UUID): UUID = UUID.randomUUID().also {
        insert("assets", asset(channel, it) + mapOf("status" to "READY", "ready_at" to EPOCH, "duration_ms" to 5000))
    }

    private fun sceneOf(revision: Any?): UUID =
        jdbc.sql("SELECT id FROM scenes WHERE revision_id = ? AND seq = 1").param(revision).query(UUID::class.java).single()

    private fun sceneVideoRow(channel: UUID, revision: UUID): Map<String, Any?> = mapOf(
        "scene_id" to sceneOf(revision), "channel_id" to channel, "asset_id" to sceneAsset(channel), "tool" to "MUSE",
        "visible_watermark" to false, "width" to 720, "height" to 1280, "duration_ms" to 5000,
    )

    /** V36 의 컬럼을 모르는 앱처럼 파일만 바꾼다. */
    private fun replaceSceneVideo(channel: UUID, revision: UUID) = jdbc
        .sql("UPDATE scene_videos SET asset_id = ? WHERE scene_id = ?").params(sceneAsset(channel), sceneOf(revision)).update()

    private fun trackRow(channel: UUID, asset: UUID = readyAsset(channel, "AUDIO")): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "asset_id" to asset, "kind" to "MUSIC", "title" to "음악",
        "mood" to "calm", "loudness_lufs" to -17,
    )

    private fun track(channel: UUID): UUID = trackRow(channel).let { insert("audio_tracks", it); it["id"] as UUID }

    private fun rightsRow(channel: UUID, track: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "track_id" to track, "seq" to 1, "decision" to "CLEARED",
        "license_name" to "CC0", "source" to "직접 녹음", "evidence_asset_id" to readyAsset(channel, "IMAGE"),
        "confirmed_by" to user(),
    )

    private fun videoRightsRow(channel: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "asset_id" to sceneAsset(channel), "seq" to 1, "decision" to "CLEARED",
        "tool_name" to "시험 도구", "license_name" to "시험 조건", "source" to "https://example.com/terms",
        "evidence_asset_id" to readyAsset(channel, "IMAGE"), "confirmed_by" to user(),
    )

    private fun planRow(channel: UUID, content: UUID, revision: UUID): Map<String, Any?> = mapOf(
        "id" to UUID.randomUUID(), "channel_id" to channel, "content_id" to content, "revision_id" to revision,
        "plan_no" to 1, "input_hash" to stableHash("a"), "item_count" to 1,
    )

    private fun insertPlan(plan: Map<String, Any?>, vararg items: Map<String, Any?>) = transaction.executeWithoutResult {
        insert("sound_plans", plan)
        items.forEach { insert("sound_plan_items", it) }
    }

    private fun itemRow(channel: UUID, plan: Any?, track: UUID): Map<String, Any?> = mapOf(
        "plan_id" to plan, "channel_id" to channel, "seq" to 0, "role" to "MUSIC", "track_id" to track,
        "start_ms" to 0, "gain_db" to -14,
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
        const val PRODUCTION_SETTINGS = "channel_production_settings"
        val EPOCH: OffsetDateTime = Instant.EPOCH.atOffset(ZoneOffset.UTC)
        val HELD_CLAIMS = Json("""[{"claim":0,"evidence":1,"reason":"QUOTE_NOT_FOUND","statement":"주장"}]""")

        /** [asset] 의 종류를 바꾼다. */
        val AUDIO = mapOf("kind" to "AUDIO", "media_type" to "audio/mpeg")
        val IMAGE = mapOf("kind" to "IMAGE", "media_type" to "image/png", "duration_ms" to null)
    }
}

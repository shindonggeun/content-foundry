package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovalDecision.APPROVE
import foundry.domainlayer.content.domain.model.ApprovalDecision.REJECT
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.ReapprovalReason
import foundry.domainlayer.content.domain.model.ReapprovalReason.NO_EFFECTIVE_APPROVAL
import foundry.domainlayer.content.domain.model.ReapprovalReason.VOICE_CHANGED
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.requestHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.decideScript
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.insertDecision
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.toBody
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val NOTE = "첫 장면을 다시 봐 주세요"

/** 대본 승인과 재승인. P1-14, P1-15, P3-36, P3-51. 검수 대기 상태는 SQL 로 바꾼다. 요청하는 API 는 [ScriptReviewRequestPostgresTest] 가 본다. */
@PostgresApiTest
class ScriptApprovalPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val approvals: ScriptApprovals,
    private val settings: ProductionSettingsService,
    private val contents: ContentService,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private val changed = sampleDraft.copy(title = "다른 제목")
    private lateinit var owner: TestUser
    private lateinit var actor: Actor
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var content: UUID
    private lateinit var revision: Reviewed

    /** 검수한 사람이 본 revision. */
    private class Reviewed(val id: UUID, private val no: Int, val subjectHash: String) {
        fun fields(vararg changes: Pair<String, Any?>): Map<String, Any?> =
            mapOf("decision" to "APPROVE", "subjectVersion" to no, "subjectHash" to subjectHash) + changes
    }

    @BeforeEach
    fun createReviewableContent() {
        owner = jdbc.addUser(passwords, admin = true)
        actor = Actor(owner.id, owner.loginId, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        content = newContent(port, session, newTopic(port, session, channel))
        revision = edit(version = 1)
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
    }

    @ParameterizedTest
    @CsvSource("APPROVE, ASSETS_PENDING, SCRIPT_APPROVED", "REJECT, SCRIPT_READY, SCRIPT_REJECTED")
    fun `decision is recorded and moves the content`(decision: String, state: String, action: String) {
        val decided = decide(revision.fields("decision" to decision, "notes" to NOTE)).json("Approval", 201)
        val expected = revision.fields("decision" to decision, "subjectId" to "${revision.id}")
        expected.forEach { (name, value) -> assertEquals("$value", decided[name].asString(), name) }
        assertContent(state, version = 3)

        val history = list()
        val item = history["items"].values().single()
        decided.propertyNames().forEach { assertEquals(decided[it], item[it], it) }
        assertEquals(NOTE, item["notes"].asString())
        assertEquals(if (decision == "APPROVE") decided["approvalId"].asString() else null, history.effective())
        assertFalse("${owner.id}" in history.toString())

        val audit = "audit_log WHERE action = ? AND entity_type = 'CONTENT_REVISION' AND entity_id = ? AND actor_id = ? " +
            "AND channel_id = ? AND trace_id = (SELECT trace_id FROM approvals WHERE subject_id = ?)"
        assertEquals(1, jdbc.count(audit, action, revision.id, owner.id, channel, revision.id))
        val timeline = request(port, "GET", "/api/v1/contents/$content/history", *session.headers)
        val last = timeline.json("ContentHistoryPage")["items"].values().last()
        assertEquals(action to 1, last["type"].asString() to last["revisionNo"].asInt())
        assertFalse(NOTE in timeline.body())
    }

    @Test
    fun `settings are fixed per approval including defaults and the channel time zone`() {
        val initial = settings.get(actor, channel)
        val defaults = ApprovedProductionSettings(initial.version, initial.values, initial.zoneId, usingDefaults = true)
        val key = randomKey()
        val first = decide(key = key).approvalId()
        assertEquals(defaults, requireEffective()?.productionSettings)

        val values = initial.values.copy(
            voiceId = "fake-ko",
            captionPresetId = "test-outline",
            targetDurationSeconds = 60,
            targetSceneCount = 10,
            productionModePriority = listOf(ProductionMode.AI_VIDEO_INCLUDED, ProductionMode.IMAGE_CENTRIC),
            discoveryTime = LocalTime.of(7, 15),
            dailyTopicCount = 3,
            defaultPublishTime = LocalTime.of(19, 30),
            defaultVideoTool = VideoTool.GOOGLE_FLOW,
            // 음색과 다른 방식이라, 옮기지 않으면 APP_SPEECH 로 읽힌다
            chosenVoiceSource = VoiceSource.SCENE_VIDEO,
        )
        val saved = settings.save(actor, channel, initial.version, values, "settings-test")
        jdbc.sql("UPDATE channels SET zone_id = 'UTC' WHERE id = ?").param(channel).update()
        assertEquals(first, decide(key = key).approvalId())
        assertEquals(defaults, effective()?.productionSettings)
        assertEquals(defaults, requireEffective()?.productionSettings)

        val next = edit(changed, version = 3)
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
        decide(next.fields(), session = member("REVIEWER"), revision = next.id).json("Approval", 201)
        val approved = ApprovedProductionSettings(saved.version, values, "UTC", usingDefaults = false)
        assertEquals(approved, requireEffective()?.productionSettings)
        settings.save(actor, channel, saved.version, initial.values, "settings-reset")
        assertEquals(approved, approvals.findEffective(channel, next.id)?.productionSettings)
        assertEquals(defaults, approvals.list(actor, revision.id).items.single().productionSettings)
        assertFalse(list(next.id)["items"].values().single().has("productionSettings"))
    }

    @Test
    fun `a snapshot cannot refer to another channels version or change the selected values`() {
        val other = newChannel(port, session)
        val original = settings.get(actor, channel)
        val otherVersion = settings.save(actor, other, 1, original.values.copy(dailyTopicCount = 2), "other")
        val approved = UUID.fromString(decide().approvalId())
        for ((version, dailyCount) in listOf(otherVersion.version to 2, original.version to 3)) {
            val failure = assertThrows(DataIntegrityViolationException::class.java) {
                jdbc.sql(
                    """
                    INSERT INTO approvals
                        (id, channel_id, kind, subject_id, revision_id, subject_version, subject_hash, decision_no,
                         decision, actor_id, trace_id, production_settings_version, production_zone_id,
                         production_using_defaults, caption_preset_id, target_duration_seconds, target_scene_count,
                         production_mode_priority, daily_topic_count, default_video_tool)
                    SELECT gen_random_uuid(), channel_id, kind, subject_id, revision_id, subject_version, subject_hash,
                           2, decision, actor_id, trace_id, ?, production_zone_id, ?, caption_preset_id,
                           target_duration_seconds, target_scene_count, production_mode_priority, ?, default_video_tool
                    FROM approvals WHERE id = ?
                    """,
                ).params(version, version == original.version, dailyCount, approved).update()
            }
            assertTrue("approval does not match channel production settings" in failure.message.orEmpty())
        }
        assertEquals(approved, requireEffective()?.id)
    }

    @Test
    fun `legacy approval without a snapshot remains effective without substituting current settings`() {
        val id = insertDecision(no = 1)
        val legacy = checkNotNull(requireEffective())
        assertEquals(id, legacy.id)
        assertNull(legacy.productionSettings)
        assertEquals(id.toString(), list().effective())
    }

    /** P3-34. V36 전의 승인에는 음성 방식이 없다. 그 승인에 적힌 음색으로 읽고 지금 설정은 보지 않는다. */
    @ParameterizedTest
    @CsvSource(nullValues = ["-"], value = ["-, SCENE_VIDEO", "fake-ko, APP_SPEECH"])
    fun `an approval stored before the voice source is read by its voice`(voiceId: String?, source: VoiceSource) {
        chooseVoice(null, voiceId)
        jdbc.insertDecision(
            channel, revision.id, 1, revision.subjectHash, no = 1, "APPROVE", owner.id, jdbc.approvedSettings(channel),
        )
        VoiceSource.entries.forEach { chooseVoice(it, "fake-ko") }
        val values = checkNotNull(requireEffective()?.productionSettings?.values)
        assertEquals(listOf(null, voiceId, source), listOf(values.chosenVoiceSource, values.voiceId, values.voiceSource))
    }

    /** P3-35. 설정을 고친 뒤 같은 요청을 그대로 다시 보낼 수 있어야 한다. */
    @Test
    fun `app speech without a voice is not approved and leaves nothing`() {
        chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
        val key = randomKey()
        assertError(422, "UNPROCESSABLE_REQUEST", decide(key = key), "revisionId")
        assertUndecided()
        assertEquals(0, jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'approveScript'", channel))

        // 권한, 검수한 내용, 상태가 먼저다
        assertError(403, "CHANNEL_ACCESS_DENIED", decide(session = member("EDITOR")))
        assertError(409, "APPROVAL_STALE", decide(revision.fields("subjectHash" to "0".repeat(64))))
        setState(ContentState.SCRIPT_READY)
        assertError(409, "CONTENT_STATE_CONFLICT", decide())
        setState(ContentState.AWAITING_SCRIPT_REVIEW)

        chooseVoice(VoiceSource.APP_SPEECH, voiceId = "fake-ko")
        val approved = decide(key = key)
        assertEquals(approved.approvalId(), list().effective())
        assertContent("ASSETS_PENDING", version = 3)
        // 처음의 답은 그 뒤의 설정과 관계없이 그대로다
        chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
        assertEquals(approved.body(), decide(key = key).body())
    }

    @Test
    fun `app speech without a voice can be rejected`() {
        chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
        decide(revision.fields("decision" to "REJECT")).json("Approval", 201)
        assertContent("SCRIPT_READY", version = 3)
    }

    @Test
    fun `scene video voice is approved without a voice id`() {
        chooseVoice(VoiceSource.SCENE_VIDEO, voiceId = null)
        decide().json("Approval", 201)
        val values = checkNotNull(requireEffective()?.productionSettings?.values)
        assertEquals(VoiceSource.SCENE_VIDEO to null, values.chosenVoiceSource to values.voiceId)
    }

    /** 반려한 대본을 고치지 않고 다시 검수할 수 있다. 결정은 덮어쓰지 않고 쌓인다. */
    @Test
    fun `later decision replaces the earlier one`() {
        val rejected = decide(revision.fields("decision" to "REJECT")).approvalId()
        assertNull(list().effective())
        assertNull(approvals.list(actor, revision.id).items.single().productionSettings)
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
        val approved = decide().approvalId()
        assertEquals(listOf(approved, rejected), list().ids())
        assertEquals(approved, list().effective())

        // 상태가 그대로여도 뒤의 반려가 승인을 막는다
        insertDecision(no = 3, decision = "REJECT")
        assertContent("ASSETS_PENDING", version = 4)
        assertNoEffective()
        insertDecision(no = 4)
        assertEquals(list().ids().first(), list().effective())
    }

    /** P3-51. 같은 revision 에 내린 마지막 결정만 맞다. 거절한 승인은 아무것도 남기지 않아 같은 키로 고쳐 보낼 수 있다. */
    @Test
    fun `approval names the last decision it saw`() {
        val rejected = decide(revision.fields("decision" to "REJECT")).approvalId()
        insertDecision(no = 2, decision = "REJECT")
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
        val last = list().ids().first()
        val audits = audits()
        val key = randomKey()
        listOf(null, rejected, UUID.randomUUID()).forEach {
            assertError(409, "APPROVAL_STALE", decide(revision.fields("lastDecisionId" to it), key = key))
        }
        assertEquals(listOf(last, rejected) to audits, list().ids() to audits())
        assertContent("AWAITING_SCRIPT_REVIEW", version = 3)
        val seen = revision.fields("lastDecisionId" to last)
        val approved = decide(seen, key = key)
        assertEquals(approved.approvalId(), list().effective())
        // 마지막 결정이 달라진 뒤에도 같은 요청은 처음의 답을 받는다
        assertEquals(approved.body(), decide(seen, key = key).body())

        // 새 revision 에는 아직 결정이 없다. 지난 revision 의 결정은 본 것이 아니다
        val next = edit(changed, version = 4)
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
        val other = next.fields("lastDecisionId" to approved.approvalId())
        assertError(409, "APPROVAL_STALE", decide(other, revision = next.id))
        decide(next.fields("lastDecisionId" to null), revision = next.id).json("Approval", 201)
    }

    /** P3-51. 반려는 제작을 열지 않으므로 본 결정이 달라도 받는다. */
    @Test
    fun `rejection does not compare the last decision`() {
        listOf(UUID.randomUUID(), null).forEach {
            decide(revision.fields("decision" to "REJECT", "lastDecisionId" to it)).json("Approval", 201)
            setState(ContentState.AWAITING_SCRIPT_REVIEW)
        }
        assertEquals(2, list()["items"].size())
    }

    /** P3-36, P3-51. 검수를 지난 대본도 견주고, 본 것이 다르면 상태보다 먼저 알린다. */
    @Test
    fun `last decision is compared before the state when approving again`() {
        val first = decide(revision.fields("lastDecisionId" to null)).approvalId()
        fun again(last: Any?, vararg more: Pair<String, Any?>) = decide(revision.fields("lastDecisionId" to last, *more))
        assertError(409, "APPROVAL_STALE", again(null))
        assertError(409, "CONTENT_STATE_CONFLICT", again(first))

        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val settings = "productionSettingsVersion" to 2
        assertError(409, "APPROVAL_STALE", again(null, settings))
        assertEquals(listOf(first), list().ids())
        val second = again(first, settings).approvalId()
        assertEquals(listOf(second, first), list().ids())
        assertContent("ASSETS_PENDING", version = 4)
    }

    @Test
    fun `list keeps the latest hundred decisions`() {
        (1..101).forEach { insertDecision(no = it, decision = if (it == 101) "APPROVE" else "REJECT") }
        val history = list()
        assertEquals(100, history["items"].size())
        assertEquals(history.ids().first(), history.effective())
    }

    @Test
    fun `reviewers decide and members read`() {
        listOf("VIEWER", "EDITOR").forEach {
            assertError(403, "CHANNEL_ACCESS_DENIED", decide(session = member(it)))
        }
        assertUndecided()
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(revision.id, UUID.randomUUID()).flatMap {
            listOf(decide(session = stranger, revision = it), listResponse(stranger, it))
        }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertUndecided()

        decide(session = member("REVIEWER")).json("Approval", 201)
        assertEquals(1, listResponse(member("VIEWER")).json("ScriptApprovalHistory")["items"].size())
    }

    /** 첫 요청은 콘텐츠를, 같은 키의 둘째 요청은 첫 요청을 기다린다. 처음부터 권한이 없던 것과 같은 답이다. */
    @ParameterizedTest
    @CsvSource("APPROVE, EDITOR", "REJECT, EDITOR", "APPROVE,", "REJECT,")
    fun `role lost while waiting decides nothing`(decision: String, role: String?) {
        val reviewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val theirs = reviewer.openSession(port)
        val key = randomKey()
        fun send() = decide(revision.fields("decision" to decision), session = theirs, key = key)
        val waited = jdbc.whileLocked(content) { waiting ->
            val sent = List(2) { CompletableFuture.supplyAsync { send() } }
            waiting(2)
            jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
            if (role != null) jdbc.addMember(channel, reviewer, role)
            sent
        }.map { it.get(20, TimeUnit.SECONDS) }
        val refused = waited + send()
        val (status, code) = if (role == null) 404 to "RESOURCE_NOT_FOUND" else 403 to "CHANNEL_ACCESS_DENIED"
        refused.forEach { assertError(status, code, it) }
        assertEquals(1, refused.map(::errorWithoutTraceId).toSet().size)
        assertUndecided()
        assertEquals(0, jdbc.count("idempotent_requests WHERE operation = 'approveScript' AND channel_id = ?", channel))
    }

    @Test
    fun `decision on anything but the reviewed content is stale`() {
        listOf("subjectVersion" to 2, "subjectVersion" to 0, "subjectHash" to "0".repeat(64)).forEach {
            assertError(409, "APPROVAL_STALE", decide(revision.fields(it)))
        }
        assertUndecided()

        val first = revision
        val second = edit(changed, version = 2)
        setState(ContentState.AWAITING_SCRIPT_REVIEW)
        val stale = listOf(first.fields(), second.fields()).map { decide(it, revision = first.id) }
        stale.forEach { assertError(409, "APPROVAL_STALE", it) }
        assertUndecided(version = 3)
        // 지난 revision 의 결정도 읽을 수 있다
        assertEquals(0, list(first.id)["items"].size())
        decide(second.fields(), revision = second.id).json("Approval", 201)
    }

    /** 재승인을 모르는 화면의 승인과 두 번 누른 승인은 검수를 기다리는 상태에서만 받는다. */
    @Test
    fun `approval without the settings version needs a content waiting for its review`() {
        ContentState.entries.filter { it != ContentState.AWAITING_SCRIPT_REVIEW }.forEach { state ->
            setState(state)
            val refused = decide()
            assertError(409, "CONTENT_STATE_CONFLICT", refused)
            assertTrue(state.name in refused.body(), refused.body())
            assertUndecided(state = state)
        }
    }

    /** 앞에서 내린 결정. [reason] 은 그 결정을 두고 검수를 지난 대본을 다시 검수할 수 있는 까닭이다. */
    enum class Earlier(val reason: ReapprovalReason?) {
        NONE(NO_EFFECTIVE_APPROVAL), OTHER_HASH(NO_EFFECTIVE_APPROVAL), REJECTED(NO_EFFECTIVE_APPROVAL),
        SAME_VOICE(null), OTHER_VOICE(VOICE_CHANGED), NO_SETTINGS(VOICE_CHANGED),
    }

    /** P3-36. 모든 상태에서 조회가 알려 준 것과 결정이 같다. 결정은 되돌려 다음 상태의 조건을 바꾸지 않는다. */
    @ParameterizedTest
    @EnumSource(Earlier::class)
    fun `what the reviewer is told is what a decision does`(earlier: Earlier) {
        when (earlier) {
            Earlier.NONE -> Unit
            Earlier.OTHER_HASH -> insertDecision(no = 1, hash = "a".repeat(64))
            Earlier.REJECTED -> insertDecision(no = 1, decision = "REJECT")
            Earlier.NO_SETTINGS -> insertDecision(no = 1)
            Earlier.SAME_VOICE, Earlier.OTHER_VOICE -> decide().json("Approval", 201)
        }
        // 목소리와 관계없는 설정은 바뀌어도 다시 승인하지 않는다
        changeSettings { copy(targetSceneCount = 9) }
        if (earlier == Earlier.OTHER_VOICE) chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val version = settings.get(actor, channel).version
        val reviewed = setOf("ASSETS_PENDING", "RENDER_READY", "RENDERING", "REVIEW_REQUIRED", "APPROVED")
        for (state in ContentState.entries) {
            setState(state)
            val reason = earlier.reason.takeIf { state.name in reviewed }
            val told = list()["reapproval"].takeUnless { it.isNull }
            assertEquals(reason?.name, told?.get("reason")?.asString(), "$state")
            told?.let { assertEquals(version to true, it["productionSettingsVersion"].asInt() to it["problem"].isNull) }

            val waiting = state == ContentState.AWAITING_SCRIPT_REVIEW
            val approved = "ASSETS_PENDING".takeIf { waiting || reason != null }
            val rejected = "SCRIPT_READY".takeIf { waiting || reason == NO_EFFECTIVE_APPROVAL }
            assertEquals(approved to rejected, tryDecision(APPROVE, version) to tryDecision(REJECT, version), "$state")
            // 앞의 화면과 같은 요청은 첫 검수에서만 승인한다
            assertEquals("ASSETS_PENDING".takeIf { waiting }, tryDecision(APPROVE, settingsVersion = null), "$state")
        }
    }

    /** 결정한 뒤의 상태를 읽고 되돌린다. 상태 때문에 받지 않으면 null. */
    private fun tryDecision(decision: ApprovalDecision, settingsVersion: Int?): String? = transaction.execute { status ->
        status.setRollbackOnly()
        try {
            record(decision, settingsVersion)
            jdbc.sql("SELECT state FROM contents WHERE id = ?").param(content).query(String::class.java).single()
        } catch (_: ContentStateConflictException) {
            null
        }
    }

    /** P3-36. 음성을 바꾼 뒤에도 앞의 승인은 유효하고, 본 설정을 보낸 승인만 새 결정으로 바꾼다. */
    @Test
    fun `reviewed script is approved again with the voice that changed`() {
        val firstKey = randomKey()
        val first = decide(key = firstKey)
        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        setState(ContentState.RENDERING)
        val told = list(session = member("VIEWER"))
        assertEquals(first.approvalId(), told.effective())
        assertReapproval(VOICE_CHANGED, version = 2, problem = false, told)

        val again = revision.fields("productionSettingsVersion" to 2)
        assertError(403, "CHANNEL_ACCESS_DENIED", decide(again, session = member("EDITOR")))
        assertError(409, "APPROVAL_STALE", decide(again + ("productionSettingsVersion" to 1)))
        assertError(409, "APPROVAL_STALE", decide(again + ("productionSettingsVersion" to 3)))
        assertError(409, "APPROVAL_STALE", decide(again + ("subjectHash" to "0".repeat(64))))
        assertError(409, "CONTENT_STATE_CONFLICT", decide())
        assertError(409, "CONTENT_STATE_CONFLICT", decide(again + ("decision" to "REJECT")))
        assertEquals(listOf(first.approvalId()), list().ids())
        assertContent("RENDERING", version = 3)

        val key = randomKey()
        // 멱등 키는 사람마다 따로 센다
        val reviewer = member("REVIEWER")
        val second = decide(again, session = reviewer, key = key)
        assertEquals(listOf(second.approvalId(), first.approvalId()), list().ids())
        assertEquals(second.approvalId(), list().effective())
        assertContent("ASSETS_PENDING", version = 4)
        val stored = checkNotNull(requireEffective())
        assertEquals(revision.subjectHash, stored.subjectHash)
        assertEquals(2 to VoiceSource.APP_SPEECH, stored.productionSettings?.let { it.version to it.values.voiceSource })
        assertEquals(listOf("SCRIPT_APPROVED" to null, "SCRIPT_REAPPROVED" to "VOICE_CHANGED"), audits())
        val timeline = request(port, "GET", "/api/v1/contents/$content/history", *session.headers)
        assertEquals("SCRIPT_REAPPROVED", timeline.json("ContentHistoryPage")["items"].values().last()["type"].asString())

        // 다시 승인했으니 더 할 것이 없다. 앞의 두 요청은 처음의 답을 받는다
        assertTrue(list()["reapproval"].isNull)
        assertError(409, "CONTENT_STATE_CONFLICT", decide(again))
        assertEquals(first.body(), decide(key = firstKey).body())
        assertEquals(second.body(), decide(again, session = reviewer, key = key).body())
        val changedKey = decide(again + ("productionSettingsVersion" to 3), session = reviewer, key = key)
        assertError(409, "IDEMPOTENCY_CONFLICT", changedKey)
        assertContent("ASSETS_PENDING", version = 4)
    }

    /** P3-36. 유효한 승인이 없어진 대본. 근거 승인이 무효가 된 콘텐츠도 이 길로 온다(#48). */
    @Test
    fun `reviewed script without an effective approval is decided again`() {
        insertDecision(no = 1, hash = "a".repeat(64))
        setState(ContentState.APPROVED)
        assertNoEffective()
        assertReapproval(NO_EFFECTIVE_APPROVAL, version = 1, problem = false)
        val approved = decide(revision.fields("productionSettingsVersion" to 1)).approvalId()
        assertEquals(approved, list().effective())
        assertTrue(list()["reapproval"].isNull)
        assertContent("ASSETS_PENDING", version = 3)

        insertDecision(no = 3, hash = "b".repeat(64))
        setState(ContentState.REVIEW_REQUIRED)
        // 반려는 본 설정을 보내지 않아도 되지만, 보냈으면 견준다
        val reject = revision.fields("decision" to "REJECT", "notes" to NOTE)
        assertError(409, "APPROVAL_STALE", decide(reject + ("productionSettingsVersion" to 2)))
        decide(reject).json("Approval", 201)
        assertContent("SCRIPT_READY", version = 4)
        assertNoEffective()
        assertTrue(list()["reapproval"].isNull)
        assertEquals(listOf("SCRIPT_REAPPROVED", "SCRIPT_REJECTED").map { it to "NO_EFFECTIVE_APPROVAL" }, audits())
    }

    /** P3-36. 설정의 버전은 첫 검수에서도 보냈으면 견준다. */
    @Test
    fun `settings version that was sent is compared in the first review too`() {
        changeSettings { copy(targetSceneCount = 9) }
        listOf("APPROVE", "REJECT").forEach {
            assertError(409, "APPROVAL_STALE", decide(revision.fields("decision" to it, "productionSettingsVersion" to 1)))
        }
        assertUndecided()
        decide(revision.fields("productionSettingsVersion" to 2)).json("Approval", 201)
        assertEquals(listOf("SCRIPT_APPROVED" to null), audits())
    }

    /** P3-36. 다시 승인해도 음성을 얻을 길이 없으면 미리 알려 주고, 보내도 앞의 승인을 그대로 둔다. */
    @Test
    fun `reapproval that has no voice is told and refused`() {
        val first = decide().approvalId()
        chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
        val problem = assertReapproval(VOICE_CHANGED, version = 2, problem = true)
        val refused = decide(revision.fields("productionSettingsVersion" to 2))
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "revisionId")
        assertTrue(problem in refused.body(), refused.body())
        // 본 설정이 다르면 그것부터 알린다
        assertError(409, "APPROVAL_STALE", decide(revision.fields("productionSettingsVersion" to 1)))
        assertEquals(listOf(first), list().ids())
        assertEquals(first, list().effective())
        assertContent("ASSETS_PENDING", version = 3)

        // 승인이 없으면 반려는 할 수 있다
        insertDecision(no = 2, hash = "a".repeat(64))
        assertReapproval(NO_EFFECTIVE_APPROVAL, version = 2, problem = true)
        decide(revision.fields("decision" to "REJECT")).json("Approval", 201)
    }

    /** P3-36. 채널의 보관은 조회가 보지 않는다. 결정은 음성 조건보다 먼저 막는다. */
    @Test
    fun `archived channel refuses another decision before looking at the voice`() {
        val first = decide().approvalId()
        chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
        assertEquals(204, request(port, "PUT", "/api/v1/channels/$channel/archive", *session.headers).statusCode())
        assertReapproval(VOICE_CHANGED, version = 2, problem = true)
        assertEquals(409, decide(revision.fields("productionSettingsVersion" to 2)).statusCode())
        assertEquals(listOf(first), list().ids())
    }

    /** P3-36. 지난 revision 과 보관한 콘텐츠는 다시 검수하지 않는다. */
    @Test
    fun `old revision and archived content are not offered for another review`() {
        decide().json("Approval", 201)
        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val again = revision.fields("productionSettingsVersion" to 2)
        val archive = "/api/v1/contents/$content/archive"
        assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
        assertTrue(list()["reapproval"].isNull)
        assertError(409, "CONTENT_STATE_CONFLICT", decide(again))
        assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())
        assertReapproval(VOICE_CHANGED, version = 2, problem = false)

        val next = edit(changed, version = 5)
        // 새 대본이 검수를 지났어도 앞의 대본은 결정할 수 없다
        setState(ContentState.ASSETS_PENDING)
        assertTrue(list()["reapproval"].isNull)
        assertReapproval(NO_EFFECTIVE_APPROVAL, version = 2, problem = false, list(next.id))
        assertError(409, "APPROVAL_STALE", decide(again))
        assertEquals(1, jdbc.count("approvals WHERE channel_id = ?", channel))
    }

    /** P3-36. 둘 다 잠금을 기다리게 한 뒤 풀어 준다. 진 쪽은 이긴 쪽의 승인이 지금 음성과 같은 것을 보고 거절한다. */
    @ParameterizedTest
    @EnumSource(Earlier::class, names = ["OTHER_HASH", "OTHER_VOICE"])
    fun `reapprovals at once let the first through`(earlier: Earlier) {
        if (earlier == Earlier.OTHER_HASH) insertDecision(no = 1, hash = "a".repeat(64)) else decide().json("Approval", 201)
        setState(ContentState.ASSETS_PENDING)
        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val before = version()
        val results = jdbc.whileLocked(content) { waiting ->
            List(2) { index ->
                CompletableFuture.supplyAsync { decide(revision.fields("productionSettingsVersion" to 2)) }.also { waiting(index + 1) }
            }
        }.map { it.get(20, TimeUnit.SECONDS) }
        assertEquals(results.first().approvalId(), list().effective())
        assertError(409, "CONTENT_STATE_CONFLICT", results.last())
        assertEquals(2 to before + 1, jdbc.count("approvals WHERE subject_id = ?", revision.id) to version())
        assertEquals(1, audits().count { (action, _) -> action == "SCRIPT_REAPPROVED" })
    }

    /** P3-36. 기다리는 사이 설정이 바뀌면 검수자가 본 설정이 아니므로 승인하지 않는다. */
    @Test
    fun `settings saved before the reapproval reads them make it stale`() {
        val first = decide().approvalId()
        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val refused = jdbc.whileLocked(content) { waiting ->
            CompletableFuture.supplyAsync { decide(revision.fields("productionSettingsVersion" to 2)) }.also {
                waiting(1)
                chooseVoice(VoiceSource.APP_SPEECH, voiceId = null)
            }
        }.get(20, TimeUnit.SECONDS)
        assertError(409, "APPROVAL_STALE", refused)
        assertEquals(listOf(first), list().ids())
        assertContent("ASSETS_PENDING", version = 3)
    }

    /** P3-36. 잠금을 기다리는 사이 역할이 낮아지면 결정하지 못한다. */
    @Test
    fun `reviewer demoted while waiting does not decide`() {
        val account = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val reviewer = account.openSession(port)
        val refused = jdbc.whileLocked(content) { waiting ->
            CompletableFuture.supplyAsync { decide(session = reviewer) }.also {
                waiting(1)
                jdbc.sql("UPDATE channel_members SET role = 'EDITOR' WHERE channel_id = ? AND user_id = ?")
                    .params(channel, account.id).update()
            }
        }.get(20, TimeUnit.SECONDS)
        assertError(403, "CHANNEL_ACCESS_DENIED", refused)
        assertUndecided()
    }

    /** P3-36. 설정을 읽은 뒤에 저장된 것은 섞이지 않는다. 승인은 본 버전에 묶이고, 다시 승인할 수 있다고 알려 준다. */
    @Test
    fun `settings saved after the reapproval read them are offered next`() {
        decide().json("Approval", 201)
        chooseVoice(VoiceSource.APP_SPEECH, "fake-ko")
        val approved = TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            // 결정은 보관을 확인하는 트리거에서, 곧 설정을 읽고 승인을 넣을 때 기다린다. 설정의 저장은 이 잠금을 기다리지 않는다
            holder.createStatement().execute("SELECT 1 FROM channels WHERE id = '$channel' FOR NO KEY UPDATE")
            val waiting = CompletableFuture.supplyAsync { decide(revision.fields("productionSettingsVersion" to 2)) }
            await().atMost(Duration.ofSeconds(10)).until { holder.blocksAnother() }
            chooseVoice(VoiceSource.SCENE_VIDEO, "fake-ko")
            holder.commit()
            waiting.get(20, TimeUnit.SECONDS)
        }.approvalId()
        assertEquals(approved, list().effective())
        val stored = requireEffective()?.productionSettings
        assertEquals(2 to VoiceSource.APP_SPEECH, stored?.let { it.version to it.values.voiceSource })
        assertReapproval(VOICE_CHANGED, version = 3, problem = false)
    }

    /** 승인을 부르는 다른 기능이 자기 쓰기와 함께 커밋하거나 되돌린다. */
    @Test
    fun `decision is recorded only within the transaction of the caller`() {
        assertThrows(IllegalTransactionStateException::class.java) { record(APPROVE) }
        assertUndecided()
        transaction.executeWithoutResult { status ->
            val approval = record(APPROVE)
            assertEquals(approval.id, approvals.requireEffective(channel, content).id)
            assertEquals(1, jdbc.count("audit_log WHERE channel_id = ? AND action = 'SCRIPT_APPROVED'", channel))
            status.setRollbackOnly()
        }
        assertUndecided()

        val approval = checkNotNull(transaction.execute { record(APPROVE) })
        assertEquals("${approval.id}", list().effective())
        assertContent("ASSETS_PENDING", version = 3)
        // 다른 채널의 콘텐츠는 없는 것과 같다
        val other = newChannel(port, session)
        assertThrows(ResourceNotFoundException::class.java) { transaction.execute { record(APPROVE, channel = other) } }
    }

    @Test
    fun `same request is answered once and as it was`() {
        val key = randomKey()
        val first = decide(key = key)
        first.json("Approval", 201)
        edit(changed, version = 3)
        val again = decide(key = key)
        assertEquals(listOf(201, first.body()), listOf(again.statusCode(), again.body()))
        assertEquals(1, jdbc.count("approvals WHERE subject_id = ?", revision.id))
        assertError(409, "IDEMPOTENCY_CONFLICT", decide(revision.fields("notes" to NOTE), key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", decide(revision.fields("productionSettingsVersion" to 1), key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", decide(revision.fields("lastDecisionId" to null), key = key))

        // 설정의 버전과 본 결정을 받기 전에 저장한 요청도 다시 답하게, 보내지 않은 필드는 해시에 없다
        val path = "/api/v1/revisions/${revision.id}/script-approvals"
        val hash = requestHash("POST", path, revision.fields().mapValues { "${it.value}" })
        assertEquals(1, jdbc.count("idempotent_requests WHERE channel_id = ? AND request_hash = ?", channel, hash))
    }

    @ParameterizedTest
    @ValueSource(strings = ["approvals", "contents", "audit_log"])
    fun `failure of any write leaves nothing`(table: String) {
        val key = randomKey()
        val event = if (table == "contents") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", decide(key = key))
        }
        assertUndecided()
        // 멱등 기록도 남지 않아 같은 키로 다시 보낼 수 있다
        decide(key = key).json("Approval", 201)
        assertContent("ASSETS_PENDING", version = 3)
    }

    /** 둘 다 잠금을 기다리게 한 뒤 풀어 준다. 먼저 줄을 선 쪽이 이기고, 진 쪽은 그 결과를 보고 거절한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `decision and edit at once let one through`(decideFirst: Boolean) {
        val decide = { decide() }
        val edit = { editContent(port, session, content, changed.toBody(), "\"2\"") }
        val results = jdbc.whileLocked(content) { waiting ->
            val order = if (decideFirst) listOf(decide, edit) else listOf(edit, decide)
            order.mapIndexed { index, send ->
                CompletableFuture.supplyAsync(send).also { waiting(index + 1) }
            }
        }.map { it.get(20, TimeUnit.SECONDS) }
        val (decided, edited) = if (decideFirst) results else results.reversed()
        if (decideFirst) {
            decided.json("Approval", 201)
            assertError(409, "VERSION_CONFLICT", edited)
            assertContent("ASSETS_PENDING", version = 3)
        } else {
            edited.json("Content")
            assertError(409, "APPROVAL_STALE", decided)
            assertUndecided(version = 3, state = ContentState.SCRIPT_READY)
        }
    }

    @Test
    fun `notes with hidden text are refused`() {
        listOf("확인\u202E", "확인\uDB40\uDC41", "확인\u0000").forEach {
            assertError(400, "VALIDATION_FAILED", decide(revision.fields("notes" to it)), "/notes")
        }
        assertUndecided()
    }

    @Test
    fun `opposite decisions at once let the first through`() {
        val results = jdbc.whileLocked(content) { waiting ->
            listOf("REJECT", "APPROVE").mapIndexed { index, decision ->
                CompletableFuture.supplyAsync { decide(revision.fields("decision" to decision)) }.also { waiting(index + 1) }
            }
        }.map { it.get(20, TimeUnit.SECONDS) }
        val rejected = results.first().approvalId()
        assertError(409, "CONTENT_STATE_CONFLICT", results.last())
        assertEquals(listOf(rejected), list().ids())
        assertContent("SCRIPT_READY", version = 3)
    }

    @Test
    fun `only a new revision ends the approval`() {
        val approved = decide().approvalId()
        // 같은 내용을 다시 저장하면 revision 이 생기지 않는다
        edit(version = 3)
        assertEquals(approved, list().effective())
        assertEquals(approved, "${effective()?.id}")

        val second = edit(changed, version = 3)
        assertContent("SCRIPT_READY", version = 4)
        assertNoEffective()
        assertEquals(listOf(approved), list().ids())
        assertEquals(0, list(second.id)["items"].size())

        // 승인받은 내용으로 되돌려도 새 revision 이라 다시 검수한다
        val third = edit(version = 4)
        assertNoEffective()
        assertNull(list(third.id).effective())
    }

    /** P2-18: 답변의 장면 하나로 바꿔도 전체를 편집한 것과 같다. */
    @Test
    fun `replacing one scene ends the approval`() {
        val read = request(port, "GET", "/api/v1/contents/$content/revisions/1", *session.headers).json("Revision")
        val sceneId = UUID.fromString(read["scenes"][1]["sceneId"].asString())
        val source = jdbc.answerOf(port, session, channel)
        fun replace(scene: SceneDraft, version: Int) = transaction.execute {
            contents.replaceScene(channel, content, version, sceneId, scene, owner.id, "trace", source)
        }
        val approved = decide().approvalId()
        val scene = sampleDraft.scenes[1]
        // 승인은 내용을 그대로 두고 version 만 올린다
        assertThrows(VersionConflictException::class.java) { replace(scene.copy(caption = "새 자막"), version = 2) }
        replace(scene, version = 3)
        assertContent("ASSETS_PENDING", version = 3)
        assertEquals(approved, list().effective())

        replace(scene.copy(caption = "새 자막"), version = 3)
        assertContent("SCRIPT_READY", version = 4)
        assertNoEffective()
    }

    @Test
    fun `approval of another hash is not effective`() {
        insertDecision(no = 1, hash = "a".repeat(64))
        assertEquals(1, list()["items"].size())
        assertNoEffective()
    }

    /** 작업을 만드는 트랜잭션이 커밋할 때까지 편집이 기다려야, 작업이 무효인 승인을 가리키지 않는다. */
    @Test
    fun `effective approval holds the content until the caller commits`() {
        assertThrows(IllegalTransactionStateException::class.java) { approvals.requireEffective(channel, content) }
        assertThrows(ApprovalStaleException::class.java) { requireEffective() }
        assertThrows(ResourceNotFoundException::class.java) { requireEffective(newChannel(port, session)) }
        val approved = decide().approvalId()
        lateinit var edited: CompletableFuture<HttpResponse<String>>
        transaction.executeWithoutResult {
            assertEquals(approved, "${approvals.requireEffective(channel, content).id}")
            edited = CompletableFuture.supplyAsync { editContent(port, session, content, changed.toBody(), "\"3\"") }
            // 같은 스레드여야 이 트랜잭션의 연결로 묻는다
            await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
                jdbc.count("pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))") > 0
            }
        }
        edited.get(20, TimeUnit.SECONDS).json("Content")
        assertThrows(ApprovalStaleException::class.java) { requireEffective() }
    }

    /** 작업을 잠근 worker 가 부르므로 콘텐츠를 기다리면 안 된다. 콘텐츠를 먼저 잠그는 쪽과 서로 기다리게 된다. */
    @Test
    fun `reading the effective approval waits for nobody`() {
        val approved = decide().approvalId()
        jdbc.whileLocked(content) {
            val read = CompletableFuture.supplyAsync { effective() }.get(5, TimeUnit.SECONDS)
            assertEquals(approved, "${read?.id}")
        }
        assertNull(approvals.findEffective(newChannel(port, session), revision.id))
    }

    /** 고른 적 없는 것으로 되돌리는 API 는 없어 [source] 가 null 이면 고르기 전에만 부른다. */
    private fun chooseVoice(source: VoiceSource?, voiceId: String?) =
        changeSettings { copy(chosenVoiceSource = source, voiceId = voiceId) }

    private fun changeSettings(change: ProductionSettingsValues.() -> ProductionSettingsValues) {
        val current = settings.get(actor, channel)
        settings.save(actor, channel, current.version, current.values.change(), "settings")
    }

    /** 부르는 쪽의 트랜잭션에서 결정한다. */
    private fun record(decision: ApprovalDecision, settingsVersion: Int? = null, channel: UUID = this.channel): ScriptApproval {
        val reviewed = NewScriptDecision(decision, 1, revision.subjectHash, productionSettingsVersion = settingsVersion)
        return approvals.record(actor, channel, content, revision.id, reviewed, "trace")
    }

    /** 다시 검수할 수 있다고 답했는지 보고 승인하지 못하는 이유를 돌려준다. */
    private fun assertReapproval(
        reason: ReapprovalReason, version: Int, problem: Boolean, history: JsonNode = list(),
    ): String {
        val told = history["reapproval"]
        assertEquals(reason.name to version, told["reason"].asString() to told["productionSettingsVersion"].asInt())
        val current = settings.get(actor, channel).values
        assertEquals(current.voiceSource.name to current.voiceId, told["voiceSource"].asString() to told["voiceId"].stringValue(null))
        assertEquals(problem, !told["problem"].isNull)
        return told["problem"].stringValue("")
    }

    /** 이 대본의 결정이 남긴 감사와 다시 결정한 까닭. */
    private fun audits(): List<Pair<String, String?>> = jdbc.sql(
        "SELECT action, safe_details ->> 'reapprovalReason' AS reason FROM audit_log WHERE entity_id = ? AND action LIKE 'SCRIPT%' " +
            "ORDER BY created_at",
    ).param(revision.id).query { rs, _ -> rs.getString("action") to rs.getString("reason") }.list()

    private fun version(): Int = jdbc.sql("SELECT version FROM contents WHERE id = ?").param(content).query(Int::class.java).single()

    private fun effective() = approvals.findEffective(channel, revision.id)

    private fun requireEffective(channel: UUID = this.channel) =
        transaction.execute { approvals.requireEffective(channel, content) }

    /** 저장된 내용으로 승인할 값을 읽는다. */
    private fun edit(draft: RevisionDraft = sampleDraft, version: Int): Reviewed {
        val saved = editContent(port, session, content, draft.toBody(), "\"$version\"").json("Content")
        val no = saved.at("/currentRevision/revisionNo").asInt()
        val read = request(port, "GET", "/api/v1/contents/$content/revisions/$no", *session.headers).json("Revision")
        return Reviewed(UUID.fromString(read["revisionId"].asString()), no, read["scriptSubjectHash"].asString())
    }

    private fun decide(
        fields: Map<String, Any?> = this.revision.fields(),
        session: TestSession = this.session,
        revision: UUID = this.revision.id,
        key: String = randomKey(),
    ) = decideScript(port, session, revision, Contracts.json.writeValueAsString(fields), key)

    /** 아직 API 로 만들 수 없는 결정을 넣는다. [hash] 가 없으면 지금 유효한 해시다. */
    private fun insertDecision(no: Int, decision: String = "APPROVE", hash: String? = null) =
        jdbc.insertDecision(channel, revision.id, 1, hash ?: revision.subjectHash, no, decision, owner.id)

    private fun setState(state: ContentState) = jdbc.setContentState(content, state)

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    private fun listResponse(session: TestSession = this.session, revision: UUID = this.revision.id) =
        request(port, "GET", "/api/v1/revisions/$revision/script-approvals", *session.headers)

    private fun list(revision: UUID = this.revision.id, session: TestSession = this.session): JsonNode =
        listResponse(session, revision).json("ScriptApprovalHistory")

    private fun HttpResponse<String>.approvalId(): String = json("Approval", 201)["approvalId"].asString()

    private fun JsonNode.ids(): List<String> = this["items"].values().map { it["approvalId"].asString() }

    private fun JsonNode.effective(): String? = this["effectiveApprovalId"].takeUnless { it.isNull }?.asString()

    private fun assertNoEffective() {
        assertNull(list().effective())
        assertNull(effective())
        assertThrows(ApprovalStaleException::class.java) { requireEffective() }
    }

    private fun assertContent(state: String, version: Int) {
        val stored = request(port, "GET", "/api/v1/contents/$content", *session.headers).json("Content")
        assertEquals(state to version, stored["state"].asString() to stored["version"].asInt())
    }

    /** 거절한 결정은 승인도 감사도 상태도 남기지 않는다. */
    private fun assertUndecided(version: Int = 2, state: ContentState = ContentState.AWAITING_SCRIPT_REVIEW) {
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ?", channel))
        assertEquals(0, jdbc.count("audit_log WHERE channel_id = ? AND action LIKE 'SCRIPT%'", channel))
        assertContent(state.name, version)
    }
}

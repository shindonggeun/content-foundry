package foundry.domainlayer.audio.application.service

import foundry.domainlayer.audio.domain.model.PlannedSound
import foundry.domainlayer.audio.domain.model.PublicationAudio
import foundry.domainlayer.audio.domain.model.RightsBlockReason
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.audio.domain.model.SoundPlanCheck
import foundry.domainlayer.audio.domain.model.SoundPlanRequest
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.content.application.service.ContentService
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addClearedUntil
import foundry.support.addUser
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.concurrently
import foundry.support.confirmRights
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.effect
import foundry.support.music
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.sampleDraft
import foundry.support.sampleSoundRequest
import foundry.support.trackId
import foundry.support.whileFailing
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** 소리 계획과 공개 전 권리 검사. 아직 부르는 API 가 없어 서비스를 직접 부른다. */
@PostgresApiTest
class SoundPlanPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val contents: ContentService,
    private val plans: SoundPlanService,
    transactions: PlatformTransactionManager,
) {
    /** 콘텐츠와 그 현재 revision. */
    private class Draft(val content: UUID, val revision: UUID)

    private val transaction = TransactionTemplate(transactions)
    private val request = sampleSoundRequest
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var evidence: UUID
    private lateinit var draft: Draft

    @BeforeEach
    fun createContent() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        evidence = jdbc.addAsset(channel, kind = "IMAGE")
        draft = newDraft()
    }

    @Test
    fun `plan is stored as it was returned`() {
        val music = usable(music("loudnessLufs" to -20), durationMs = 45_000)
        val (transition, emphasis) = usable(effect("TRANSITION"), 800) to usable(effect("EMPHASIS"), 300)
        val plan = plan()
        fun sound(track: UUID, startMs: Int, durationMs: Int, gainDb: Int) =
            PlannedSound(track, assetOf(track), startMs, durationMs, gainDb)
        assertEquals(sound(music, 0, 45_000, -11), plan.music)
        assertEquals(
            listOf(sound(transition, 5000, 800, -12), sound(emphasis, 8000, 300, -12), sound(transition, 12_000, 800, -12)),
            plan.effects,
        )
        assertEquals(listOf(draft.content, draft.revision, 1), listOf(plan.contentId, plan.revisionId, plan.planNo))
        val audit = "audit_log WHERE action = 'SOUND_PLAN_RECORDED' AND entity_type = 'SOUND_PLAN' AND entity_id = ? " +
            "AND actor_id = ? AND channel_id = ?"
        assertEquals(1, jdbc.count(audit, plan.id, owner.id, channel))

        // 같은 입력이면 저장된 것을 읽어 그대로 돌려준다
        assertEquals(plan, plan())
        assertSaved(1)
        // 입력이 바뀌면 새 계획이고 콘텐츠의 버전은 그대로다
        assertEquals(2, plan(request.copy(narrationLufs = -18)).planNo)
        assertSaved(2)
        assertEquals(1, jdbc.count("contents WHERE id = ? AND version = 2", draft.content))
    }

    /** 확인하지 않은 것, 공개할 수 없는 것, 만료된 것, 철회한 것은 하나씩 있어도 고르지 않는다. */
    @Test
    fun `sound without valid rights is never chosen`() {
        val invalid = listOf(music(), effect("TRANSITION"), effect("EMPHASIS")).flatMap { fields ->
            val (unconfirmed, refused, expired, revoked) = List(4) { newTrack(fields) }
            confirmRights(port, session, refused).audioTrack(201)
            jdbc.addClearedUntil(expired, evidence, owner, "now()")
            clear(revoked)
            confirmRights(port, session, revoked).audioTrack(201)
            listOf(unconfirmed, refused, expired, revoked)
        }
        val silent = plan()
        assertEquals(null to emptyList<PlannedSound>(), silent.music to silent.effects)
        assertSaved(1)
        assertCheck(silent)

        val valid = listOf(music(), effect("TRANSITION"), effect("EMPHASIS")).map { usable(it) }
        val plan = plan(target = newDraft())
        assertEquals(valid.toSet(), plan.trackIds().toSet())
        assertEquals(emptySet<UUID>(), plan.trackIds().toSet() intersect invalid.toSet())
    }

    /** 음악 없이 저장된 계획이 같은 입력을 음악 없이 굳히지 않는다. */
    @Test
    fun `silent plan is replaced once music can be used`() {
        val music = newTrack()
        val silent = plan()
        assertEquals(null, silent.music)
        assertEquals(silent, plan())
        assertSaved(1)

        clear(music)
        val plan = plan()
        assertEquals(music to 2, plan.music?.trackId to plan.planNo)
        assertEquals(plan, plan())
        assertSaved(2)
    }

    /** 효과음의 권리를 늦게 확인해도 빈 자리에 들어가고, 쓰던 소리는 바뀌지 않는다. */
    @Test
    fun `empty places are filled later and the chosen sounds stay`() {
        val (early, late) = List(2) { newTrack(effect("TRANSITION")) }
        val music = usable()
        assertEquals(listOf(music), plan().trackIds())

        clear(late)
        assertEquals(listOf(music, late, late), plan().trackIds())
        val emphasis = usable(effect("EMPHASIS"))
        val full = plan()
        assertEquals(listOf(music, late, emphasis, late), full.trackIds())
        // 먼저 등록한 효과음과 새 음악을 쓸 수 있게 돼도 같은 입력이면 그대로다
        clear(early)
        usable()
        assertEquals(full, plan())
        assertSaved(3)
    }

    /** 음악 없는 계획이 끼어도 콘텐츠의 음악을 잊지 않는다. 잊으면 쓴 적이 없는 다른 음악을 고른다. */
    @Test
    fun `music returns after a silent plan`() {
        val music = usable()
        plan()
        confirmRights(port, session, music).audioTrack(201)
        assertEquals(null, plan().music)

        clear(music)
        // 다른 콘텐츠가 music 을 쓴 뒤라 기억하지 못하면 spare 가 앞이다
        assertEquals(music, plan(target = newDraft()).music?.trackId)
        val spare = usable()
        assertEquals(music, plan().music?.trackId)
        assertEquals(spare, plan(target = newDraft()).music?.trackId)
    }

    /** 후보 조회 시각까지 유효한 곡만 남긴다. 마이크로초 경계는 예약 공개 검사에서 확인한다. */
    @Test
    fun `selection excludes rights expired by the candidate query`() {
        val (ended, lasting) = List(2) { newTrack() }
        val plan = transaction.execute {
            jdbc.addClearedUntil(ended, evidence, owner, "statement_timestamp()")
            jdbc.addClearedUntil(lasting, evidence, owner, "statement_timestamp() + interval '1 hour'")
            addPlan()
        }!!
        assertEquals(lasting, plan.music?.trackId)
    }

    @Test
    fun `music fits the mood and the length of the video`() {
        usable(music("mood" to "bright"))
        usable(durationMs = 29_999)
        assertEquals(null, plan().music)
        val exact = usable(durationMs = 30_000)
        assertEquals(exact, plan(target = newDraft()).music?.trackId)
    }

    @Test
    fun `any mood fits when none is asked and no narration means no music`() {
        val music = usable(music("mood" to "bright"))
        val transition = usable(effect("TRANSITION"), 800)
        usable(durationMs = 29_999)
        assertEquals(null, plan().music)
        val plan = plan(request.copy(mood = null))
        assertEquals(listOf(music, transition, transition), plan.trackIds())
        assertEquals(plan, plan(request.copy(mood = null)))
        val silent = plan(request.copy(mood = null, narrationLufs = null))
        assertEquals(null to listOf(transition, transition), silent.music to silent.effects.map { it.trackId })
        // 음악 없는 계획을 다시 물어도 그대로다
        assertEquals(silent, plan(request.copy(mood = null, narrationLufs = null)))
        assertSaved(3)
    }

    /** 만든 영상의 계획으로 물어야 한다. 새 계획이 유효해도 앞의 계획으로 만든 영상은 공개할 수 없다. */
    @Test
    fun `rights lost after planning block publishing`() {
        val music = usable()
        val (transition, emphasis) = usable(effect("TRANSITION")) to usable(effect("EMPHASIS"))
        val plan = plan()
        assertCheck(plan)

        confirmRights(port, session, music).audioTrack(201)
        assertCheck(plan, music to RightsBlockReason.NOT_PUBLISHABLE)
        jdbc.addClearedUntil(transition, evidence, owner, "now()")
        // 전환은 두 번 나오지만 막는 이유는 트랙마다 하나다
        val check = assertCheck(
            plan, music to RightsBlockReason.NOT_PUBLISHABLE, transition to RightsBlockReason.EXPIRED,
        )
        assertEquals(listOf(null, expiryOf(transition)), check.blockers.map { it.expiredAt })
        assertEquals(listOf("잔잔한 배경", "짧은 소리"), check.blockers.map { it.title })
        assertEquals(listOf(music, transition).map(::assetOf), check.blockers.map { it.assetId })

        val replacement = plan()
        assertEquals(2, replacement.planNo)
        assertEquals(listOf(emphasis), replacement.trackIds())
        assertCheck(replacement)
        assertEquals(2, plans.checkPublishable(channel, plan.id).blockers.size)

        // 다시 확인하면 앞의 계획도 공개할 수 있다
        listOf(music, transition).forEach(::clear)
        assertCheck(plan)
    }

    /** 예약 공개는 공개할 시각으로 묻는다. */
    @Test
    fun `scheduled publishing is checked at its own time`() {
        val expiresAt = Instant.parse("2126-01-02T03:04:05.000006Z")
        val music = newTrack().also { clear(it, "expiresAt" to "$expiresAt") }
        val plan = plan()
        assertCheck(plan)
        assertCheck(plan, at = expiresAt.minus(1, ChronoUnit.MICROS))
        val check = assertCheck(plan, music to RightsBlockReason.EXPIRED, at = expiresAt)
        assertEquals(expiresAt, check.blockers.single().expiredAt)
    }

    /** 예약 시각이 지나 실행된 공개는 지금을 기준으로 본다. */
    @Test
    fun `late publishing is checked now`() {
        val music = usable()
        val plan = plan()
        jdbc.addClearedUntil(music, evidence, owner, "now() - interval '30 minutes'")
        assertCheck(plan, music to RightsBlockReason.EXPIRED, at = Instant.now().minus(1, ChronoUnit.HOURS))
    }

    /** 앱은 권리가 유효한 것만 넣지만, 기록이 없는 트랙이 든 계획도 통과시키지 않는다. */
    @Test
    fun `sound without any record blocks publishing`() {
        val unconfirmed = newTrack(effect("TRANSITION"))
        val planId = UUID.randomUUID()
        transaction.executeWithoutResult {
            jdbc.sql(
                """
                INSERT INTO sound_plans (id, channel_id, content_id, revision_id, plan_no, input_hash, item_count)
                VALUES (?, ?, ?, ?, 1, repeat('a', 64), 1)
                """,
            ).params(planId, channel, draft.content, draft.revision).update()
            jdbc.sql(
                """
                INSERT INTO sound_plan_items (plan_id, channel_id, seq, role, track_id, start_ms, gain_db)
                VALUES (?, ?, 1, 'EFFECT', ?, 0, -12)
                """,
            ).params(planId, channel, unconfirmed).update()
        }
        val blocker = plans.checkPublishable(channel, planId).blockers.single()
        assertEquals(unconfirmed to RightsBlockReason.UNCONFIRMED, blocker.trackId to blocker.reason)
    }

    @Test
    fun `attributions follow the sounds and repeat once`() {
        val music = newTrack().also { clear(it, "attributionText" to "음악: 나") }
        val transition = newTrack(effect("TRANSITION")).also { clear(it, "attributionText" to "효과음: 가") }
        val emphasis = newTrack(effect("EMPHASIS")).also { clear(it, "attributionText" to "음악: 나") }
        // 강조가 전환보다 먼저 나온다
        val early = plan(request.copy(emphasisStartsMs = listOf(1000)))
        assertEquals(listOf(music, emphasis, transition, transition), early.trackIds())
        assertEquals(listOf("음악: 나", "효과음: 가"), assertCheck(early).attributions)
        // 승인 해시에 넣을 권리 기록은 트랙마다 마지막 것 하나다
        assertEquals(listOf(music, emphasis, transition).map(::lastRecordOf), assertCheck(early).rightsRecordIds)

        // 문구는 마지막 기록의 것이다
        clear(emphasis, "attributionText" to "효과음: 다")
        assertEquals(listOf("음악: 나", "효과음: 다", "효과음: 가"), assertCheck(early).attributions)
        assertEquals(listOf(music, emphasis, transition).map(::lastRecordOf), assertCheck(early).rightsRecordIds)
        clear(music)
        assertEquals(listOf("효과음: 다", "효과음: 가"), assertCheck(early).attributions)
    }

    @Test
    fun `publication binds the rendered plan and exact rights records to the credited description`() {
        val silent = plan()
        val noCredits = PublicationAudio.Prepared(silent.id, emptyList(), "본문")
        assertEquals(noCredits, plans.preparePublication(channel, silent.id, "본문"))
        val music = newTrack().also { clear(it, "attributionText" to "작곡가") }
        val transition = newTrack(effect("TRANSITION")).also { clear(it, "attributionText" to "효과음") }
        val emphasis = newTrack(effect("EMPHASIS")).also { clear(it, "attributionText" to "작곡가") }
        val rendered = plan()
        val records = listOf(music, transition, emphasis).map(::lastRecordOf)
        val approved = PublicationAudio.Prepared(rendered.id, records, "본문\n\n작곡가\n효과음")
        assertEquals(approved, plans.preparePublication(channel, rendered.id, "본문"))
        assertEquals(approved.copy(description = "작곡가\n효과음"), plans.preparePublication(channel, rendered.id, ""))
        fun check(id: UUID = rendered.id, text: String = "본문") = plans.recheckPublication(channel, id, text, approved)
        assertEquals(approved, check())
        assertEquals(PublicationAudio.ApprovalChanged, check(text = "수정"))
        assertEquals(PublicationAudio.ApprovalChanged, check(plan(request.copy(narrationLufs = -19)).id))
        clear(music, "attributionText" to "작곡가")
        assertEquals(PublicationAudio.ApprovalChanged, check())
        confirmRights(port, session, transition).audioTrack(201)
        val blocked = check() as PublicationAudio.Blocked
        assertEquals(transition, blocked.blockers.single().trackId)
        assertThrows(ResourceNotFoundException::class.java) {
            plans.recheckPublication(UUID.randomUUID(), rendered.id, "본문", approved)
        }
    }

    @Test
    fun `rights expiring after transaction start block both reuse and publication`() {
        val track = usable()
        val rendered = plan()
        transaction.executeWithoutResult {
            jdbc.sql("SELECT now()").query().singleRow()
            jdbc.addClearedUntil(track, evidence, owner, "statement_timestamp()")
            assertCheck(rendered, track to RightsBlockReason.EXPIRED)
            assertEquals(null, addPlan().music)
        }
    }

    @Test
    fun `scheduled publication blocks at the instant rights expire`() {
        val expiry = Instant.parse("2126-01-01T00:00:00Z")
        val track = newTrack().also { clear(it, "expiresAt" to "$expiry") }
        val rendered = plan()
        val approved = plans.preparePublication(channel, rendered.id, "본문") as PublicationAudio.Prepared
        val result = plans.recheckPublication(channel, rendered.id, "본문", approved, expiry) as PublicationAudio.Blocked
        assertEquals(track, result.blockers.single().trackId)
        assertEquals(RightsBlockReason.EXPIRED, result.blockers.single().reason)
    }

    @Test
    fun `concurrent plans of one content are one plan`() {
        repeat(3) { usable() }
        // 연결 풀(4)보다 많이 부른다
        val all = concurrently(8) { plan() }
        assertEquals(1, all.toSet().size)
        assertSaved(1)
    }

    @Test
    fun `contents take turns with the music`() {
        val tracks = List(3) { usable() }.toSet()
        val drafts = List(3) { newDraft() }
        val chosen = drafts.map { plan(target = it).music?.trackId }
        assertEquals(tracks, chosen.toSet())
        // 모두 쓴 뒤에는 가장 오래전에 쓴 것부터 다시 돈다
        assertEquals(chosen + chosen.take(1), List(4) { plan(target = newDraft()).music?.trackId })
    }

    /** 다시 골랐다면 두 번째 콘텐츠의 음악이 되는 상황이다. 새 revision 이 음악을 바꾸지 않아야 한다. */
    @Test
    fun `new revision keeps the music of its content`() {
        repeat(2) { usable() }
        val first = plan().music?.trackId
        val second = plan(target = newDraft()).music?.trackId
        assertNotEquals(first, second)
        assertEquals(first, plan(target = newDraft()).music?.trackId)

        val revision = addRevision(draft.content, expectedVersion = 2)
        val next = plan(request.copy(durationMs = 31_000), Draft(draft.content, revision))
        assertEquals(first, next.music?.trackId)
        assertEquals(2, next.planNo)
        // 쓰던 음악을 못 쓰게 되면 다른 것을 고른다
        confirmRights(port, session, first!!).audioTrack(201)
        assertEquals(second, plan(request.copy(durationMs = 31_000), Draft(draft.content, revision)).music?.trackId)
    }

    /** 다시 계획해 쓰지 않게 된 음악은 사용한 것으로 세지 않는다. */
    @Test
    fun `only the last plan of another content counts as a use`() {
        val calm = List(2) { usable() }.sortedBy { "$it" }
        usable(music("mood" to "bright"))
        assertEquals(calm[0], plan().music?.trackId)
        plan(request.copy(mood = "bright"))
        assertEquals(calm[0], plan(target = newDraft()).music?.trackId)
        assertEquals(calm[1], plan(target = newDraft()).music?.trackId)
    }

    @Test
    fun `another channel shares neither sounds nor plans`() {
        val mine = usable()
        val plan = plan()
        val other = newChannel(port, session)
        val theirs = newDraft(other)
        assertEquals(null, plan(target = theirs, channel = other).music)

        assertThrows(ResourceNotFoundException::class.java) { plans.checkPublishable(other, plan.id) }
        assertThrows(ResourceNotFoundException::class.java) { plans.checkPublishable(channel, UUID.randomUUID()) }
        listOf(
            { plan(target = theirs) },
            { plan(channel = other) },
            { plan(target = Draft(draft.content, theirs.revision)) },
            // 같은 채널이어도 다른 콘텐츠의 revision 이다
            { plan(target = Draft(draft.content, newDraft().revision)) },
        ).forEach { assertThrows(ResourceNotFoundException::class.java) { it() } }
        assertSaved(1)
        assertEquals(mine, plan().music?.trackId)
    }

    @ParameterizedTest
    @ValueSource(strings = ["sound_plans", "sound_plan_items", "audit_log"])
    fun `failure of any write leaves nothing`(table: String) {
        usable()
        jdbc.whileFailing("INSERT", table, "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { plan() }
        }
        assertSaved(0)
        plan()
        assertSaved(1)
    }

    @Test
    fun `refused plan leaves nothing`() {
        val invalid = assertThrows(UnprocessableRequestException::class.java) { plan(request.copy(durationMs = 0)) }
        assertEquals(true, "durationMs" in invalid.reasons)
        // 부르는 쪽의 트랜잭션 없이는 실행되지 않는다
        assertThrows(IllegalTransactionStateException::class.java) { addPlan() }
        assertSaved(0)
    }

    private fun plan(
        request: SoundPlanRequest = this.request,
        target: Draft = draft,
        channel: UUID = this.channel,
    ): SoundPlan = transaction.execute { addPlan(request, target, channel) }!!

    private fun addPlan(request: SoundPlanRequest = this.request, target: Draft = draft, channel: UUID = this.channel) =
        plans.plan(channel, target.content, target.revision, request, owner.id, traceId = "trace")

    private fun SoundPlan.trackIds() = (listOfNotNull(music) + effects).map { it.trackId }

    /** 막는 트랙과 이유가 [blockers] 뿐인지 순서까지 확인한다. */
    private fun assertCheck(
        plan: SoundPlan,
        vararg blockers: Pair<UUID, RightsBlockReason>,
        at: Instant? = null,
    ): SoundPlanCheck = plans.checkPublishable(channel, plan.id, at).also { check ->
        assertEquals(blockers.toList(), check.blockers.map { it.trackId to it.reason })
    }

    /** 아직 권리를 확인하지 않은 트랙. */
    private fun newTrack(fields: Map<String, Any?> = music(), durationMs: Int = durationOf(fields)): UUID {
        val asset = jdbc.addAsset(channel, durationMs = durationMs)
        return createAudioTrack(port, session, channel, asset, fields).audioTrack(201).trackId
    }

    private fun durationOf(fields: Map<String, Any?>) = if (fields["kind"] == "MUSIC") 60_000 else 500

    private fun clear(track: UUID, vararg changes: Pair<String, Any?>) {
        confirmRights(port, session, track, cleared(evidence, *changes)).audioTrack(201)
    }

    private fun usable(fields: Map<String, Any?> = music(), durationMs: Int = durationOf(fields)): UUID =
        newTrack(fields, durationMs).also { clear(it) }

    private fun newDraft(channel: UUID = this.channel): Draft {
        val content = newContent(port, session, newTopic(port, session, channel))
        return Draft(content, addRevision(content, expectedVersion = 1, channel))
    }

    private fun addRevision(content: UUID, expectedVersion: Int, channel: UUID = this.channel): UUID {
        val revised = sampleDraft.withScene(0) { copy(caption = "$caption $expectedVersion") }
        return transaction.execute {
            contents.addRevision(channel, content, expectedVersion, revised, owner.id, traceId = "trace")
        }!!.currentRevision!!.id
    }

    private fun assetOf(track: UUID): UUID =
        jdbc.sql("SELECT asset_id FROM audio_tracks WHERE id = ?").param(track).query(UUID::class.java).single()

    private fun lastRecordOf(track: UUID): UUID =
        jdbc.sql("SELECT id FROM audio_track_rights WHERE track_id = ? ORDER BY seq DESC LIMIT 1")
            .param(track).query(UUID::class.java).single()

    private fun expiryOf(track: UUID): Instant =
        jdbc.sql("SELECT expires_at FROM audio_track_rights WHERE track_id = ? ORDER BY seq DESC LIMIT 1")
            .param(track).query(OffsetDateTime::class.java).single().toInstant()

    /** [draft] 의 콘텐츠에 커밋된 계획. 계획마다 감사 기록이 하나씩 있다. */
    private fun assertSaved(count: Int) {
        assertEquals(count, jdbc.count("sound_plans WHERE content_id = ?", draft.content))
        val audits = "audit_log a JOIN sound_plans p ON p.id = a.entity_id WHERE p.content_id = ?"
        assertEquals(count, jdbc.count(audits, draft.content))
    }
}

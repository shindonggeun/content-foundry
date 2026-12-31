package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.NarrationPlanRejectedException
import foundry.domainlayer.speech.domain.model.NarrationProblem
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.global.error.ApprovalStaleException
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.count
import foundry.support.insertDecision
import foundry.support.randomSlug
import foundry.support.request
import foundry.support.whileFailing
import foundry.support.withScene
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 승인한 대본의 줄 계획. DB 제약은 [NarrationTablesPostgresTest] 가 본다. */
@PostgresApiTest
class NarrationPlanPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val settings: ProductionSettingsService,
    private val tracks: NarrationTrackStore,
    private val plans: NarrationPlanService,
    private val timings: NarrationTimingService,
) {
    private val draft = RevisionDraft(
        "제목",
        listOf(
            SceneDraft(5000, narration = "API를 부릅니다\n답이 옵니다", caption = "API 호출\n응답"),
            SceneDraft(5000, narration = "끝입니다", caption = "끝"),
        ),
    )
    private lateinit var owner: TestUser
    private lateinit var actor: Actor
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript

    @BeforeEach
    fun createScript() {
        owner = jdbc.addUser(passwords)
        actor = Actor(owner.id, owner.loginId, admin = false)
        channel = newChannel()
        changeVoice("fake-ko")
        script = ReviewedScript(beans, actor, channel)
    }

    @Test
    fun `an approved script is planned once`() {
        val (revision, approval) = approve(draft)
        val track = plan(revision)
        assertEquals(Triple(revision.id, approval, "fake-ko"), Triple(track.revisionId, track.scriptApprovalId, track.voiceId))
        assertNull(track.dictionaryVersion)
        assertEquals(listOf(1, 2, 3), track.lines.map { it.lineNo })
        assertEquals(listOf("API 호출", "응답", "끝"), track.lines.map { it.displayText })
        assertEquals(listOf("API를 부릅니다", "답이 옵니다", "끝입니다"), track.lines.map { it.spokenText })

        assertEquals(track, plan(revision))
        assertTracks(1)
        assertEquals(track, tracks.find(channel, track.id))
        assertNull(tracks.find(newChannel(), track.id))
    }

    /** 같은 대본을 다시 승인하면 앞 승인의 계획을 쓰지 않는다. 음성은 모두 다시 쓴다. */
    @Test
    fun `approving again needs a new plan with the same lines`() {
        val (revision, _) = approve(draft)
        val before = plan(revision)
        val approval = script.decide(revision)
        val after = plan(revision)
        assertEquals(approval, after.scriptApprovalId)
        assertNotEquals(before.id, after.id)
        assertEquals(before.lines, after.lines)
    }

    /** P3-36. 검수를 지난 대본을 고치지 않고 다시 승인하면 그 승인의 방식을 따른다. 앞의 트랙은 되살아나지 않는다. */
    @Test
    fun `approving again with another voice makes a plan of its own`() {
        val (revision, _) = approve(draft)
        val before = plan(revision)
        fun assertOutdated() = assertThrows(ApprovalStaleException::class.java) { timings.time(channel, before.id) }

        script.reapproveWithOtherVoice(revision)
        assertThrows(NarrationPlanRejectedException::class.java) { plan(revision) }
        assertOutdated()
        assertTracks(1)

        // 처음의 방식과 음색으로 돌아와도 새 승인이라 새 트랙이다
        val approval = script.reapproveWithOtherVoice(revision)
        val after = plan(revision)
        assertEquals(approval to "fake-ko", after.scriptApprovalId to after.voiceId)
        assertNotEquals(before.id, after.id)
        assertEquals(before.lines, after.lines)
        assertOutdated()
        assertTracks(2)
    }

    /** 뒤의 요청은 앞의 것이 끝나기를 기다린다. 앞의 것이 커밋하면 그 트랙을, 취소하면 자기 트랙을 돌려준다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `plans at the same time end in one track`(committed: Boolean) {
        val (revision, _) = approve(draft)
        lateinit var second: CompletableFuture<NarrationTrack>
        val first = transactions.execute { status ->
            plan(revision).also {
                second = CompletableFuture.supplyAsync { plan(revision) }
                // 이 트랜잭션의 연결로 물어야 하므로 스레드를 바꾸지 않는다
                await().atMost(Duration.ofSeconds(20)).pollInSameThread().until {
                    jdbc.count("pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))") > 0
                }
                if (!committed) status.setRollbackOnly()
            }
        }
        assertEquals(committed, first == second.get(20, TimeUnit.SECONDS))
        assertTracks(1)
    }

    @Test
    fun `a failed plan leaves nothing and the next one succeeds`() {
        val (revision, _) = approve(draft)
        jdbc.whileFailing("INSERT", "narration_track_lines", "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { plan(revision) }
        }
        assertTracks(0)
        plan(revision)
        assertTracks(1)
    }

    @Test
    fun `editing one line changes only its key`() {
        val before = plan(approve(draft).first)
        val after = plan(approve(draft.withScene(0) { copy(narration = "API를 부릅니다\n답이 늦습니다") }).first)
        assertEquals(listOf(true, false, true), before.lines.zip(after.lines).map { (a, b) -> a.lineKey == b.lineKey })
        // 화면 문구만 고치면 음성은 모두 그대로다
        val display = plan(approve(draft.withScene(1) { copy(caption = "마침") }).first)
        assertEquals(before.lines.map { it.lineKey }, display.lines.map { it.lineKey })
        assertEquals(3, setOf(before.id, after.id, display.id).size)
    }

    @Test
    fun `a new dictionary makes a new track only when it changes a line`() {
        val (revision, _) = approve(draft)
        val before = plan(revision)
        dictionary(0, "API" to "에이피아이")
        val first = plan(revision)
        assertEquals(1, first.dictionaryVersion)
        assertEquals("에이피아이를 부릅니다", first.lines.first().spokenText)
        assertEquals("API를 부릅니다", first.lines.first().narrationText)
        assertEquals(before.lines.drop(1), first.lines.drop(1))
        assertNotEquals(before.lines.first().lineKey, first.lines.first().lineKey)
        assertEquals(before, tracks.find(channel, before.id), "앞의 계획은 그대로다")

        // 이 대본에 없는 표기만 더했으면 앞의 트랙과 그 사전 버전을 그대로 쓴다
        dictionary(1, "API" to "에이피아이", "Kafka" to "카프카")
        assertEquals(first, plan(revision))
        assertEquals(1, tracks.find(channel, first.id)?.dictionaryVersion)
        assertTracks(2)
    }

    /** 승인한 뒤 채널 설정을 바꿔도 승인에 적힌 음성 방식과 음색을 쓴다. */
    @Test
    fun `the voice comes from the approval`() {
        val (revision, _) = approve(draft)
        changeVoice(null, VoiceSource.SCENE_VIDEO)
        assertEquals("fake-ko", plan(revision).voiceId)

        // 설정을 적지 않던 때의 승인도 지금 설정으로 채우지 않는다
        changeVoice("fake-ko", VoiceSource.APP_SPEECH)
        val legacy = edit(draft)
        decide(legacy, no = 1, "APPROVE")
        assertStale(channel, legacy.id)
        assertTracks(1)
    }

    /** P3-35. 앱이 음성을 만들지 않는 승인은 음색이 적혀 있어도 계획하지 않는다. */
    @Test
    fun `scripts voiced by their scene videos are not planned`() {
        fun assertRejected(revision: RevisionSummary, reason: String) {
            val rejected = assertThrows(NarrationPlanRejectedException::class.java) { plan(revision) }
            assertEquals(listOf(NarrationProblem(null, null, reason)), rejected.problems)
        }
        val source = "승인한 음성 방식이 장면 영상의 목소리입니다"
        changeVoice(null)
        assertRejected(approve(draft).first, source)
        changeVoice("fake-ko", VoiceSource.SCENE_VIDEO)
        assertRejected(approve(draft).first, source)

        // 음색 없는 앱 음성은 앱으로 승인할 수 없어 SQL 로 넣는다
        changeVoice(null, VoiceSource.APP_SPEECH)
        val silent = edit(draft)
        decide(silent, no = 1, "APPROVE", jdbc.approvedSettings(channel) + ("voice_source" to "APP_SPEECH"))
        assertRejected(silent, "승인에 음색이 없습니다")
        assertTracks(0)
    }

    @Test
    fun `only the effective approval of the channel is planned`() {
        val undecided = edit(draft)
        assertStale(channel, undecided.id)
        val rejected = edit(draft)
        script.decide(rejected, ApprovalDecision.REJECT)
        assertStale(channel, rejected.id)

        val (replaced, _) = approve(draft)
        val (current, _) = approve(draft)
        assertStale(channel, replaced.id)
        // 다른 채널의 것과 없는 것이 같다
        assertStale(newChannel(), current.id)
        assertStale(channel, UUID.randomUUID())
        assertTracks(0)

        plan(current)
        decide(current, no = 2, "REJECT")
        assertStale(channel, current.id)
        assertTracks(1)
    }

    @Test
    fun `a script that cannot be split leaves no row`() {
        val wide = "가".repeat(23)
        val (revision, _) = approve(draft.withScene(0) { copy(caption = "$wide\n응답") }.withScene(1) { copy(caption = wide) })
        val rejected = assertThrows(NarrationPlanRejectedException::class.java) { plan(revision) }
        assertEquals(listOf(1 to 1, 2 to 1), rejected.problems.map { it.sceneSeq to it.lineNo })
        assertTracks(0)
    }

    private fun plan(revision: RevisionSummary): NarrationTrack = plans.plan(channel, revision.id)

    /** 내용이 같으면 새 revision 이 생기지 않아 제목을 매번 바꾼다. */
    private fun edit(draft: RevisionDraft): RevisionSummary = script.edit(draft.copy(title = "제목 ${UUID.randomUUID()}"))

    private fun approve(draft: RevisionDraft): Pair<RevisionSummary, UUID> = edit(draft).let { it to script.decide(it) }

    private fun decide(revision: RevisionSummary, no: Int, decision: String, settings: Map<String, Any?> = emptyMap()) =
        jdbc.insertDecision(
            channel, revision.id, revision.revisionNo, scriptSubjectHash(revision, evidenceApprovalId = null), no, decision, owner.id, settings,
        )

    private fun assertStale(channel: UUID, revision: UUID) {
        assertThrows(ApprovalStaleException::class.java) { plans.plan(channel, revision) }
    }

    /** 채널의 트랙과, 트랙마다 세 줄. */
    private fun assertTracks(count: Int) {
        assertEquals(count, jdbc.count("narration_tracks WHERE channel_id = ?", channel))
        assertEquals(count * 3, jdbc.count("narration_track_lines WHERE channel_id = ?", channel))
    }

    /** 편집 API 로 저장한다(P3-30). */
    private fun dictionary(expected: Int, vararg entries: Pair<String, String>) {
        val body = mapOf("entries" to entries.map { (written, spoken) -> mapOf("written" to written, "spoken" to spoken) })
        val saved = request(
            port, "PUT", "/api/v1/channels/$channel/pronunciation-dictionary", *owner.openSession(port).headers,
            "If-Match", "\"$expected\"", body = Contracts.json.writeValueAsString(body),
        )
        assertEquals(200, saved.statusCode(), saved.body())
    }

    /** [source] 를 주지 않으면 고른 방식을 그대로 둔다. */
    private fun changeVoice(voiceId: String?, source: VoiceSource? = null) {
        val current = settings.get(actor, channel)
        val values = current.values.copy(voiceId = voiceId, chosenVoiceSource = source)
        settings.save(actor, channel, current.version, values, "trace")
    }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
        jdbc.addMember(it, owner, "OWNER")
    }
}

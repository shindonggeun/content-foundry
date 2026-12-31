package foundry.domainlayer.speech.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.budget.application.service.Reservation
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.application.port.out.NarrationLineStore
import foundry.domainlayer.speech.application.service.PronunciationDictionaryService
import foundry.domainlayer.speech.domain.model.NarrationRecording
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.domainlayer.speech.domain.model.narrationJobId
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestAccount
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.approvedSettings
import foundry.support.assertError
import foundry.support.count
import foundry.support.insertDecision
import foundry.support.json
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.setContentState
import foundry.support.startApi
import foundry.support.whileFailing
import foundry.support.whileLocked
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** P3-27. 승인한 대본의 음성을 문구마다 만드는 작업의 접수. 접수한 작업의 실행은 `NarrationLineKafkaTest` 가 본다. */
@PostgresApiTest
@TestPropertySource(properties = ["foundry.narration.jobs-enabled=true"])
class NarrationJobApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val settings: ProductionSettingsService,
    private val settingsStore: ProductionSettingsStore,
    private val dictionaries: PronunciationDictionaryService,
    private val lines: NarrationLineStore,
    private val pauses: ProductionPauseStore,
    private val ledger: BudgetLedger,
) {
    /** 네 줄이고 첫 줄과 셋째 줄이 같은 문구다. 작업은 셋이다. */
    private val draft = RevisionDraft(
        "제목",
        listOf(
            SceneDraft(5000, narration = "API를 부릅니다\n답이 옵니다", caption = "API 호출\n응답"),
            SceneDraft(5000, narration = "API를 부릅니다\n끝입니다", caption = "다시 호출\n끝"),
        ),
    )
    private val texts = listOf("API를 부릅니다", "답이 옵니다", "끝입니다")
    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript
    private lateinit var account: TestAccount

    @BeforeEach
    fun createScript() {
        val admin = jdbc.addUser(passwords, admin = true).openSession(port)
        channel = newChannel(port, admin)
        jdbc.addMember(channel, owner, "OWNER")
        session = owner.openSession(port)
        useVoice()
        script = ReviewedScript(beans, actor, channel)
        account = payer()
    }

    @Test
    fun `each text gets one job however often it is asked`() {
        val (revision, approval) = approve()
        val key = randomKey()
        val first = start(revision, key)
        val accepted = first.json(ACCEPTED, 202)
        assertEquals(emptyList<String>(), first.headers().allValues("Location"))
        assertEquals(4 to 0, accepted["lineCount"].asInt() to accepted["readyCount"].asInt())
        assertEquals(texts.map { jobId(approval, it) }, accepted.jobs())
        assertTrue(accepted["jobs"].values().all { it["created"].asBoolean() && it["status"].asString() == "READY" })
        assertRows(tracks = 1, jobs = 3)
        for ((lineNo, job) in accepted.jobs().zip(listOf(1, 2, 4)) { job, line -> line to job }) {
            val row = row(job)
            assertEquals(
                mapOf(
                    "trackId" to accepted["trackId"].asString(), "lineNo" to "$lineNo", "accountId" to "${account.id}",
                    "round" to "0", "scriptApprovalId" to "$approval",
                ),
                row["input"].properties().associate { it.key to it.value.asString() },
            )
            assertEquals(
                listOf("NARRATION_LINE", "REVISION", "${revision.id}", "$approval"),
                listOf("type", "subject_type", "revision_id", "script_approval_id").map { row[it].asString() },
            )
            val command = "outbox_events WHERE job_id = ? AND event_type = 'NARRATION_LINE_REQUESTED' AND topic_suffix = 'job.speech.v1'"
            assertEquals(1, jdbc.count(command, job))
        }
        val shown = accepted["jobs"][0]["statusUrl"].asString()
        assertEquals("/api/v1/jobs/${accepted.jobs()[0]}", shown)
        request(port, "GET", shown, *session.headers).json("Job")

        assertEquals(first.body(), start(revision, key).body())
        val again = start(revision).json(ACCEPTED, 202)
        assertEquals(accepted["trackId"], again["trackId"])
        assertEquals(accepted.jobs(), again.jobs())
        assertTrue(again["jobs"].values().none { it["created"].asBoolean() })
        assertRows(tracks = 1, jobs = 3)

        // 같은 키를 다른 대본에 쓸 수 없다
        val (next, _) = approve(draft.copy(title = "다음 제목"))
        assertError(409, "IDEMPOTENCY_CONFLICT", start(next, key))
        assertRows(tracks = 1, jobs = 3)
    }

    /** 셋을 콘텐츠 잠금에서 기다리게 한 뒤 풀어 준다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `requests at once make each job once`(sameKey: Boolean) {
        val (revision, approval) = approve()
        val key = randomKey()
        val results = Executors.newFixedThreadPool(3).use { pool ->
            jdbc.whileLocked(script.content) { waiting ->
                List(3) { pool.submit(Callable { start(revision, if (sameKey) key else randomKey()) }) }.also { waiting(3) }
            }.map { it.get().json(ACCEPTED, 202) }
        }
        results.forEach { assertEquals(texts.map { jobId(approval, it) }, it.jobs()) }
        assertEquals(if (sameKey) 3 else 1, results.count { it["jobs"][0]["created"].asBoolean() })
        assertRows(tracks = 1, jobs = 3)
    }

    /** 하나라도 넣지 못하면 앞에 넣은 것까지 되돌린다. 같은 키로 다시 보낼 수 있다. */
    @Test
    fun `a failure in the middle leaves nothing`() {
        val (revision, _) = approve()
        val key = randomKey()
        jdbc.whileFailing("INSERT", "jobs", "NEW.channel_id = '$channel' AND NEW.input ->> 'lineNo' = '4'") {
            assertError(500, "INTERNAL_ERROR", start(revision, key))
        }
        assertRows(tracks = 0, jobs = 0)
        assertEquals(3, start(revision, key).json(ACCEPTED, 202).jobs().size)
        assertRows(tracks = 1, jobs = 3)
    }

    @Test
    fun `texts that already have a voice need no job`() {
        saveVoice(texts[0])
        val (revision, approval) = approve()
        val partly = start(revision).json(ACCEPTED, 202)
        // 같은 문구인 두 줄이 음성 하나를 쓴다
        assertEquals(4 to 2, partly["lineCount"].asInt() to partly["readyCount"].asInt())
        assertEquals(texts.drop(1).map { jobId(approval, it) }, partly.jobs())
        assertRows(tracks = 1, jobs = 2)

        texts.drop(1).forEach(::saveVoice)
        val all = start(revision).json(ACCEPTED, 202)
        assertEquals(4 to 0, all["readyCount"].asInt() to all["jobs"].size())
        assertRows(tracks = 1, jobs = 2)
    }

    enum class Left(val replaced: Boolean) {
        CANCELLED(true), NEVER_ASKED(true), RELEASED(true),
        SUBMITTED(false), SETTLED(false), UNKNOWN(false), RECONCILING(false), READY(false), SUCCEEDED(false), BLOCKED(false),
    }

    /** 산 음성이 앞 작업에만 이어져 있을 수 있으면 새 작업을 만들지 않는다. 만들면 다시 산다. */
    @ParameterizedTest
    @EnumSource(Left::class)
    fun `only a cancelled job or one that bought nothing is replaced`(left: Left) {
        val (revision, approval) = approve()
        val (first, second, third) = start(revision).json(ACCEPTED, 202).jobs()
        val status = when (left) {
            Left.CANCELLED -> "CANCELLED"
            Left.RECONCILING -> "NEEDS_RECONCILIATION"
            Left.READY, Left.SUCCEEDED, Left.BLOCKED -> left.name
            else -> "FAILED"
        }
        if (left == Left.CANCELLED) cancel(second) else setStatus(second, status)
        when (left) {
            Left.RELEASED -> ledger.release(reserve(second), Instant.now())
            Left.SUBMITTED, Left.SETTLED, Left.UNKNOWN -> submitted(second, left)
            else -> Unit
        }

        val again = start(revision).json(ACCEPTED, 202)
        val expected = if (left.replaced) jobId(approval, texts[1], round = 1) else second
        assertEquals(listOf(first, expected, third), again.jobs())
        val shown = again["jobs"][1]
        assertEquals(left.replaced to (if (left.replaced) "READY" else status), shown["created"].asBoolean() to shown["status"].asString())
        assertRows(tracks = 1, jobs = if (left.replaced) 4 else 3)
        assertEquals(status, row(second)["status"].asString())
        if (!left.replaced) return

        // 새 작업이 마지막이다. 그것도 취소하면 다시 만든다
        assertEquals("1", row(expected)["input"]["round"].asString())
        assertEquals(again.jobs(), start(revision).json(ACCEPTED, 202).jobs())
        cancel(expected)
        assertEquals(jobId(approval, texts[1], round = 2), start(revision).json(ACCEPTED, 202).jobs()[1])
        assertRows(tracks = 1, jobs = 5)
    }

    /** 새 작업으로 대신한 실패를 OWNER 가 다시 열어 산 경우다. 마지막 작업을 취소해도 그것을 대조한다. */
    @ParameterizedTest
    @ValueSource(strings = ["READY", "NEEDS_RECONCILIATION"])
    fun `a replaced job that was opened again is not replaced`(status: String) {
        val (revision, _) = approve()
        val opened = start(revision).json(ACCEPTED, 202).jobs().first()
        setStatus(opened, "FAILED")
        val replacing = start(revision).json(ACCEPTED, 202).jobs().first()
        assertFalse(opened == replacing)
        cancel(replacing)
        setStatus(opened, status)
        val again = start(revision).json(ACCEPTED, 202)["jobs"][0]
        assertEquals(
            listOf("$opened", status, "false"), listOf("jobId", "status", "created").map { again[it].asString() },
        )
        assertRows(tracks = 1, jobs = 4)
    }

    /** 고정한 계정을 끈 작업은 사지 않고 실패한다. 새 작업은 그때 켜진 계정을 쓴다. */
    @Test
    fun `a new job takes the account that is enabled now`() {
        val (revision, _) = approve()
        val failed = start(revision).json(ACCEPTED, 202).jobs().onEach { setStatus(it, "FAILED") }
        disable(account)
        assertAccountRefused("켜진 공급사 계정이 없습니다", start(revision))
        // 지난달의 한도도 이어지면 쓴다. 다음 기간은 예약할 때 연다
        val next = payer(at = Instant.now() - Duration.ofDays(40))
        val again = start(revision).json(ACCEPTED, 202).jobs()
        assertEquals(3, (again - failed.toSet()).size)
        assertEquals(setOf("${next.id}"), again.map { row(it)["input"]["accountId"].asString() }.toSet())
        assertEquals(1, next.periods(PeriodUnit.MONTH).size)
        assertRows(tracks = 1, jobs = 6)
    }

    /** 사전이 바뀌면 트랙은 새로 생기지만, 읽는 문구가 그대로인 줄은 같은 작업이다. */
    @Test
    fun `a new dictionary asks only for the text it changes`() {
        val (revision, approval) = approve()
        val before = start(revision).json(ACCEPTED, 202)
        dictionaries.save(actor, channel, 0, PronunciationDictionary(mapOf("API" to "에이피아이")), "trace")
        val after = start(revision).json(ACCEPTED, 202)
        assertFalse(before["trackId"] == after["trackId"])
        assertEquals(listOf(jobId(approval, "에이피아이를 부릅니다")) + before.jobs().drop(1), after.jobs())
        assertEquals(listOf(true, false, false), after["jobs"].values().map { it["created"].asBoolean() })
        assertRows(tracks = 2, jobs = 4)
    }

    @Test
    fun `another approval of the same script asks again`() {
        val (revision, _) = approve()
        val before = start(revision).json(ACCEPTED, 202).jobs()
        val approval = script.decide(revision)
        val after = start(revision).json(ACCEPTED, 202)
        assertEquals(texts.map { jobId(approval, it) }, after.jobs())
        assertTrue(after.jobs().none { it in before })
        assertRows(tracks = 2, jobs = 6)
    }

    enum class Closed { GLOBAL, CHANNEL, PROVIDER, NO_ACCOUNT }

    /** 새 작업이 필요할 때만 정지와 계정을 본다. */
    @ParameterizedTest
    @EnumSource(Closed::class)
    fun `pauses and accounts matter only when a job is needed`(closed: Closed) {
        val (revision, _) = approve()
        whileClosed(closed) {
            val refused = start(revision)
            if (closed == Closed.NO_ACCOUNT) {
                assertAccountRefused("켜진 공급사 계정이 없습니다", refused)
            } else {
                assertError(409, "JOB_STATE_CONFLICT", refused)
            }
            assertRows(tracks = 0, jobs = 0)
        }
        val accepted = start(revision).json(ACCEPTED, 202).jobs()
        whileClosed(closed) { assertEquals(accepted, start(revision).json(ACCEPTED, 202).jobs()) }
        texts.forEach(::saveVoice)
        whileClosed(closed) { assertEquals(4, start(revision).json(ACCEPTED, 202)["readyCount"].asInt()) }
        assertRows(tracks = 1, jobs = 3)
    }

    /** 설정을 적지 않은 API 로 확인한다. 끄기 전에 접수한 것은 그대로 답한다. */
    @Test
    fun `api without the setting makes no new job`() {
        val (revision, _) = approve()
        val key = randomKey()
        val accepted = start(revision, key)
        val jobs = accepted.json(ACCEPTED, 202).jobs()
        startApi { off ->
            fun ask(key: String = randomKey()) = start(revision, key, port = off.apiPort)
            assertEquals(accepted.body(), ask(key).body())
            assertEquals(jobs, ask().json(ACCEPTED, 202).jobs())

            cancel(jobs.first())
            val refused = ask()
            assertError(409, "JOB_STATE_CONFLICT", refused)
            assertTrue("접수가 꺼져 있습니다" in refused.body(), refused.body())
            assertRows(tracks = 1, jobs = 3)
            assertEquals(accepted.body(), ask(key).body())

            // 음성이 모두 있으면 만들 작업이 없다
            texts.forEach(::saveVoice)
            assertEquals(4, ask().json(ACCEPTED, 202)["readyCount"].asInt())
            val (next, _) = approve(draft.withScene(1) { copy(narration = "API를 부릅니다\n정말 끝입니다") })
            assertError(409, "JOB_STATE_CONFLICT", start(next, port = off.apiPort))
            assertRows(tracks = 1, jobs = 3)
        }
    }

    @Test
    fun `the account, its price and its limit must be ready`() {
        val (revision, _) = approve()
        val second = payer(alone = false)
        assertAccountRefused("켜진 공급사 계정이 둘 이상이라 하나로 정할 수 없습니다", start(revision))
        disable(second)
        try {
            priceFromNow(cash = true)
            assertAccountRefused("현금이 드는 가격이라 쓸 수 없습니다", start(revision))
        } finally {
            // 다른 시험도 이 모델의 가격을 쓴다
            priceFromNow(cash = false)
        }
        assertRows(tracks = 0, jobs = 0)
        start(revision).json(ACCEPTED, 202)
    }

    @Test
    fun `only editors ask about the current approved script`() {
        val revision = edit(draft)
        assertError(409, "APPROVAL_STALE", start(revision))
        script.decide(revision)
        assertError(409, "VERSION_CONFLICT", start(revision, version = script.version - 1))

        val viewer = jdbc.addUser(passwords)
        jdbc.addMember(channel, viewer, "VIEWER")
        assertError(403, "CHANNEL_ACCESS_DENIED", start(revision, who = viewer.openSession(port)))
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        assertError(404, "RESOURCE_NOT_FOUND", start(revision, who = stranger))
        assertError(404, "RESOURCE_NOT_FOUND", start(UUID.randomUUID()))

        val (next, _) = approve(draft.copy(title = "다음 제목"))
        assertError(409, "APPROVAL_STALE", start(revision))
        jdbc.setContentState(script.content, ContentState.RENDER_READY)
        assertError(409, "CONTENT_STATE_CONFLICT", start(next))
        assertRows(tracks = 0, jobs = 0)

        jdbc.setContentState(script.content, ContentState.ASSETS_PENDING)
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        start(next, who = editor.openSession(port)).json(ACCEPTED, 202)
    }

    @ParameterizedTest
    @ValueSource(strings = ["contents", "channels"])
    fun `nothing is made for what is archived`(kind: String) {
        val (revision, _) = approve()
        val target = if (kind == "contents") script.content else channel
        fun archive(method: String) =
            assertEquals(204, request(port, method, "/api/v1/$kind/$target/archive", *session.headers).statusCode())
        // 콘텐츠를 보관하면 버전이 오른다
        fun ask() = start(
            revision, version = jdbc.sql("SELECT version FROM contents WHERE id = ?").param(script.content).query(Int::class.java).single(),
        )
        archive("PUT")
        assertError(409, "CONTENT_STATE_CONFLICT", ask())
        assertRows(tracks = 0, jobs = 0)
        archive("DELETE")
        val made = ask().json(ACCEPTED, 202).jobs()
        // 만들 작업이 없어도 거절한다. 끝나지 않은 작업이 있으면 보관할 수 없다
        texts.forEach(::saveVoice)
        made.forEach { setStatus(it, "SUCCEEDED") }
        assertEquals(4, ask().json(ACCEPTED, 202)["readyCount"].asInt())
        archive("PUT")
        assertError(409, "CONTENT_STATE_CONFLICT", ask())
    }

    /** 음색이 적혀 있어도 장면 영상의 목소리를 쓰는 승인이면 만들지 않는다. */
    @Test
    fun `an approval that uses the voice of its videos is refused`() {
        useVoice(source = VoiceSource.SCENE_VIDEO)
        val (revision, _) = approve()
        assertError(422, "UNPROCESSABLE_REQUEST", start(revision), "revisionId")
        assertRows(tracks = 0, jobs = 0)
    }

    /** 대본 승인은 유료 호출의 승인이 아니다. 계정과 무료 한도가 있어도 만들지 않는다. */
    @Test
    fun `a voice of a real provider is refused even with an account`() {
        TestAccount(jdbc, SourceMode.OFFICIAL_API, provider = "GOOGLE", model = "chirp3-hd").apply {
            price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
            pool("1000", unit = UsageUnit.CHARACTERS, at = Instant.now())
            leaveAlone()
        }
        // 제작 설정과 승인은 아직 가짜 음색만 받아 저장소와 SQL 로 넣는다
        val current = checkNotNull(settingsStore.findCurrent(channel))
        val real = current.values.copy(voiceId = "chirp3-hd-kore", chosenVoiceSource = VoiceSource.APP_SPEECH)
        settingsStore.insert(channel, current.version + 1, real, owner.id)
        val revision = edit(draft)
        jdbc.insertDecision(
            channel, revision.id, revision.revisionNo, scriptSubjectHash(revision, evidenceApprovalId = null), no = 1, "APPROVE",
            owner.id, jdbc.approvedSettings(channel) + ("voice_source" to real.chosenVoiceSource?.name),
        )
        jdbc.setContentState(script.content, ContentState.ASSETS_PENDING)
        assertError(422, "UNPROCESSABLE_REQUEST", start(revision), "revisionId")
        assertRows(tracks = 0, jobs = 0)
    }

    /** 자리는 0부터 센다. 찾은 것을 모두 담고, 한 자리의 사유가 여럿이면 잇는다. */
    @Test
    fun `every place that cannot be read is named`() {
        val wide = "가".repeat(23)
        val (revision, _) = approve(
            draft.withScene(0) { copy(caption = "$wide\n응답", narration = "하나\n!!") }
                .withScene(1) { copy(caption = "하나\n둘\n셋", narration = "하나\n둘") },
        )
        val refused = start(revision)
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "/scenes/0/lines/0", "/scenes/0/lines/1", "/scenes/1")
        assertRows(tracks = 0, jobs = 0)

        val (both, _) = approve(draft.withScene(1) { copy(caption = "$wide\n끝", narration = "!!\n끝입니다") })
        val details = Contracts.json.readTree(start(both).also { assertError(422, "UNPROCESSABLE_REQUEST", it, "/scenes/1/lines/0") }.body())
        val reason = details["details"][0]["reason"].asString()
        assertTrue("22자" in reason && "읽을 글자" in reason, reason)
    }

    @Test
    fun `the request has a version, a key and no body`() {
        val (revision, _) = approve()
        val path = path(revision.id)
        val version = arrayOf("If-Match", "\"${script.version}\"")
        val key = arrayOf("Idempotency-Key", randomKey())
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, *key), "If-Match")
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, *version), "Idempotency-Key")
        assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *session.headers, *version, *key, body = "{}"), "")
        assertRows(tracks = 0, jobs = 0)
    }

    private fun path(revision: UUID) = "/api/v1/revisions/$revision/narration-jobs"

    private fun start(
        revision: UUID, key: String = randomKey(), version: Int = script.version, who: TestSession = session, port: Int = this.port,
    ): HttpResponse<String> =
        request(port, "POST", path(revision), *who.headers, "If-Match", "\"$version\"", "Idempotency-Key", key)

    private fun start(
        revision: RevisionSummary, key: String = randomKey(), version: Int = script.version, who: TestSession = session,
        port: Int = this.port,
    ) = start(revision.id, key, version, who, port)

    private fun edit(draft: RevisionDraft): RevisionSummary = script.edit(draft)

    private fun approve(draft: RevisionDraft = this.draft): Pair<RevisionSummary, UUID> = edit(draft).let { it to script.decide(it) }

    private fun JsonNode.jobs(): List<UUID> = this["jobs"].values().map { UUID.fromString(it["jobId"].asString()) }

    private fun jobId(approval: UUID, text: String, round: Int = 0) = narrationJobId(channel, approval, VOICE.lineKey(text), round)

    private fun row(job: UUID): JsonNode = Contracts.json.readTree(
        jdbc.sql("SELECT to_jsonb(j) FROM jobs j WHERE id = ?").param(job).query(String::class.java).single(),
    )

    /** 작업마다 명령과 감사가 하나씩이다. */
    private fun assertRows(tracks: Int, jobs: Int) = assertEquals(
        listOf(tracks, jobs, jobs, jobs),
        listOf(
            "narration_tracks WHERE channel_id = ?", "jobs WHERE channel_id = ?",
            "outbox_events WHERE channel_id = ? AND event_type = 'NARRATION_LINE_REQUESTED'",
            "audit_log WHERE channel_id = ? AND action = 'JOB_REQUESTED'",
        ).map { jdbc.count(it, channel) },
    )

    private fun assertAccountRefused(reason: String, response: HttpResponse<String>) {
        assertError(422, "UNPROCESSABLE_REQUEST", response, "/providerAccount")
        assertTrue(reason in response.body(), response.body())
    }

    private fun useVoice(source: VoiceSource? = null) {
        val current = settings.get(actor, channel)
        settings.save(actor, channel, current.version, current.values.copy(voiceId = VOICE.id, chosenVoiceSource = source), "trace")
    }

    /** 가짜 음색의 계정과 무료 가격, [at] 이 속한 달의 한도. */
    private fun payer(at: Instant = Instant.now(), alone: Boolean = true) = TestAccount(jdbc, model = VOICE.model).also {
        it.price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
        it.pool("1000", unit = UsageUnit.CHARACTERS, at = at)
        if (alone) it.leaveAlone()
    }

    private fun disable(account: TestAccount, disabled: Boolean = true) {
        jdbc.sql("UPDATE provider_accounts SET enabled = ? WHERE id = ?").params(!disabled, account.id).update()
    }

    private fun priceFromNow(cash: Boolean) {
        jdbc.sql(
            """
            INSERT INTO provider_price_versions
                (id, provider, model, capability, unit, cash_free, price_per_unit, currency, effective_at, checked_at)
            VALUES (?, 'FAKE', 'fake', 'SPEECH', 'CHARACTERS', ?, CASE WHEN ? THEN 0.04 END, CASE WHEN ? THEN 'USD' END,
                    clock_timestamp(), clock_timestamp())
            """,
        ).params(UUID.randomUUID(), !cash, cash, cash).update()
    }

    private fun whileClosed(closed: Closed, check: () -> Unit) {
        val pause = when (closed) {
            Closed.GLOBAL -> ProductionPause.Global
            Closed.CHANNEL -> ProductionPause.Channel(channel)
            Closed.PROVIDER -> ProductionPause.Provider(VOICE.provider)
            Closed.NO_ACCOUNT -> null
        }
        if (pause == null) disable(account) else pauses.change(pause, true)
        try {
            check()
        } finally {
            if (pause == null) disable(account, disabled = false) else pauses.change(pause, false)
        }
    }

    private fun saveVoice(text: String) {
        val file = jdbc.addAsset(channel, durationMs = 700, sourceMode = "MOCK", mediaType = "audio/wav")
        lines.insert(channel, VOICE, NarrationRecording(UUID.randomUUID(), file, VOICE.id, text, durationMs = 700))
    }

    private fun setStatus(job: UUID, status: String) {
        assertEquals(1, jdbc.sql("UPDATE jobs SET status = ? WHERE id = ?").params(status, job).update())
    }

    private fun cancel(job: UUID) {
        val cancelled = request(port, "POST", "/api/v1/jobs/$job/cancel", *session.headers, "Idempotency-Key", randomKey())
        assertTrue(cancelled.statusCode() in 200..202, cancelled.body())
    }

    private fun reserve(job: UUID): UUID {
        val command = ReserveCommand(
            "$job:1", job, account.id, VOICE.provider, VOICE.sourceMode, VOICE.model, Capability.SPEECH, UsageUnit.CHARACTERS,
            BigDecimal(5), stableHash("$job"),
        )
        return (ledger.reserve(command, Instant.now()) as Reservation.Held).request.id
    }

    private fun submitted(job: UUID, left: Left) {
        val request = reserve(job)
        assertTrue(ledger.markSubmitting(request, Instant.now()))
        if (left == Left.UNKNOWN) ledger.markUnknown(request)
        if (left != Left.SETTLED) return
        val receipt = UsageReceipt(
            "$job:1", VOICE.provider, Capability.SPEECH, UsageUnit.CHARACTERS, BigDecimal(5), BigDecimal(5), UsageOutcome.SETTLED,
            VOICE.sourceMode, Instant.now(), cashAmount = BigDecimal.ZERO, currency = "USD",
        )
        ledger.settle(request, receipt, Instant.now())
    }

    private companion object {
        const val ACCEPTED = "NarrationJobsAccepted"
        val VOICE = checkNotNull(SpeechVoice.find("fake-ko"))
    }
}

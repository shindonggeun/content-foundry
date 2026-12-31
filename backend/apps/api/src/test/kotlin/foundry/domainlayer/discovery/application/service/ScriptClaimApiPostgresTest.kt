package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.RevisionClaims
import foundry.domainlayer.content.application.service.answerOf
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.search.application.port.out.SearchLog
import foundry.domainlayer.search.domain.model.PageOutcome
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebPage
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.decideEvidence
import foundry.support.decideScript
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.toBody
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.getBean
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.jvm.optionals.getOrNull

private const val REPORT = "https://example.org/report"

/** P2-50. 대본의 문구를 조사 회차의 주장에 잇고 지금의 판정과 함께 읽는 API. 저장 규칙은 RevisionClaimServicePostgresTest 가 본다. */
@PostgresApiTest
@TestPropertySource(properties = ["foundry.claim-links.save-enabled=true"])
class ScriptClaimApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val writer: ClaimPackWriter,
    private val log: SearchLog,
    private val beans: BeanFactory,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val actor = Actor(owner.id, owner.loginId, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val topic = newTopic(port, session, channel)
    private val answer = jdbc.answerOf(port, session, channel).messageId
    private val source = read()
    private val fact = claim("끊어진 해저 케이블은 수리선이 잇는다.")
    private val opinion = claim("수리선은 멋지다.", ClaimType.OPINION)
    private val content = newContent(port, session, topic)

    /** 장면이 둘인 첫 revision 과 그때의 콘텐츠 버전. */
    private val revision: UUID
    private var version = 2

    init {
        save(1, fact, opinion)
        val edited = editContent(port, session, content, sampleDraft.toBody()).json("Content")
        revision = UUID.fromString(edited["currentRevision"]["revisionId"].asString())
    }

    private val title = mapOf("target" to "TITLE", "noClaimReason" to "QUESTION")
    private val links = listOf(title, link("NARRATION", 2, opinion), link("NARRATION", 2, fact), link("CAPTION", 1, fact))

    @Test
    fun `every phrase tells its links and the verdict of now`() {
        val phrases = listOf("TITLE null", "NARRATION 1", "CAPTION 1", "NARRATION 2", "CAPTION 2")
        val none = claimLinks(session = member("VIEWER"))
        assertTrue(none["setNo"].isNull && none["researchRevision"].isNull)
        assertEquals(1, none["latestResearchRevision"].asInt())
        assertEquals(phrases.map { "$it UNLINKED" }, none.marks())
        assertTrue(none["claims"].isEmpty)
        assertTrue(revision()["claimLinks"].isNull)

        val saved = put(links)
        val shown = claimLinks(session = member("VIEWER"))
        assertEquals(saved.json("ClaimLinks").withoutTime(), shown.withoutTime())
        // 의견은 근거가 있어도 SUPPORTED 가 되지 않는다. 같은 문구의 주장은 ID 의 글자 순이다
        val both = listOf(fact to "SUPPORTED", opinion to "UNVERIFIED").sortedBy { "${it.first.subject.claimId}" }
        val marks = listOf("NO_CLAIM QUESTION", "UNLINKED", "LINKED SUPPORTED", "LINKED ${both[0].second} ${both[1].second}", "UNLINKED")
        assertEquals(phrases.zip(marks) { phrase, mark -> "$phrase $mark" }, shown.marks())
        // 두 문구에 이은 주장도 한 번만, 회차에 저장한 순서로 있다
        val subjects = listOf(fact, opinion).map { it.subject.run { listOf("$claimId", "$version", statement, scope, type.name) } }
        val fields = listOf("claimId", "version", "statement", "scope", "type")
        assertEquals(subjects, shown["claims"].values().map { claim -> fields.map { claim[it].asString() } })
        assertEquals("1 1", "${shown["setNo"]} ${shown["researchRevision"]}")

        // 새 revision 은 제목이 바뀌어 그 표시를 잃는다. 지난 revision 은 그대로 읽힌다
        val next = editContent(port, session, content, sampleDraft.copy(title = "새 제목").toBody(), "\"$version\"").json("Content")
        val moved = claimLinks(UUID.fromString(next["currentRevision"]["revisionId"].asString()))
        assertEquals(listOf("TITLE null UNLINKED") + shown.marks().drop(1), moved.marks())
        // 버전은 지금의 콘텐츠의 것이라 함께 오른다
        assertEquals(shown.withoutTime() - "contentVersion", claimLinks().withoutTime() - "contentVersion")
        assertEquals(listOf(version, version + 1), listOf(shown, claimLinks()).map { it["contentVersion"].asInt() })
        assertRecorded(sets = 2, saves = 1)

        // 연결을 저장한 때는 고친 때와 함께 제작 기록에 남는다
        val history = request(port, "GET", "/api/v1/contents/$content/history", *session.headers).json("ContentHistoryPage")
        val events = history["items"].values().map { "${it["type"].asString()} ${it["revisionNo"]}" }
        assertEquals(listOf("CONTENT_REVISION_CREATED 1", "REVISION_CLAIMS_SAVED 1", "CONTENT_REVISION_CREATED 2"), events.takeLast(3))
    }

    /** 묶음을 만들면 이은 것 없이 근거 승인만 필요해지고 되돌릴 수 없다. */
    @Test
    fun `clearing a script that was never linked writes nothing`() {
        val cleared = put(emptyList()).json("ClaimLinks")
        assertTrue(cleared["setNo"].isNull && cleared["researchRevision"].isNull)
        assertEquals(2, version)
        assertContent("DRAFT")
        assertTrue(revision()["claimLinks"].isNull)
        assertRecorded(sets = 0)
    }

    @Test
    fun `the same set is judged again when a source is replaced or expires`() {
        put(listOf(link("NARRATION", 1, fact))).json("ClaimLinks")
        read(body = "바뀐 안내")
        assertEquals("NARRATION 1 LINKED STALE", claimLinks().marks()[1])
        // 조사 결과의 조회는 회차를 저장할 때의 교체 여부만 본다
        val research = request(port, "GET", "/api/v1/topics/$topic/research", *session.headers).json("TopicResearch")
        assertEquals("SUPPORTED", research["research"]["claims"][0]["verificationStatus"].asString())
        read()
        assertEquals("NARRATION 1 LINKED SUPPORTED", claimLinks().marks()[1])

        val expiresAt = Instant.now().plus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS)
        save(2, fact, expiresAt = expiresAt)
        put(listOf(link("NARRATION", 1, fact)), research = 2).json("ClaimLinks")
        assertEquals("NARRATION 1 LINKED SUPPORTED", claimLinks().marks()[1])
        val verdicts = listOf(expiresAt.minusSeconds(1), expiresAt).map { at ->
            serviceAt(at).get(actor, revision).let { it.setNo to it.claims.single().status }
        }
        assertEquals(listOf(2 to VerificationStatus.SUPPORTED, 2 to VerificationStatus.STALE), verdicts)
    }

    @Test
    fun `links that cannot be saved are refused with their places`() {
        val stranger = claim("이 회차에 없는 주장")
        val otherVersion = link("CAPTION", 2, fact) + ("claimVersion" to 2)
        val refused = listOf(
            listOf(title, link("CAPTION", 1, stranger), otherVersion) to listOf("/entries/1", "/entries/2"),
            links + link("NARRATION", 3, fact) to listOf("/entries/4"),
            links + links[1] + title to listOf("/entries/4", "/entries/5"),
            links + (link("CAPTION", 1, null)) to listOf("/entries/4"),
            listOf(link("NARRATION", 3, stranger), otherVersion) to listOf("/entries/0", "/entries/1"),
        )
        refused.forEach { (entries, paths) -> assertError(422, "UNPROCESSABLE_REQUEST", put(entries), *paths.toTypedArray()) }

        // 다른 주제에만 있는 회차와 어디에도 없는 회차. 봉인하지 않은 회차는 커밋되지 않아 없는 것과 같다
        save(2, fact, topic = newTopic(port, session, channel))
        listOf(2, 9).forEach { assertError(422, "UNPROCESSABLE_REQUEST", put(links, it), "/researchRevision") }
        // 편집과 같이 버전보다 먼저 본다
        assertError(422, "UNPROCESSABLE_REQUEST", put(refused[1].first, 9, ifMatch = "\"1\""), "/researchRevision", "/entries/4")
        assertRecorded(sets = 0)
    }

    /** 두 채널 모두의 편집자가 보내도 다른 채널의 것은 없는 것과 같다. */
    @Test
    fun `claims and research of another channel are unknown`() {
        val other = newChannel(port, session)
        val foreign = Claim(claim("다른 채널의 주장").subject, evidence = emptyList())
        writer.save(ClaimPack(ResearchRevision(other, newTopic(port, session, other), 3), listOf(foreign)), emptyList())
        assertError(422, "UNPROCESSABLE_REQUEST", put(listOf(title, link("CAPTION", 1, foreign))), "/entries/1")
        assertError(422, "UNPROCESSABLE_REQUEST", put(listOf(link("CAPTION", 1, foreign)), research = 3), "/researchRevision")
        assertRecorded(sets = 0)
    }

    @Test
    fun `only the content the editor read is changed`() {
        listOf(null, "*", "W/\"2\"", "2", "\"2\", \"3\"").forEach {
            assertError(400, "VALIDATION_FAILED", put(links, ifMatch = it), "If-Match")
        }
        listOf("\"1\"", "\"3\"").forEach { assertError(409, "VERSION_CONFLICT", put(links, ifMatch = it)) }
        editContent(port, session, content, sampleDraft.copy(title = "새 제목").toBody(), "\"2\"").json("Content")
        assertError(409, "VERSION_CONFLICT", put(links, ifMatch = "\"3\""))
        assertRecorded(sets = 0)
    }

    /** 거꾸로 읽으면 받은 버전으로 다시 저장할 때 못 본 연결을 덮는다. */
    @Test
    fun `the version is read before the links`() {
        val contents = beans.getBean<ContentStore>()
        val saving = object : ContentStore by contents {
            override fun findByRevisionAndMember(revisionId: UUID, userId: UUID) =
                contents.findByRevisionAndMember(revisionId, userId).also { put(links).json("ClaimLinks") }
        }
        val found = RevisionClaims(beans.getBean(), saving, beans.getBean(), beans.getBean()).find(actor, revision)
        assertEquals(listOf(2, 1), listOf(found.content.version, found.set?.setNo))
        assertError(409, "VERSION_CONFLICT", put(emptyList(), ifMatch = "\"${found.content.version}\""))
        assertRecorded(sets = 1)
    }

    /** 연결 저장, 근거 승인, 검수, 대본 승인. 같은 연결은 다시 저장해도 승인이 남고, 바뀐 연결은 승인을 끝낸다. */
    @Test
    fun `linked script is approved after its evidence and a changed link ends it`() {
        put(listOf(title, link("NARRATION", 1, fact))).json("ClaimLinks")
        val unapproved = revision()
        assertEquals("""{"setNo":1,"researchRevision":1,"evidenceApprovalId":null}""", unapproved["claimLinks"].toString())
        jdbc.setContentState(content, ContentState.AWAITING_SCRIPT_REVIEW)
        assertError(409, "APPROVAL_STALE", approve(unapproved))

        val evidence = approveEvidence()
        val shown = revision()
        assertEquals(evidence, shown["claimLinks"]["evidenceApprovalId"].asString())
        assertNotEquals(unapproved["scriptSubjectHash"], shown["scriptSubjectHash"])
        assertError(409, "APPROVAL_STALE", approve(unapproved))
        val approved = approve(shown).json("Approval", 201)["approvalId"].asString()
        version++
        assertContent("ASSETS_PENDING")
        assertEquals(approved, effective())

        val again = put(listOf(link("NARRATION", 1, fact), title))
        assertEquals("\"$version\"", again.headers().firstValue("ETag").get())
        assertContent("ASSETS_PENDING")
        assertEquals(approved, effective())
        assertRecorded(sets = 1)

        put(emptyList()).json("ClaimLinks").let { cleared ->
            assertEquals(2, cleared["setNo"].asInt())
            assertTrue(cleared.marks().all { it.endsWith(" UNLINKED") })
        }
        assertContent("SCRIPT_READY")
        assertEquals(null, effective())
        assertRecorded(sets = 2)
    }

    /** 원문을 다시 검토하면 회차가 는다. 서버는 연결을 옮기지 않고, 화면이 같은 항목을 새 번호로 다시 보낸다. */
    @Test
    fun `the same links are sent again for the next research`() {
        put(links).json("ClaimLinks")
        save(2, opinion, fact)
        val behind = claimLinks()
        assertEquals("1 2", "${behind["researchRevision"]} ${behind["latestResearchRevision"]}")
        assertEquals("""{"setNo":1,"researchRevision":1,"evidenceApprovalId":null}""", revision()["claimLinks"].toString())

        val moved = put(links, research = 2).json("ClaimLinks")
        assertEquals("2 2 2", listOf("setNo", "researchRevision", "latestResearchRevision").joinToString(" ") { "${moved[it]}" })
        assertEquals(behind.marks(), moved.marks())
        assertEquals(approveEvidence(), revision()["claimLinks"]["evidenceApprovalId"].asString())
        // 앞의 회차로 되돌리는 것도 막지 않는다
        assertEquals(1, put(links).json("ClaimLinks")["researchRevision"].asInt())
        assertRecorded(sets = 3)
    }

    @Test
    fun `editors save and outsiders see nothing`() {
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(revision, UUID.randomUUID()).flatMap {
            listOf(get(it, stranger), put(links, revision = it, session = stranger))
        }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertError(403, "CHANNEL_ACCESS_DENIED", put(links, session = member("VIEWER")))
        val path = "/api/v1/revisions/$revision/claim-links"
        assertError(403, "CSRF_TOKEN_INVALID", request(port, "PUT", path, "Cookie", session.cookie, "If-Match", "\"2\"", body = body(links)))
        assertRecorded(sets = 0)
        put(links, session = member("EDITOR")).json("ClaimLinks")
        assertRecorded(sets = 1)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a role lost while waiting for the content is refused`(removed: Boolean) {
        val change = if (removed) "DELETE FROM channel_members" else "UPDATE channel_members SET role = 'VIEWER'"
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val waiting = editor.openSession(port)
        val refused = jdbc.whileLocked(content) { locked ->
            val sent = CompletableFuture.supplyAsync { put(links, session = waiting) }
            locked(1)
            jdbc.sql("$change WHERE channel_id = ? AND user_id = ?").params(channel, editor.id).update()
            sent
        }.get(10, TimeUnit.SECONDS)
        if (removed) assertError(404, "RESOURCE_NOT_FOUND", refused) else assertError(403, "CHANNEL_ACCESS_DENIED", refused)
        assertRecorded(sets = 0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["contents", "channels"])
    fun `an archived script is read but takes no new links`(target: String) {
        put(links).json("ClaimLinks")
        val archive = "/api/v1/$target/${if (target == "contents") content else channel}/archive"
        assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
        version = claimLinks()["contentVersion"].asInt()
        assertError(409, "CONTENT_STATE_CONFLICT", put(links.drop(1)))
        // 바뀐 것이 없으면 거절할 것도 없다
        assertEquals("1 $version", put(links).json("ClaimLinks").let { "${it["setNo"]} ${it["contentVersion"]}" })
        assertRecorded(sets = 1)
    }

    private fun link(target: String, sceneSeq: Int, claim: Claim?): Map<String, Any> = mapOf("target" to target, "sceneSeq" to sceneSeq) +
        (claim?.let { mapOf("claimId" to "${it.subject.claimId}", "claimVersion" to it.subject.version) } ?: mapOf("noClaimReason" to "OPINION"))

    private fun body(entries: List<Map<String, Any>>, research: Int = 1): String =
        Contracts.json.writeValueAsString(mapOf("researchRevision" to research, "entries" to entries)).also {
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ClaimLinksReplace"), Contracts.json.readTree(it)))
        }

    /** 성공하면 다음 저장이 보낼 버전을 기억한다. */
    private fun put(
        entries: List<Map<String, Any>>, research: Int = 1, ifMatch: String? = "\"$version\"", revision: UUID = this.revision,
        session: TestSession = this.session,
    ): HttpResponse<String> = request(
        port, "PUT", "/api/v1/revisions/$revision/claim-links", *session.headers,
        *(ifMatch?.let { arrayOf("If-Match", it) } ?: emptyArray()), body = body(entries, research),
    ).also { sent ->
        if (sent.statusCode() == 200) version = sent.json("ClaimLinks")["contentVersion"].asInt()
        assertEquals("\"$version\"".takeIf { sent.statusCode() == 200 }, sent.headers().firstValue("ETag").getOrNull())
    }

    private fun get(revision: UUID, session: TestSession): HttpResponse<String> =
        request(port, "GET", "/api/v1/revisions/$revision/claim-links", *session.headers)

    private fun claimLinks(revision: UUID = this.revision, session: TestSession = this.session): JsonNode =
        get(revision, session).also { assertTrue(it.headers().firstValue("ETag").isEmpty) }.json("ClaimLinks")

    /** 문구마다 자리, 상태, 이유나 주장의 판정. */
    private fun JsonNode.marks(): List<String> {
        val verdicts = this["claims"].values().associate { it["claimId"] to it["verificationStatus"] }
        return this["phrases"].values().map { phrase ->
            val rest = listOf(phrase["noClaimReason"]).filterNot { it.isNull } + phrase["claimIds"].values().map(verdicts::getValue)
            (listOf(phrase["target"], phrase["sceneSeq"], phrase["status"]) + rest).joinToString(" ") { it.asString("null") }
        }
    }

    /** [at] 에 판정하는 서비스. */
    private fun serviceAt(at: Instant) = ScriptClaimService(
        beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(), beans.getBean(),
        Clock.fixed(at, ZoneOffset.UTC),
    )

    private fun JsonNode.withoutTime() = properties().filter { it.key != "checkedAt" }.associate { it.key to it.value }

    private fun revision(): JsonNode = request(port, "GET", "/api/v1/contents/$content/revisions/1", *session.headers).json("Revision")

    private fun approve(shown: JsonNode): HttpResponse<String> = decideScript(
        port, session, revision,
        """{"decision":"APPROVE","subjectVersion":1,"subjectHash":"${shown["scriptSubjectHash"].asString()}"}""",
    )

    private fun approveEvidence(): String {
        val shown = request(port, "GET", "/api/v1/topics/$topic/research", *session.headers).json("TopicResearch")["research"]
        val hash = shown["evidenceSubjectHash"].asString()
        val body = """{"decision":"APPROVE","subjectVersion":${shown["researchRevision"]},"subjectHash":"$hash","lastDecisionId":null}"""
        return decideEvidence(port, session, topic, body).json("Approval", 201)["approvalId"].asString()
    }

    private fun effective(): String? = request(port, "GET", "/api/v1/revisions/$revision/script-approvals", *session.headers)
        .json("ScriptApprovalHistory")["effectiveApprovalId"].takeUnless { it.isNull }?.asString()

    private fun assertContent(state: String) {
        val now = request(port, "GET", "/api/v1/contents/$content", *session.headers).json("Content")
        assertEquals("$state $version", "${now["state"].asString()} ${now["version"]}")
    }

    /** 묶음과 감사의 수. 작업과 이벤트는 만들지 않는다. */
    private fun assertRecorded(sets: Int, saves: Int = sets) {
        assertEquals(sets, jdbc.count("revision_claim_sets WHERE content_id = ?", content))
        assertEquals(saves, jdbc.count("audit_log WHERE action = 'REVISION_CLAIMS_SAVED' AND entity_id = ?", revision))
        listOf("jobs", "outbox_events").forEach { assertEquals(0, jdbc.count("$it WHERE channel_id = ?", channel), it) }
    }

    /** 이 채널이 [REPORT] 를 읽은 원문 버전. 본문이 앞과 같으면 그 버전으로 돌아간다. */
    private fun read(body: String = "해저 케이블 안내"): UUID {
        val url = checkNotNull(WebUrl.parse(REPORT))
        log.addRead(answer, PageProvider.HTTP, url, PageOutcome.Read(WebPage(url, "text/html", "제목", null, body, truncated = false)))
        return jdbc.sql("SELECT version_id FROM web_page_reads WHERE channel_id = ? ORDER BY created_at DESC LIMIT 1")
            .param(channel).query(UUID::class.java).single()
    }

    private fun claim(statement: String, type: ClaimType = ClaimType.FACT) = Claim(
        ClaimSubject(UUID.randomUUID(), 1, statement, "해저 광케이블", type),
        listOf(ClaimEvidence(source, "첫 문단", EvidenceRelation.SUPPORTS)),
    )

    /** 근거를 공식 규격으로 검토한 회차. */
    private fun save(number: Int, vararg claims: Claim, topic: UUID = this.topic, expiresAt: Instant? = null) {
        val research = ResearchRevision(channel, topic, number)
        val reviews = claims.map {
            SourceReview(
                research, EvidenceKey(it.subject, source, "첫 문단"),
                SourceVersion(PageProvider.HTTP, checkNotNull(WebUrl.parse(REPORT)), originId = source, superseded = false),
                locatorConfirmed = true, rightsConfirmed = true, expiresAt, EvidenceFinding.AUTHORITATIVE,
            )
        }
        writer.save(ClaimPack(research, claims.toList()), reviews)
    }

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
}

/** P2-50. 설정을 주지 않은 API 는 연결을 받지 않는다. 조회와 새 revision 으로 잇기는 그대로다. */
@PostgresApiTest
class ScriptClaimSwitchPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val viewer = jdbc.addUser(passwords)
    private val channel = newChannel(port, session).also { jdbc.addMember(it, viewer, "VIEWER") }
    private val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = true), channel)

    @Test
    fun `links are not taken until the operator opens them`() {
        script.research(1)
        script.edit(sampleDraft)
        val linked = script.link(ClaimEntry(ClaimPlace(ClaimTarget.NARRATION, 1), NoClaimReason.OPINION))
        val path = "/api/v1/revisions/${linked.id}/claim-links"
        fun put(session: TestSession, research: Int) = request(
            port, "PUT", path, *session.headers, "If-Match", "\"${script.version}\"", body = """{"researchRevision":$research,"entries":[]}""",
        )
        // 틀린 요청이어도 먼저 답한다. 역할이 모자란 사람에게는 알리지 않는다
        listOf(1, 9).forEach { assertError(409, "CONTENT_STATE_CONFLICT", put(session, it)) }
        assertError(403, "CHANNEL_ACCESS_DENIED", put(viewer.openSession(port), 1))
        assertEquals(1, request(port, "GET", path, *session.headers).json("ClaimLinks")["setNo"].asInt())

        val edited = script.edit(sampleDraft.copy(title = "새 제목"))
        val carried = request(port, "GET", "/api/v1/revisions/${edited.id}/claim-links", *session.headers).json("ClaimLinks")
        assertEquals("NO_CLAIM", carried["phrases"][1]["status"].asString())
    }
}

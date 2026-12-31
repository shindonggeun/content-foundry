package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.port.out.RevisionClaimStore
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimSetDigest
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.ClaimTarget.CAPTION
import foundry.domainlayer.content.domain.model.ClaimTarget.NARRATION
import foundry.domainlayer.content.domain.model.ClaimTarget.TITLE
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.claimLinksHash
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.hash.stableHash
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.count
import foundry.support.json
import foundry.support.randomSlug
import foundry.support.request
import foundry.support.setContentState
import foundry.support.whileFailing
import foundry.support.whileLocked
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P2-47~49. 연결의 저장, 새 revision 으로 잇기, 승인과의 결합. V34 의 제약은 [RevisionClaimPostgresTest] 가 본다. */
@PostgresApiTest
class RevisionClaimServicePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val contents: ContentService,
    private val approvals: ScriptApprovals,
    private val service: RevisionClaims,
    private val store: RevisionClaimStore,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    /** 겹치는 변경. */
    enum class Change { LINK, EDIT, APPROVE }

    private val owner = jdbc.addUser(passwords)
    private val session = owner.openSession(port)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val channel = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
        jdbc.addMember(it, owner, "OWNER")
    }
    private val script = ReviewedScript(beans, actor, channel)
    private val claims = script.research(1)

    /** 연결이 있는 대본을 승인할 수 있게 첫 회차의 근거를 승인해 둔다. */
    private val evidence = script.decideEvidence()

    private val title = ClaimEntry(ClaimPlace(TITLE), NoClaimReason.QUESTION)
    private val narrations = listOf(claims, claims.drop(1), claims.take(1))
    private val base = RevisionDraft("제목", listOf("가", "나", "다").map { SceneDraft(1000, "$it 내레이션", "$it 자막") })

    /** 제목과, 앞에서 [from] 번째였던 장면들의 표시. 둘째 장면의 자막은 연출이라고 적었다. 0 은 앞에 없던 장면이다. */
    private fun marks(vararg from: Int): List<ClaimEntry> = listOf(title) + from.flatMapIndexed { index, old ->
        val captions = if (old == 2) listOf(ClaimEntry(ClaimPlace(CAPTION, index + 1), NoClaimReason.DIRECTION)) else emptyList()
        // 같은 문구의 주장은 ID 의 글자 순으로 읽힌다
        narrations.getOrNull(old - 1).orEmpty().sortedBy { "${it.claimId}" }
            .map { ClaimEntry(ClaimPlace(NARRATION, index + 1), it) } + captions
    }

    private val links = marks(1, 2, 3)

    @Test
    fun `changed links end the approval and the same links keep it`() {
        val revision = script.edit(base)
        val scenes = scenes().map { it.id }
        val seen = mutableListOf(revision)
        assertEquals(script.decide(revision), effective(revision))
        // 붙임, 바꿈, 비움, 앞의 연결로 되돌림, 조사 회차만 바꿈
        val steps = listOf(links to 1, links.drop(1) to 1, emptyList<ClaimEntry>() to 1, links to 1, links to 2)
        steps.forEachIndexed { index, (entries, research) ->
            val before = script.version
            // 새 회차를 봉인하면 앞 회차의 근거 승인은 끝난다
            if (research == 2) script.research(2, claims)
            val approved = if (research == 2) script.decideEvidence(researchRevision = 2) else evidence
            val linked = link(entries, research)
            assertContent(ContentState.SCRIPT_READY, before + 1)
            assertNull(effective(revision))
            assertEquals(revision.id to index + 1, linked.id to linked.claims?.setNo)
            // 검수할 사람이 받는 값도 새 해시이고, 앞에서 본 값으로는 승인하지 못한다
            val read = request(port, "GET", "/api/v1/contents/${script.content}/revisions/1", *session.headers).json("Revision")
            assertEquals(scriptSubjectHash(linked, approved), read["scriptSubjectHash"].asString())
            assertThrows(ApprovalStaleException::class.java) { script.decide(seen.last()) }
            seen += linked

            val decided = script.decide(linked)
            link(entries.reversed(), research)
            assertContent(ContentState.ASSETS_PENDING, before + 2)
            assertEquals(decided, effective(revision))
        }
        // 근거 승인이 같아도 연결마다 해시가 다르다
        assertEquals(steps.size + 1, seen.map { scriptSubjectHash(it, evidence) }.toSet().size)
        assertEquals(scenes, scenes().map { it.id })
        val listed = contents.list(actor, channel, state = null, after = null, limit = 1).items.single()
        assertEquals(seen.last().claims, listed.currentRevision?.claims)
        assertEquals(steps.size, jdbc.count("audit_log WHERE action = 'REVISION_CLAIMS_SAVED' AND entity_id = ?", revision.id))
    }

    /** 이 기능이 없던 앱이 적은 승인이다. 해시는 이 코드로 계산하지 않고 v1 규칙대로 적는다. */
    @Test
    fun `an approval from before the links stays effective until links are attached`() {
        val revision = script.edit(base)
        val approved = script.decide(revision)
        val v1 = stableHash("approval-script-v1", "revisionId", "${revision.id}", "contentHash", revision.contentHash)
        val stored = jdbc.sql("SELECT subject_hash FROM approvals WHERE id = ?").param(approved).query(String::class.java).single()
        assertEquals(v1, stored)
        assertEquals(approved, effective(revision))
        // 같은 채널의 다른 대본에 붙인 연결은 영향이 없다
        val other = ReviewedScript(beans, actor, channel)
        other.edit(base)
        other.research(1)
        other.link(title)
        assertEquals(approved, effective(revision))
        // 이은 적이 없으면 비우는 것도 바뀐 것이 없다
        assertNull(link(emptyList()).claims)
        assertEquals(approved, effective(revision))
        assertEquals(0, sets())
        // 한 번 이으면 비워도 앞의 승인이 돌아오지 않는다
        link(listOf(title))
        assertEquals(2, link(emptyList()).claims?.setNo)
        assertNull(effective(revision))
    }

    /** 저장할 수 있는 상태와 그 뒤의 상태는 새 revision 을 저장할 때와 같다. */
    @Test
    fun `links follow the state of the content`() {
        script.edit(base)
        val (open, closed) = ContentState.entries.partition { it.afterNewRevision() != null }
        open.forEachIndexed { index, state ->
            jdbc.setContentState(script.content, state)
            link(links.drop(index % 2))
            assertContent(checkNotNull(state.afterNewRevision()), script.version)
        }
        link(links)
        val version = script.version
        closed.forEach { state ->
            jdbc.setContentState(script.content, state)
            assertThrows(ContentStateConflictException::class.java) { link(emptyList()) }
            // 바뀐 것이 없으면 거절할 것도 없다
            link(links)
            assertContent(state, version)
        }
        assertEquals(open.size + 1, sets())
    }

    @Test
    fun `refused links leave nothing`() {
        assertThrows(VersionConflictException::class.java) { save(links, revision = UUID.randomUUID()) }
        val old = script.edit()
        val revision = script.edit(base)
        val unknown = ClaimEntry(ClaimPlace(NARRATION, 4), claims[0])
        // 정렬하기 전, 보낸 순서의 위치다
        val invalid = listOf(links.last(), unknown, title, title.copy(mark = NoClaimReason.OPINION))
        val refused = assertThrows(UnprocessableRequestException::class.java) { save(invalid) }
        assertEquals(setOf("entries/1", "entries/3"), refused.reasons.keys)
        // 버전을 먼저 본다. 버전만 새로 받고 지난 revision 에 붙이려 한 것도 같다
        assertThrows(VersionConflictException::class.java) { save(invalid, version = script.version - 1) }
        assertThrows(VersionConflictException::class.java) { save(links, revision = old.id) }
        assertThrows(ResourceNotFoundException::class.java) {
            transactions.execute {
                service.replace(actor, UUID.randomUUID(), script.content, revision.id, script.version, 1, links, "trace")
            }
        }
        // 부르는 쪽의 트랜잭션 없이는 실행되지 않는다
        assertThrows(IllegalTransactionStateException::class.java) { script.replaceLinks(links) }
        assertEquals(0, sets())
        assertContent(ContentState.DRAFT, script.version)
    }

    @ParameterizedTest
    @ValueSource(strings = ["revision_claim_sets", "revision_claims", "contents", "audit_log"])
    fun `failure of any write leaves nothing`(table: String) {
        val revision = script.edit(base)
        val approved = script.decide(revision)
        val event = if (table == "contents") "UPDATE" else "INSERT"
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { save(links) }
        }
        assertEquals(0, sets())
        assertContent(ContentState.ASSETS_PENDING, script.version)
        assertEquals(approved, effective(revision))
    }

    /** 편집 API, 대화의 답변, 장면 하나 교체 가운데 어느 길로 저장해도 잇는다. */
    @Test
    fun `a new revision carries the links of its unchanged phrases`() {
        val source = jdbc.answerOf(port, session, channel)
        val (first, second, third) = base.scenes
        val changed = second.copy(narration = "새 내레이션")
        val inserted = first.copy(narration = "라 내레이션", caption = "라 자막")
        fun edit(draft: RevisionDraft) = contents.edit(actor, script.content, script.version, draft, "trace")
        fun answer(draft: RevisionDraft) =
            contents.addRevision(channel, script.content, script.version, draft, owner.id, "trace", source)
        val lost = marks(1, 2, 3).filterNot { it.place == ClaimPlace(NARRATION, 2) }
        val ways = listOf(
            { edit(base.withScene(1) { changed }) } to lost,
            {
                contents.replaceScene(
                    channel, script.content, script.version, scenes()[1].id, changed, owner.id, "trace", source,
                )
            } to lost,
            { answer(base.copy(scenes = listOf(inserted) + base.scenes)) } to marks(0, 1, 2, 3),
            { edit(base.copy(scenes = listOf(second, third))) } to marks(2, 3),
            { answer(base.copy(scenes = listOf(third, second, first))) } to marks(3, 2, 1),
            { edit(RevisionDraft("새 제목", listOf(inserted))) } to emptyList(),
        )
        ways.forEach { (save, expected) ->
            script.edit(base)
            script.decide(link(links))
            val saved = script.change(save)
            val set = checkNotNull(store.findLatest(channel, saved.id))
            assertEquals(listOf(1, ClaimSetOrigin.CARRIED, 1), listOf(set.setNo, set.origin, set.links.researchRevision))
            assertEquals(expected, set.links.entries)
            assertEquals(ClaimSetDigest(1, claimLinksHash(set.links), script.topic, researchRevision = 1), saved.claims)
            // 이은 연결도 다시 검수한다
            assertContent(ContentState.SCRIPT_READY, script.version)
            assertNull(effective(saved))
            assertEquals(script.decide(saved), effective(saved))
        }
        // 내용이 같으면 revision 도 묶음도 생기지 않는다
        val stored = sets()
        script.edit(RevisionDraft("새 제목", listOf(inserted)))
        assertEquals(stored, sets())
    }

    @Test
    fun `a revision without links leaves none to the next one`() {
        assertEquals(listOf(null, null), listOf(script.edit(), script.edit()).map { it.claims })
        assertEquals(0, sets())
    }

    @ParameterizedTest
    @ValueSource(strings = ["revision_claim_sets", "revision_claims"])
    fun `a revision is not saved without its links`(table: String) {
        script.edit(base)
        val linked = link(links)
        val approved = script.decide(linked)
        val source = jdbc.answerOf(port, session, channel)
        val changed = base.scenes[1].copy(caption = "새 자막")
        val scene = scenes()[1].id
        jdbc.whileFailing("INSERT", table, "NEW.channel_id = '$channel'") {
            assertThrows(DataAccessException::class.java) { script.edit(base.withScene(1) { changed }) }
            assertThrows(DataAccessException::class.java) {
                script.change {
                    contents.replaceScene(channel, script.content, script.version, scene, changed, owner.id, "trace", source)
                }
            }
        }
        assertEquals(listOf(1, 1), listOf(revisions(), sets()))
        assertContent(ContentState.ASSETS_PENDING, script.version)
        assertEquals(approved, effective(linked))
        script.edit(base.withScene(1) { changed })
        assertEquals(listOf(2, 2), listOf(revisions(), sets()))
    }

    /** 둘 다 같은 버전을 보고 잠금을 기다린다. 먼저 줄을 선 쪽만 저장하고, 진 쪽은 그 결과를 보고 거절한다. */
    @ParameterizedTest
    @CsvSource("LINK, LINK", "LINK, EDIT", "EDIT, LINK", "LINK, APPROVE", "APPROVE, LINK")
    fun `one of two changes at once is saved`(first: Change, second: Change) {
        script.edit(base)
        val seen = link(listOf(title))
        jdbc.setContentState(script.content, ContentState.AWAITING_SCRIPT_REVIEW)
        val version = script.version
        val results = jdbc.whileLocked(script.content) { waiting ->
            listOf(first, second).mapIndexed { index, change ->
                val run = {
                    when (change) {
                        Change.LINK -> save(links.drop(index), version = version)
                        Change.EDIT -> contents.edit(actor, script.content, version, base.copy(title = "새 제목"), "trace")
                        Change.APPROVE -> script.submit(seen)
                    }
                }
                CompletableFuture.supplyAsync { runCatching(run) }.also { waiting(index + 1) }
            }
        }.map { it.get(20, TimeUnit.SECONDS) }
        results[0].getOrThrow()
        val refusal = if (second == Change.APPROVE) ApprovalStaleException::class.java else VersionConflictException::class.java
        assertInstanceOf(refusal, results[1].exceptionOrNull())
        val state = if (first == Change.APPROVE) ContentState.ASSETS_PENDING else ContentState.SCRIPT_READY
        assertContent(state, version + 1)
        assertEquals(if (first == Change.EDIT) 2 else 1, revisions())
        assertEquals(if (first == Change.APPROVE) 1 else 2, sets())
        assertEquals(if (first == Change.APPROVE) 1 else 0, jdbc.count("approvals WHERE kind = 'SCRIPT' AND channel_id = ?", channel))
    }

    /** 작업을 잠근 worker 가 부르므로 기다리지 않고, 커밋하기 전의 승인과 커밋한 뒤의 거절 가운데 하나만 본다. */
    @Test
    fun `reading the approval does not wait for the links`() {
        val revision = script.edit(base)
        val approved = script.decide(revision)
        transactions.executeWithoutResult {
            script.replaceLinks(links)
            assertEquals(approved, CompletableFuture.supplyAsync { effective(revision) }.get(5, TimeUnit.SECONDS))
        }
        assertNull(effective(revision))
    }

    private fun link(entries: List<ClaimEntry>, researchRevision: Int = 1): RevisionSummary =
        script.link(*entries.toTypedArray(), researchRevision = researchRevision)

    /** 기억한 버전을 바꾸지 않고 저장한다. */
    private fun save(entries: List<ClaimEntry>, revision: UUID = currentRevision(), version: Int = script.version) =
        transactions.execute { script.replaceLinks(entries, revision = revision, version = version) }

    private fun currentRevision(): UUID = checkNotNull(contents.get(actor, script.content).currentRevision).id

    private fun scenes() = contents.get(actor, script.content).let {
        contents.getRevision(actor, it.id, checkNotNull(it.currentRevision).revisionNo).scenes
    }

    private fun effective(revision: RevisionSummary): UUID? = approvals.findEffective(channel, revision.id)?.id

    private fun revisions() = jdbc.count("content_revisions WHERE content_id = ?", script.content)

    private fun sets() = jdbc.count("revision_claim_sets WHERE content_id = ?", script.content)

    private fun assertContent(state: ContentState, version: Int) =
        contents.get(actor, script.content).let { assertEquals(state to version, it.state to it.version) }
}

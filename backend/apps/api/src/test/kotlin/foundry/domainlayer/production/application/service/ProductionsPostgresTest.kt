package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision.REJECT
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.FirstReviewSubject.PRODUCTION
import foundry.domainlayer.content.domain.model.FirstReviewSubject.TOPIC
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.ProductionStop.APPROVAL_STALE
import foundry.domainlayer.production.domain.model.ProductionStop.PRODUCTION_SUPERSEDED
import foundry.domainlayer.production.domain.model.SceneClip
import foundry.domainlayer.production.domain.model.productionSubjectHash
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.count
import foundry.support.defaultSettings
import foundry.support.randomKey
import foundry.support.randomSlug
import foundry.support.sampleDraft
import foundry.support.whileLocked
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P3-43: 1차 확인의 대상 넷과, 접수한 제작이 지금도 유효한지의 판정. 대상 해시의 규칙은 ProductionReviewTest 가 본다. */
@PostgresApiTest
class ProductionsPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val productions: Productions,
    private val store: ProductionStore,
    private val settings: ProductionSettingsStore,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    /** 제작을 접수한 뒤에 생기는 변화 하나와 그때의 이유. */
    enum class Change(val stop: ProductionStop, val apply: ReviewedProduction.(JdbcClient) -> Unit) {
        VIDEO_REPLACED(PRODUCTION_SUPERSEDED, { link(scenes[0]) }),
        VIDEO_UNLINKED(PRODUCTION_SUPERSEDED, { it.sql("DELETE FROM scene_videos WHERE scene_id = ?").param(scenes[1]).update() }),
        VOICE_UNCHECKED(
            PRODUCTION_SUPERSEDED,
            { it.sql("UPDATE scene_videos SET voice_checked_asset_id = NULL WHERE scene_id = ?").param(scenes[1]).update() },
        ),
        SCRIPT_REJECTED(APPROVAL_STALE, { script.decide(revision, REJECT) }),
        SCRIPT_APPROVED_AGAIN(APPROVAL_STALE, { script.decide(revision, REJECT); script.decide(revision) }),
        REVISION_ADDED(APPROVAL_STALE, { script.edit() }),
        REVISION_APPROVED(APPROVAL_STALE, { script.decide(script.edit()) }),
        EVIDENCE_REJECTED(PRODUCTION_SUPERSEDED, { decideEvidence(REJECT) }),
        EVIDENCE_APPROVED_AGAIN(PRODUCTION_SUPERSEDED, { decideEvidence(REJECT); decideEvidence() }),
        RESEARCH_ADDED(PRODUCTION_SUPERSEDED, { research(2) }),
        RESEARCH_APPROVED(PRODUCTION_SUPERSEDED, { research(2); decideEvidence(researchRevision = 2) }),
        TOPIC_REJECTED(PRODUCTION_SUPERSEDED, { decide(TOPIC, REJECT) }),
        TOPIC_APPROVED_AGAIN(PRODUCTION_SUPERSEDED, { decide(TOPIC) }),
        TOPIC_RENAMED(PRODUCTION_SUPERSEDED, { it.changeTopic(topic, "title = '다른 주제'") }),
        TOPIC_BRIEFED(PRODUCTION_SUPERSEDED, { it.changeTopic(topic, "brief = '설명'") }),
        TOPIC_HELD(PRODUCTION_SUPERSEDED, { it.changeTopic(topic, "status = 'HOLD'") }),
        TOPIC_CLOSED(PRODUCTION_SUPERSEDED, { it.changeTopic(topic, "status = 'REJECTED'") }),
        PRODUCTION_REJECTED(PRODUCTION_SUPERSEDED, { decide(PRODUCTION, REJECT) }),
        PRODUCTION_APPROVED_AGAIN(PRODUCTION_SUPERSEDED, { decide(PRODUCTION) }),
        PRODUCTION_STARTED(PRODUCTION_SUPERSEDED, { start() }),
    }

    private val owner = jdbc.addUser(passwords)
    private val channel = newChannel()
    private val mine = reviewed(channel)

    @Test
    fun `the review names what the four approvals cover`() {
        val review = mine.review()
        assertEquals(emptyList<Any>(), review.problems)
        assertEquals(mine.scriptApproval, review.scriptApprovalId)
        val targets = review.targets
        assertEquals(mine.topic to 1, targets.topic.run { id to version })
        assertEquals(mine.topic to 1, targets.evidence.run { id to version })
        listOf(targets.script, targets.production).forEach { assertEquals(mine.revision.run { id to revisionNo }, it.id to it.version) }
        val approved = "approvals WHERE id = ? AND kind = ? AND subject_hash = ?"
        assertEquals(1, jdbc.count(approved, review.evidenceApprovalId, "EVIDENCE", targets.evidence.hash))
        assertEquals(1, jdbc.count(approved, checkNotNull(review.scriptApprovalId), "SCRIPT", targets.script.hash))
        // 앱 음성의 줄 계획을 넣기 전과 같은 해시다. 저장된 제작이 그대로 유효하다
        val withoutTrack = productionSubjectHash(mine.revision.id, VoiceSource.SCENE_VIDEO, "default", review.scenes, narrationTrackId = null)
        assertEquals(null to withoutTrack, review.narrationTrackId to targets.production.hash)
        // 읽거나 접수해도 대상은 그대로다
        assertNull(productions.findNarrationTrack(mine.start()))
        assertEquals(targets, mine.review().targets)
        assertNotEquals(targets, reviewed(channel).review().targets)
    }

    @Test
    fun `problems name the scene and do not hide the targets`() {
        mine.link(mine.scenes[0], voiceChecked = false)
        jdbc.sql("DELETE FROM scene_videos WHERE scene_id = ?").param(mine.scenes[1]).update()
        jdbc.changeTopic(mine.topic, "status = 'HOLD'")
        val review = mine.review()
        assertEquals(listOf(null, 1, 2), review.problems.map { it.sceneNo })
        assertEquals(mine.revision.id, review.targets.production.id)

        val speaking = newChannel()
        val appSpeech = defaultSettings.copy(voiceId = "fake-ko", chosenVoiceSource = VoiceSource.APP_SPEECH)
        assertTrue(settings.insert(speaking, 2, appSpeech, owner.id))
        assertEquals(listOf(null), reviewed(speaking).review().problems.map { it.sceneNo })
    }

    @Test
    fun `a script without an approval is still named but evidence must be approved first`() {
        listOf(Change.SCRIPT_REJECTED, Change.REVISION_ADDED).forEach { change ->
            assertNull(reviewed(channel).also { change.apply(it, jdbc) }.review().scriptApprovalId, "$change")
        }
        listOf(Change.EVIDENCE_REJECTED, Change.RESEARCH_ADDED).forEach { change ->
            val changed = reviewed(channel)
            change.apply(changed, jdbc)
            assertThrows(ApprovalStaleException::class.java, { changed.review() }, "$change")
        }
        val other = newChannel()
        assertThrows(ResourceNotFoundException::class.java) { transactions.execute { productions.lock(other, mine.content) } }
        assertThrows(ResourceNotFoundException::class.java) { mine.review(from = other) }
    }

    /** 대본의 문장이 고정한 회차가 아니면, 주제에 다른 유효한 근거 승인이 있어도 쓰지 않는다. */
    @Test
    fun `a linked script needs the approval of its own research`() {
        val none = ClaimEntry(ClaimPlace(ClaimTarget.TITLE, sceneSeq = null), NoClaimReason.OPINION)
        val linked = mine.script.link(none)
        val approval = mine.script.decide(linked)
        assertEquals(approval, mine.review().scriptApprovalId)
        val production = mine.start()
        assertNull(mine.findStop(production))

        // 같은 회차를 다시 승인해도 대본이 묶은 승인은 앞의 것이다
        mine.decideEvidence(REJECT)
        mine.decideEvidence()
        assertEquals(APPROVAL_STALE, mine.findStop(production))
        mine.script.decide(linked)

        mine.research(2)
        mine.decideEvidence(researchRevision = 2)
        assertThrows(ApprovalStaleException::class.java) { mine.review() }
        assertEquals(APPROVAL_STALE, mine.findStop(production))
    }

    /** 주제는 두 콘텐츠가 함께 쓴다. 유효한 주제 승인을 다시 묶어야 앞의 제작이 멈추지 않는다. */
    @Test
    fun `the review hands out the approvals that already cover its targets`() {
        assertEquals(null to null, mine.review().run { topicApprovalId to productionApprovalId })
        val production = mine.start()
        assertEquals(production.approvals.run { topic to this.production }, mine.review().run { topicApprovalId to productionApprovalId })
        assertEquals(production.approvals.topic, mine.start().approvals.topic)

        mine.link(mine.scenes[0])
        assertEquals(production.approvals.topic to null, mine.review().run { topicApprovalId to productionApprovalId })
        mine.decide(TOPIC, REJECT)
        assertNull(mine.review().topicApprovalId)
    }

    /** 자막 모양은 대본 승인의 해시에 없다. 다시 승인한 대본이 다른 모양을 고정했으면 앞의 제작 승인을 쓰지 않는다. */
    @Test
    fun `a new caption style needs a new production approval`() {
        mine.decide(PRODUCTION)
        val before = mine.review()
        val current = checkNotNull(settings.findCurrent(channel))
        assertTrue(settings.insert(channel, current.version + 1, current.values.copy(captionPresetId = "test-outline"), owner.id))
        assertEquals(before.targets, mine.review().targets, "승인에 고정한 설정을 쓴다")

        mine.script.decide(mine.revision, REJECT)
        mine.script.decide(mine.revision)
        val after = mine.review()
        assertEquals("test-outline", after.captionPresetId)
        assertEquals(before.targets.script, after.targets.script)
        assertNotEquals(before.targets.production, after.targets.production)
        assertNull(after.productionApprovalId)
    }

    @Test
    fun `production intake and execution inputs follow the bound script approval`() {
        val firstReviews = beans.getBean(FirstReviews::class.java)
        val actor = Actor(owner.id, owner.loginId, admin = false)

        fun start(approvalId: UUID, expected: ApprovedProductionSettings): Production {
            val review = firstReviews.get(actor, mine.content).review
            assertEquals(approvalId, review.scriptApprovalId)
            assertEquals(expected.version, review.settingsVersion)
            assertEquals(expected.values.voiceSource, review.voiceSource)
            assertEquals(expected.values.captionPresetId, review.captionPresetId)
            val seen = with(review.targets) {
                ReviewedTargets(
                    topic.hash, evidence.version, evidence.hash, script.version, script.hash, production.hash, review.settingsVersion,
                )
            }
            val request = IdempotentRequest("approveFirstReview", randomKey(), stableHash("test"))
            val result = firstReviews.approve(actor, mine.content, seen, request, "trace") {
                assertEquals(approvalId, it.job.revision?.approvalId)
                StoredResponse(202, it.production.id.toString())
            }
            val production = checkNotNull(productions.find(channel, UUID.fromString(result.body)))
            assertEquals(approvalId, production.approvals.script)
            assertNull(mine.findStop(production))
            assertEquals(expected, productions.findApprovedSettings(production))
            assertEquals(expected.values.captionPresetId, productions.findCaptionPreset(production))
            assertNull(productions.findNarrationTrack(production))
            return production
        }

        val initial = checkNotNull(settings.findCurrent(channel))
        val changed = initial.values.copy(
            captionPresetId = "test-outline", targetDurationSeconds = 60, targetSceneCount = 10,
            productionModePriority = listOf(ProductionMode.AI_VIDEO_INCLUDED, ProductionMode.IMAGE_CENTRIC),
        )
        assertTrue(settings.insert(channel, initial.version + 1, changed, owner.id))
        val original = ApprovedProductionSettings(initial.version, initial.values, initial.zoneId, initial.usingDefaults)
        val first = start(mine.scriptApproval, original)

        mine.script.decide(mine.revision, REJECT)
        val nextApproval = mine.script.decide(mine.revision)
        assertNotEquals(mine.scriptApproval, nextApproval)
        assertEquals(APPROVAL_STALE, mine.findStop(first))
        assertNull(productions.findApprovedSettings(first))
        assertNull(productions.findCaptionPreset(first))
        assertThrows(ApprovalStaleException::class.java) { productions.findNarrationTrack(first) }

        // 두 번째 접수 때도 채널의 최신 설정은 승인 당시와 다르다.
        val latest = initial.values.copy(voiceId = "fake-ko", chosenVoiceSource = VoiceSource.APP_SPEECH)
        assertTrue(settings.insert(channel, initial.version + 2, latest, owner.id))
        val updated = ApprovedProductionSettings(initial.version + 1, changed, initial.zoneId, usingDefaults = false)
        val second = start(nextApproval, updated)
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun `productions are numbered per content and read back with their approvals`() {
        assertNull(store.findCurrent(channel, mine.content))
        val first = mine.start()
        val second = mine.start()
        reviewed(channel).start()
        assertEquals(listOf(1, 2), listOf(first, second).map { it.productionNo })
        listOf(productions.find(channel, second.id), store.findCurrent(channel, mine.content)).forEach {
            assertEquals(second.fields(), it?.fields())
        }
        assertEquals(first.fields(), productions.find(channel, first.id)?.fields())
        assertEquals(listOf(channel, mine.content, mine.revision.id), second.run { listOf(channelId, contentId, revisionId) })
        assertEquals(mine.scriptApproval, second.approvals.script)
        val other = newChannel()
        assertNull(productions.find(other, first.id))
        assertNull(store.findCurrent(other, mine.content))
    }

    @Test
    fun `scenes are read in order with the videos linked now`() {
        val production = mine.start()
        val expected = sampleDraft.scenes.mapIndexed { index, scene ->
            ProductionScene(
                mine.scenes[index], index + 1, scene.durationMs, scene.caption, scene.narration,
                SceneClip(mine.clips[index], voiceChecked = true, VideoTool.MUSE, visibleWatermark = false, 720, 1280, 8000),
                scene.imagePrompt, scene.videoPrompt,
            )
        }
        assertEquals(expected, productions.findScenes(production))

        // 목소리 확인은 옛 파일의 것이다
        val replacement = mine.link(mine.scenes[1])
        jdbc.sql("UPDATE scene_videos SET asset_id = ? WHERE scene_id = ?").params(replacement, mine.scenes[0]).update()
        jdbc.sql("DELETE FROM scene_videos WHERE scene_id = ?").param(mine.scenes[1]).update()
        val clips = productions.findScenes(production).map { it.clip }
        assertEquals(listOf(replacement to false, null), clips.map { clip -> clip?.let { it.assetId to it.voiceChecked } })
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `each change after the review stops the production`(change: Change) {
        val production = mine.start()
        assertNull(mine.findStop(production))
        change.apply(mine, jdbc)
        assertEquals(change.stop, mine.findStop(production))
    }

    /** 앞서 한 승인을 묶은 제작이라, 앞 제작의 승인 네 건은 모두 유효한 마지막 결정으로 남는다. */
    @Test
    fun `only the last production of a content is current`() {
        val earlier = mine.decide(TOPIC)
        mine.decide(TOPIC)
        val production = mine.start()
        transactions.executeWithoutResult {
            store.append(channel, mine.content, mine.revision.id, production.approvals.copy(topic = earlier))
        }
        assertEquals(PRODUCTION_SUPERSEDED, mine.findStop(production))
    }

    @Test
    fun `a decision that got the lock first stops the production`() {
        val production = mine.start()
        val stop = jdbc.whileLocked(mine.topic, "topics") { waiting ->
            CompletableFuture.runAsync { mine.decideEvidence(REJECT) }
            waiting(1)
            CompletableFuture.supplyAsync { mine.findStop(production) }.also { waiting(2) }
        }
        assertEquals(PRODUCTION_SUPERSEDED, stop.get(20, TimeUnit.SECONDS))
    }

    /** 판정한 트랜잭션이 커밋할 때까지 결정과 편집이 기다린다. 그래서 유효하다는 답과 저장한 결과가 어긋나지 않는다. */
    @Test
    fun `decisions and edits wait until the checked result is committed`() {
        val production = mine.start()
        val waiting = transactions.execute {
            assertNull(productions.findStop(production))
            val late = listOf(
                CompletableFuture.runAsync { mine.decideEvidence(REJECT) }, CompletableFuture.runAsync { mine.script.edit() },
            )
            val blocked = "pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))"
            await().atMost(Duration.ofSeconds(20)).pollInSameThread().until { jdbc.count(blocked) == 2 }
            assertNull(productions.findStop(production), "기다리는 변경은 보이지 않는다")
            late
        }
        checkNotNull(waiting).forEach { it.get(20, TimeUnit.SECONDS) }
        assertEquals(APPROVAL_STALE, mine.findStop(production))
    }

    @Test
    fun `the locked reads need a transaction`() {
        val production = mine.start()
        assertThrows(IllegalTransactionStateException::class.java) { productions.lock(channel, mine.content) }
        assertThrows(IllegalTransactionStateException::class.java) { productions.findStop(production) }
    }

    private fun Production.fields() = listOf(id, channelId, contentId, revisionId, productionNo, approvals)

    private fun reviewed(channel: UUID) = ReviewedProduction(beans, Actor(owner.id, owner.loginId, admin = false), channel)

    private fun newChannel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
        jdbc.addMember(it, owner, "OWNER")
    }
}

/** 앱에는 주제를 바꾸는 길이 아직 없다. */
private fun JdbcClient.changeTopic(topic: UUID, change: String) {
    sql("UPDATE topics SET $change WHERE id = ?").param(topic).update()
}

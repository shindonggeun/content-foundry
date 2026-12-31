package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.application.service.SceneVideoLinks
import foundry.domainlayer.content.domain.model.SceneVideoInput
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAsset
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.hash.sha256Hex
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.addVideo
import foundry.support.assertError
import foundry.support.assetRights
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.clearedVideo
import foundry.support.confirmAssetRights
import foundry.support.confirmRights
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.effect
import foundry.support.newChannel
import foundry.support.newTopic
import foundry.support.rightsId
import foundry.support.trackId
import foundry.support.whileDeleting
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 파일 저장소가 꺼진 API에서 DB 기록만 확인한다. */
@PostgresApiTest
class AssetRetentionPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val check: AssetRetentionCheck,
) {
    private lateinit var owner: Actor
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    private fun TestUser.actor() = Actor(id, loginId, admin = false)

    @BeforeEach
    fun createChannel() {
        val user = jdbc.addUser(passwords, admin = true)
        owner = user.actor()
        session = user.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `recheck requires a caller transaction with fresh statement snapshots`() {
        val asset = jdbc.addAsset(channel)
        assertThrows(IllegalTransactionStateException::class.java) { check.recheck(owner, channel, asset) }
        val fixed = TransactionTemplate(requireNotNull(transactions.transactionManager)).apply {
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }
        assertThrows(IllegalStateException::class.java) {
            fixed.executeWithoutResult { check.recheck(owner, channel, asset) }
        }
    }

    @Test
    fun `only members with import permission see a ready asset in this channel`() {
        val asset = jdbc.addAsset(channel)
        val other = newChannel(port, session)
        val hidden = listOf(UUID.randomUUID(), jdbc.addAsset(other), jdbc.addAsset(channel, status = "PENDING"),
            jdbc.addAsset(channel, status = "EXPIRED"))
        hidden.forEach { id ->
            assertThrows(ResourceNotFoundException::class.java) { check.inspect(owner, channel, id) }
            assertThrows(ResourceNotFoundException::class.java) {
                transactions.executeWithoutResult { check.recheck(owner, channel, id) }
            }
        }
        val viewer = jdbc.addUser(passwords)
        assertThrows(ResourceNotFoundException::class.java) { check.inspect(viewer.actor(), channel, asset) }
        jdbc.addMember(channel, viewer, "VIEWER")
        assertThrows(ActionNotAllowedException::class.java) { check.inspect(viewer.actor(), channel, asset) }
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        val report = check.inspect(editor.actor(), channel, asset)
        assertEquals(emptySet<AssetReference>(), report.references)
        assertTrue(report.eligibleForDeletion)
    }

    @Test
    fun `two linked scenes retain approval context and published content without changing either`() {
        val script = ReviewedScript(beans, owner, channel)
        val revision = script.edit()
        val asset = linkVideo(revision.id)
        val approval = script.decide(revision)
        val scenes = jdbc.sql("SELECT id FROM scenes WHERE revision_id = ?").param(revision.id)
            .query(UUID::class.java).list()
        assertEquals(2, scenes.size)
        val uses = scenes.map { AssetReference(AssetReferenceKind.SCENE_VIDEO, requireNotNull(it)) }.toSet() +
            AssetReference(AssetReferenceKind.SCRIPT_APPROVAL_CONTEXT, approval)
        // 최종 승인/공개 API 대신 테스트 데이터의 상태만 바꾼다.
        for ((state, kind) in listOf(
            "APPROVED" to AssetReferenceKind.APPROVED_CONTENT_CONTEXT,
            "PUBLISHED" to AssetReferenceKind.PUBLISHED_CONTENT_CONTEXT,
        )) {
            jdbc.sql("UPDATE contents SET state = ? WHERE id = ?").params(state, script.content).update()
            val before = snapshot(asset)
            val report = check.inspect(owner, channel, asset)
            assertEquals(uses + AssetReference(kind, script.content), report.references)
            assertFalse(report.eligibleForDeletion)
            assertEquals(before, snapshot(asset))
        }
    }

    @Test
    fun `published content without recorded input provenance protects older uploads`() {
        val asset = jdbc.addAsset(channel, kind = "IMAGE")
        val script = ReviewedScript(beans, owner, channel)
        script.edit()
        jdbc.sql("UPDATE contents SET state = 'PUBLISHED', updated_at = now() WHERE id = ?")
            .param(script.content).update()

        val report = check.inspect(owner, channel, asset)
        assertEquals(setOf(AssetReference(AssetReferenceKind.APPROVED_MEDIA_UNVERIFIED, script.content)), report.references)
        assertFalse(report.eligibleForDeletion)
    }

    @Test
    fun `earlier revisions and archived contents still count`() {
        val script = ReviewedScript(beans, owner, channel)
        val first = script.edit()
        val asset = linkVideo(first.id)
        val approval = script.decide(first)
        script.edit()
        jdbc.sql("UPDATE contents SET archived_at = now() WHERE id = ?").param(script.content).update()
        val refs = check.inspect(owner, channel, asset).references
        assertEquals(2, refs.count { it.kind == AssetReferenceKind.SCENE_VIDEO })
        assertEquals(approval, refs.single { it.kind == AssetReferenceKind.SCRIPT_APPROVAL_CONTEXT }.id)
    }

    @Test
    fun `a claim source version sharing an asset UUID is not a file reference`() {
        val other = jdbc.addAsset(channel, kind = "IMAGE")
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        val track = createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201).trackId
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)

        // 웹 원문 버전과 같은 UUID를 가진 파일에도 명시적인 연결은 없다.
        val pack = claimPack(sourceVersion = other)
        beans.getBean(ClaimPackWriter::class.java).save(pack, emptyList())

        val rights = check.inspect(owner, channel, evidence).references.single()
        assertEquals(AssetReferenceKind.RIGHTS_EVIDENCE, rights.kind)
        transactions.executeWithoutResult {
            val linked = check.recheck(owner, channel, evidence)
            assertEquals(setOf(rights), linked.references)
            assertFalse(linked.eligibleForDeletion)

            assertTrue(check.recheck(owner, channel, other).eligibleForDeletion)
        }
    }

    @Test
    fun `recheck waits for a claim pack and sees its explicit file links after commit`() {
        val asset = jdbc.addAsset(channel, kind = "IMAGE")
        val pack = claimPack()
        val link = ClaimEvidenceAsset(UUID.randomUUID(), 1, 1, asset)
        val reference = AssetReference(AssetReferenceKind.CLAIM_EVIDENCE, link.id)
        val writer = beans.getBean(ClaimPackWriter::class.java)

        val report = afterCommit(
            first = { writer.save(pack, emptyList(), listOf(link)) },
            second = { check.recheck(owner, channel, asset) },
        )
        assertEquals(setOf(reference), report.references)
        assertFalse(report.eligibleForDeletion)
        assertEquals(setOf(reference), check.inspect(owner, channel, asset).references)
    }

    @Test
    fun `claim pack cannot link a file until a locked retention recheck finishes`() {
        val asset = jdbc.addAsset(channel, kind = "IMAGE")
        val pack = claimPack()
        val link = ClaimEvidenceAsset(UUID.randomUUID(), 1, 1, asset)
        val writer = beans.getBean(ClaimPackWriter::class.java)

        afterCommit(
            first = {
                assertTrue(check.recheck(owner, channel, asset).eligibleForDeletion)
            },
            second = { writer.save(pack, emptyList(), listOf(link)) },
        )
        assertEquals(
            setOf(AssetReference(AssetReferenceKind.CLAIM_EVIDENCE, link.id)),
            check.inspect(owner, channel, asset).references,
        )
    }

    private fun claimPack(sourceVersion: UUID = UUID.randomUUID()): ClaimPack {
        val url = "https://example.org/report"
        val body = "합성 원문"
        jdbc.sql(
            """
            INSERT INTO web_page_versions
                (id, channel_id, url, url_hash, version_no, content_hash, provider, media_type, body, truncated)
            VALUES (?, ?, ?, ?, 1, ?, 'HTTP', 'text/plain', ?, false)
            """,
        ).params(sourceVersion, channel, url, sha256Hex(url.toByteArray()), sha256Hex(body.toByteArray()), body).update()
        val revision = ResearchRevision(channel, newTopic(port, session, channel), 1)
        val subject = ClaimSubject(UUID.randomUUID(), 1, "시험 주장", "시험 범위", ClaimType.FACT)
        val source = ClaimEvidence(sourceVersion, "첫 문단", EvidenceRelation.SUPPORTS, url)
        return ClaimPack(revision, listOf(Claim(subject, listOf(source))))
    }

    @Test
    fun `music previous rights evidence and repeated effects in a plan remain visible`() {
        val music = jdbc.addAsset(channel)
        val track = createAudioTrack(port, session, channel, music).audioTrack(201).trackId
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        confirmRights(port, session, track).audioTrack(201)
        assertEquals(setOf(AssetReference(AssetReferenceKind.MUSIC, track)), check.inspect(owner, channel, music).references)
        val rights = check.inspect(owner, channel, evidence).references.single()
        assertEquals(AssetReferenceKind.RIGHTS_EVIDENCE, rights.kind)
        val sound = jdbc.addAsset(channel, durationMs = 1000)
        val effect = createAudioTrack(port, session, channel, sound, effect("TRANSITION")).audioTrack(201).trackId
        val script = ReviewedScript(beans, owner, channel)
        val revision = script.edit()
        val plan = UUID.randomUUID()
        transactions.executeWithoutResult {
            jdbc.sql(
                """
                INSERT INTO sound_plans (id, channel_id, content_id, revision_id, plan_no, input_hash, item_count)
                VALUES (?, ?, ?, ?, 1, repeat('a', 64), 2)
                """,
            ).params(plan, channel, script.content, revision.id).update()
            jdbc.sql(
                """
                INSERT INTO sound_plan_items (plan_id, channel_id, seq, role, track_id, start_ms, gain_db)
                SELECT ?, ?, n, 'EFFECT', ?, n * 2000, -12 FROM generate_series(1, 2) n
                """,
            ).params(plan, channel, effect).update()
        }
        assertEquals(
            setOf(AssetReference(AssetReferenceKind.EFFECT, effect), AssetReference(AssetReferenceKind.SOUND_PLAN, plan)),
            check.inspect(owner, channel, sound).references,
        )
    }

    /** 영상은 마지막 기록 하나로, 증빙은 앞 기록까지 센다. 거둔 뒤에도 둘 다 붙잡는다. */
    @Test
    fun `videos with a rights record and their evidence remain in use after a withdrawal`() {
        val video = jdbc.addVideo(channel)
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        val cleared = confirmAssetRights(port, session, video, clearedVideo(evidence)).assetRights(201).rightsId
        val withdrawn = confirmAssetRights(port, session, video).assetRights(201).rightsId
        assertEquals(
            setOf(AssetReference(AssetReferenceKind.ASSET_RIGHTS, withdrawn)), check.inspect(owner, channel, video).references,
        )
        assertEquals(
            setOf(AssetReference(AssetReferenceKind.ASSET_RIGHTS_EVIDENCE, cleared)),
            check.inspect(owner, channel, evidence).references,
        )
    }

    @Test
    fun `recheck waits for an uncommitted scene link and reads it after the lock is granted`() {
        val revision = ReviewedScript(beans, owner, channel).edit()
        val asset = readyVideo()
        val report = afterCommit(
            first = { insertVideos(asset, revision.id) },
            second = { check.recheck(owner, channel, asset) },
        )
        assertEquals(2, report.references.count { it.kind == AssetReferenceKind.SCENE_VIDEO })
        assertFalse(report.eligibleForDeletion)
    }

    @Test
    fun `recheck holds the ready asset until the caller commits`() {
        val revision = ReviewedScript(beans, owner, channel).edit()
        val asset = readyVideo()
        afterCommit(
            first = {
                assertTrue(check.recheck(owner, channel, asset).eligibleForDeletion)
            },
            second = { insertVideos(asset, revision.id) },
        )
        val report = check.inspect(owner, channel, asset)
        assertEquals(2, report.references.count { it.kind == AssetReferenceKind.SCENE_VIDEO })
    }

    /** 파일을 먼저 지우면 뒤의 연결은 기다렸다가 없는 파일로 거절된다. 500 도, 깨진 연결도 남지 않는다. */
    @Test
    fun `links started while the file is being deleted are refused as a missing file`() {
        val script = ReviewedScript(beans, owner, channel)
        val revision = script.edit()
        val scene = jdbc.sql("SELECT id FROM scenes WHERE revision_id = ? ORDER BY seq LIMIT 1").param(revision.id)
            .query(UUID::class.java).single()
        val video = readyVideo()
        val links = beans.getBean(SceneVideoLinks::class.java)
        whileDeleting("assets", video) {
            assertThrows(ResourceNotFoundException::class.java) {
                links.change(
                    owner, revision.id, scene, script.version,
                    SceneVideoInput(video, VideoTool.MUSE, false, 720, 1280, 10_000, hasAudio = null, voiceChecked = null), "trace",
                )
            }
        }
        assertEquals(0, jdbc.count("scene_videos WHERE channel_id = ?", channel))

        val sound = jdbc.addAsset(channel)
        val refused = whileDeleting("assets", sound) { createAudioTrack(port, session, channel, sound) }
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "/assetId")
        assertEquals(0, jdbc.count("audio_tracks WHERE channel_id = ?", channel))

        val track = createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201).trackId
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        val rights = whileDeleting("assets", evidence) { confirmRights(port, session, track, cleared(evidence)) }
        assertError(422, "UNPROCESSABLE_REQUEST", rights, "/evidenceAssetId")
        assertEquals(0, jdbc.count("audio_track_rights WHERE channel_id = ?", channel))

        val (kept, removed) = List(2) { jdbc.addVideo(channel) }
        val terms = jdbc.addAsset(channel, kind = "IMAGE")
        val unproven = whileDeleting("assets", terms) { confirmAssetRights(port, session, kept, clearedVideo(terms)) }
        assertError(422, "UNPROCESSABLE_REQUEST", unproven, "/evidenceAssetId")
        assertError(404, "RESOURCE_NOT_FOUND", whileDeleting("assets", removed) { confirmAssetRights(port, session, removed) })
        assertEquals(0, jdbc.count("asset_rights WHERE channel_id = ?", channel))
    }

    /** 앞 트랜잭션이 뒤 연결의 실제 차단자임을 확인한 뒤에만 커밋한다. */
    private fun <T : Any> afterCommit(first: () -> Unit, second: () -> T): T {
        val pid = CompletableFuture<Int>()
        lateinit var pending: CompletableFuture<T>
        transactions.executeWithoutResult {
            first()
            pending = CompletableFuture.supplyAsync {
                checkNotNull(transactions.execute {
                    pid.complete(jdbc.sql("SELECT pg_backend_pid()").query { rs, _ -> rs.getInt(1) }.single())
                    second()
                })
            }
            val waiter = pid.get(10, TimeUnit.SECONDS)
            // 트랜잭션에 묶인 같은 연결에서 확인해야 pg_backend_pid()가 앞 연결을 가리킨다.
            await().pollInSameThread().atMost(Duration.ofSeconds(10)).until {
                jdbc.count("pg_locks WHERE pid = ? AND NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid))", waiter) > 0
            }
        }
        return pending.get(20, TimeUnit.SECONDS)
    }

    private fun linkVideo(revision: UUID): UUID = readyVideo().also { insertVideos(it, revision) }

    private fun readyVideo(): UUID {
        val asset = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms,
                                source_mode, rights_status, status, expires_at, ready_at)
            VALUES (?, ?, 'VIDEO', 'video/mp4', ?, repeat('b', 64), 10, 10000,
                    'MOCK', 'NOT_PUBLISHABLE', 'READY', now() + interval '1 day', now())
            """,
        ).params(asset, channel, "channels/$channel/assets/$asset/original.mp4").update()
        return asset
    }

    private fun insertVideos(asset: UUID, revision: UUID) {
        val inserted = jdbc.sql(
            """
            INSERT INTO scene_videos (scene_id, channel_id, asset_id, tool, visible_watermark, width, height, duration_ms)
            SELECT id, channel_id, ?, 'MUSE', false, 720, 1280, 10000 FROM scenes WHERE revision_id = ?
            """,
        ).params(asset, revision).update()
        assertEquals(2, inserted)
    }

    private fun snapshot(asset: UUID) = jdbc.sql(
        """
        SELECT to_jsonb(a), to_jsonb(v), to_jsonb(p), to_jsonb(c)
        FROM assets a JOIN scene_videos v ON v.asset_id = a.id
        JOIN scenes s ON s.id = v.scene_id JOIN approvals p ON p.revision_id = s.revision_id
        JOIN contents c ON c.current_revision_id = p.revision_id
        WHERE a.id = ? ORDER BY s.id
        """,
    ).param(asset).query { rs, _ -> (1..4).map { rs.getString(it) } }.list()
}

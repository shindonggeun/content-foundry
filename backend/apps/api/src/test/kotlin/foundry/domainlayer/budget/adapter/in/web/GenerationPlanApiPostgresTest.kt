package foundry.domainlayer.budget.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.periodAt
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.json
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.sampleDraft
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.UUID

@PostgresApiTest
class GenerationPlanApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val settings: ProductionSettingsService,
    beans: BeanFactory,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val actor = Actor(owner.id, owner.loginId, admin = true)
    private val script = ReviewedScript(beans, actor, channel)
    private val revision = script.edit()

    private fun preview(version: Int = 3, who: TestSession = session, key: String = randomKey()) = request(
        port, "POST", "/api/v1/revisions/${revision.id}/generation-plans", *who.headers,
        "If-Match", "\"$version\"", "Idempotency-Key", key,
    )

    @Test
    fun `only editors can preview the current approved script at the reviewed version`() {
        assertError(409, "APPROVAL_STALE", preview(version = 2))
        script.decide(revision)
        val path = "/api/v1/revisions/${revision.id}/generation-plans"
        assertEquals(400, request(port, "POST", path, *session.headers, "Idempotency-Key", randomKey()).statusCode())
        assertEquals(
            400,
            request(port, "POST", path, *session.headers, "If-Match", "\"3\"", "Idempotency-Key", randomKey(),
                body = """{"remaining":1000}""").statusCode(),
        )
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        preview(who = editor.openSession(port)).json("GenerationPlanPreview")
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        newChannel(port, stranger)
        assertError(404, "RESOURCE_NOT_FOUND", preview(who = stranger))
        val viewer = jdbc.addUser(passwords)
        jdbc.addMember(channel, viewer, "VIEWER")
        assertError(403, "CHANNEL_ACCESS_DENIED", preview(who = viewer.openSession(port)))
        assertError(409, "VERSION_CONFLICT", preview(version = 2))
        script.edit()
        assertError(409, "APPROVAL_STALE", preview(version = 4))
    }

    /** 근거를 다시 승인해도 대본을 다시 승인하기 전에는 미리 보지 않는다. */
    @Test
    fun `preview of a linked script ends with its evidence approval`() {
        val claim = script.research(1).first()
        script.decideEvidence()
        script.decide(script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), claim)))
        preview(script.version).json("GenerationPlanPreview")
        for (decision in listOf(ApprovalDecision.REJECT, ApprovalDecision.APPROVE)) {
            script.decideEvidence(decision)
            assertError(409, "APPROVAL_STALE", preview(script.version))
        }
    }

    @Test
    fun `preview checks current limits returns expiring hashes and never reserves`() {
        val approved = listOf(ProductionMode.AI_VIDEO_INCLUDED, ProductionMode.IMAGE_CENTRIC)
        prefer(approved)
        val approval = script.decide(revision)
        // 승인 뒤 현재 설정을 바꿔도 이번 대본의 선택 순서는 바뀌지 않는다. 두 안을 모두 쓸 수 있어 순서가 고른다.
        prefer(approved.reversed())
        val month = checkNotNull(periodAt(PeriodUnit.MONTH, 1, UTC, Instant.now()))
        for (rate in rates.sortedBy { it.capability == "VIDEO" }) {
            if (rate.capability == "VIDEO") {
                val partial = preview().json("GenerationPlanPreview")["plans"]
                assertEquals("CONFIGURATION_MISSING", partial[0]["refusal"].asString())
                assertEquals("OBSERVATION_MISSING", partial[1]["refusal"].asString())
            }
            val account = UUID.randomUUID()
            jdbc.sql(
                """
                INSERT INTO provider_accounts (id, provider, label, source_mode, enabled)
                VALUES (?, ?, ?, 'OFFICIAL_API', true)
                """,
            ).params(account, rate.provider, "test-$account").update()
            jdbc.sql(
                """
                INSERT INTO provider_price_versions
                    (id, provider, model, capability, unit, cash_free, effective_at, checked_at)
                VALUES (?, ?, ?, ?, ?, true, now() - interval '1 minute', now())
                """,
            ).params(rate.price, rate.provider, "test-$account", rate.capability, rate.unit).update()
            jdbc.sql(
                """
                INSERT INTO quota_pools
                    (id, account_id, pool_kind, unit, period_key, starts_at, ends_at, period_unit,
                     reset_timezone, app_limit, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'MONTH', 'UTC', 1000, now())
                """,
            ).params(
                rate.pool, account, rate.capability, rate.unit, month.key,
                month.startsAt.atOffset(UTC), month.endsAt.atOffset(UTC),
            ).update()
        }

        fun refused(reason: String) {
            val result = preview().json("GenerationPlanPreview")
            assertTrue(result["selectedMode"].isNull)
            assertEquals(2, result["plans"].size())
            for (plan in result["plans"].values()) {
                assertEquals(reason, plan["refusal"].asString())
                assertTrue(plan["planHash"].isNull && plan["expiresAt"].isNull)
            }
        }
        refused("OBSERVATION_MISSING")
        for (rate in rates) {
            jdbc.sql(
                """
                INSERT INTO quota_observations
                    (id, pool_id, provider_remaining, observed_at, settled_watermark, recorded_at)
                VALUES (?, ?, 1000, now(), 0, now())
                """,
            ).params(UUID.randomUUID(), rate.pool).update()
        }
        val key = randomKey()
        val before = Instant.now()
        val result = preview(key = key).json("GenerationPlanPreview")
        assertEquals("${revision.id}", result["revisionId"].asString())
        assertEquals(3, result["contentVersion"].asInt())
        assertEquals("$approval", result["scriptApprovalId"].asString())
        assertEquals("AI_VIDEO_INCLUDED", result["selectedMode"].asString())
        val plans = result["plans"].values().toList()
        assertEquals(listOf("AI_VIDEO_INCLUDED", "IMAGE_CENTRIC"), plans.map { it["mode"].asString() })
        assertEquals(listOf(7, 0), plans.map { it["videoSeconds"].asInt() })
        assertEquals(listOf(1, 2), plans.map { it["imageCount"].asInt() })
        assertEquals(listOf("0.49", "0"), plans.map { it["videoCreditsUsd"].asString() })
        assertEquals(listOf("0.053", "0.106"), plans.map { it["imageCreditsUsd"].asString() })
        for (plan in plans) {
            assertEquals(sampleDraft.scenes.sumOf { it.narration.length }, plan["speechCharacters"].asInt())
            assertTrue(plan["refusal"].isNull)
            assertTrue(plan["planHash"].asString().matches(Regex("[0-9a-f]{64}")))
            val expiry = Instant.parse(plan["expiresAt"].asString())
            assertTrue(expiry > before && expiry <= month.endsAt)
        }
        assertNotEquals(plans.first()["planHash"], plans.last()["planHash"])
        assertEquals(result, preview(key = key).json("GenerationPlanPreview"))

        // 영상 가격 버전이 바뀌어도 이미지만 쓰는 안의 해시에는 영향이 없다.
        jdbc.sql(
            """
            INSERT INTO provider_price_versions
                (id, provider, model, capability, unit, cash_free, effective_at, checked_at)
            SELECT ?, provider, model, capability, unit, true, now(), now()
            FROM provider_price_versions WHERE id = ?
            """,
        ).params(UUID.randomUUID(), rates.single { it.capability == "VIDEO" }.price).update()
        val changed = preview().json("GenerationPlanPreview")["plans"]
        assertEquals("PRICE_UNAVAILABLE", changed[0]["refusal"].asString())
        assertTrue(changed[0]["planHash"].isNull)
        assertEquals(plans[1], changed[1])
        val speech = rates.single { it.unit == "CHARACTERS" }
        jdbc.sql("UPDATE quota_pools SET app_limit = 1, version = version + 1 WHERE id = ?").param(speech.pool).update()
        refused("EXHAUSTED")
        assertEquals(result, preview(key = key).json("GenerationPlanPreview"))
        for (rate in rates) {
            assertEquals(0, jdbc.count("provider_requests WHERE price_version_id = ?", rate.price))
            assertEquals(0, jdbc.count("budget_reservations WHERE pool_id = ?", rate.pool))
            assertEquals(0, jdbc.count("budget_ledger WHERE pool_id = ?", rate.pool))
        }
    }

    private fun prefer(modes: List<ProductionMode>) {
        val current = settings.get(actor, channel)
        settings.save(actor, channel, current.version, current.values.copy(productionModePriority = modes), "trace")
    }

    private class Rate(val provider: String, val capability: String, val unit: String) {
        val price: UUID = UUID.randomUUID()
        val pool: UUID = UUID.randomUUID()
    }

    companion object {
        private val rates = listOf(
            Rate("GOOGLE", "VIDEO", "USD"), Rate("OPENAI", "IMAGE", "USD"), Rate("GOOGLE", "SPEECH", "CHARACTERS"),
        )

        @JvmStatic
        @DynamicPropertySource
        fun settings(registry: DynamicPropertyRegistry) {
            val prefix = "foundry.generation-preview"
            for (rate in rates) {
                val name = rate.capability.lowercase()
                registry.add("$prefix.$name-pool-id") { rate.pool.toString() }
                registry.add("$prefix.$name-price-id") { rate.price.toString() }
            }
            registry.add("$prefix.usd-per-video-second") { "0.07" }
            registry.add("$prefix.usd-per-image") { "0.053" }
        }
    }
}

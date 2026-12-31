package foundry.domainlayer.budget.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.budget.domain.model.BudgetRequest
import foundry.domainlayer.budget.domain.model.PeriodUnit
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestAccount
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.poolUsage
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startDiscovery
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val EXTERNAL_ID = "external-canary"

/** 화면은 오래된 요청부터 보인다. 다른 테스트가 남긴 요청에 밀리지 않게 목록을 볼 요청은 이때 낸다. */
private val LONG_AGO: Instant = Instant.parse("2020-03-15T03:00:00Z")

/** 관리자의 예산 조회, 관측, 한도 정책, 공급사 요청 정산. P1-18, P1-19 의 관리자 부분이다. 공급사는 부르지 않는다. */
@PostgresApiTest
// 비밀번호 해시가 느려 관리자와 로그인을 테스트끼리 나눠 쓴다
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BudgetAdminPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val ledger: BudgetLedger,
) {
    private val admin = jdbc.addUser(passwords, admin = true)
    private val session = admin.openSession(port).also { verifyMfa(admin) }
    private val now: Instant = Instant.now()

    /** 관리자가 아니면 2단계 인증을 했어도, 자원이 있든 없든 같은 답이다. */
    @Test
    fun `only an administrator reaches any of it`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        val user = jdbc.addUser(passwords)
        val theirs = user.openSession(port)
        fun answers(accountId: UUID, poolId: UUID, requestId: UUID) = listOf(
            get("/budgets", theirs), get("/provider-accounts", theirs),
            observe(accountId, poolId, "1", session = theirs), policy(poolId, 1, "9", session = theirs),
            reconcile(requestId, account.receipt(sent), session = theirs),
        )
        repeat(2) {
            val missing = answers(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
            answers(account.id, pool, sent.id).zip(missing).forEach { (real, missing) ->
                assertError(403, "CHANNEL_ACCESS_DENIED", real)
                assertEquals(errorWithoutTraceId(real), errorWithoutTraceId(missing))
            }
            if (it == 0) verifyMfa(user)
        }
        assertEquals("1/0", jdbc.poolUsage(pool))
        assertEquals(0, jdbc.count("audit_log WHERE actor_id = ?", user.id))
    }

    /** 한도를 풀거나 다시 살 수 있게 하는 요청이다. 관측과 조회에는 요구하지 않는다. */
    @Test
    fun `changing a limit and closing a request need a recent second factor`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        val (late, never) = List(2) { jdbc.addUser(passwords, admin = true) }
        val sessions = listOf(late, never).map { it.openSession(port) }
        verifyMfa(late)
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '11 minutes' WHERE user_id = ?")
            .param(late.id).update()
        sessions.forEach { stale ->
            val refused = listOf(
                policy(pool, 1, "9", session = stale), policy(UUID.randomUUID(), 1, "9", session = stale),
                reconcile(sent.id, account.receipt(sent), session = stale),
                reconcile(UUID.randomUUID(), account.receipt(sent), session = stale),
            )
            refused.forEach { assertError(403, "RECENT_MFA_REQUIRED", it) }
            assertEquals(201, observe(account.id, pool, "1", session = stale).statusCode())
            assertEquals(200, get("/budgets", stale).statusCode())
        }
        // 저장된 응답도 관리자에게만 다시 준다
        val key = randomKey()
        val at = now()
        fun again() = observe(account.id, pool, "2", at, key, sessions.first())
        assertEquals(201, again().statusCode())
        jdbc.sql("UPDATE users SET is_admin = false WHERE id = ?").param(late.id).update()
        assertError(403, "CHANNEL_ACCESS_DENIED", again())
        assertEquals("1/0" to 1, jdbc.poolUsage(pool) to poolRow(pool)["version"].asInt())
    }

    /** 단위마다 예약, 불명, 실사용을 나눠 보이고 모르는 값은 null 이다. 공급사의 참조는 어디에도 없다. */
    @Test
    fun `overview keeps estimates, unknown results and actual usage apart`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val pool = account.pool("100", at = now)
        val hidden = account.pool("7", PeriodUnit.DAY, UsageUnit.CREDITS, at = now)
        val seenAt = now()
        assertEquals("90", observed(observe(account.id, pool, "90", at = seenAt))["available"].asString())
        account.held("1.5")
        account.submitted("2")
        ledger.markUnknown(account.submitted("4").id)
        val (charged, untold) = account.submitted("10") to account.submitted("10")
        account.settled(charged, "8", cash = "0.4")
        account.settled(untold, "3.25", cash = null)

        val view = overview()
        val shown = view["accounts"].values().single { it["id"].asString() == "${account.id}" }
        assertEquals(
            json("""{"cash":[{"currency":"USD","settled":"0.4"}],"cashUnknownSettlements":1,"provider":"FAKE","enabled":true}"""),
            shown.only("cash", "cashUnknownSettlements", "provider", "enabled"),
        )
        val pools = shown["pools"].values().associateBy { it["id"].asString() }
        assertEquals(setOf("$pool", "$hidden"), pools.keys)
        assertEquals(
            // 상한 100 - 11.25 - 7.5 와 관측 90 - 11.25 - 7.5 가운데 작은 것
            json(
                """
                {"appLimit":"100","reservedEstimate":"3.5","unknownEstimate":"4","settledActual":"11.25","available":"71.25",
                 "observation":{"providerRemaining":"90","observedAt":"$seenAt"},"blockedReason":"CASH_CHARGED","version":2,
                 "unit":"IMAGES","poolKind":"PER_MONTH"}
                """,
            ),
            pools.getValue("$pool").only(
                "appLimit", "reservedEstimate", "unknownEstimate", "settledActual", "available", "observation",
                "blockedReason", "version", "unit", "poolKind",
            ),
        )
        assertEquals(
            json("""{"reservedEstimate":"0","settledActual":"0","available":null,"observation":null,"blockedReason":null}"""),
            pools.getValue("$hidden").only("reservedEstimate", "settledActual", "available", "observation", "blockedReason"),
        )
    }

    /** 모른다고 보이는 동안에는 예약도 거절된다. */
    @Test
    fun `an old observation leaves the available amount unknown`() {
        val account = TestAccount(jdbc, SourceMode.MANUAL_IMPORT)
        val pool = account.pool("100", at = now)
        assertTrue(poolRow(pool)["available"].isNull)
        assertEquals(BudgetRefusal.OBSERVATION_MISSING, account.refusal("0.1"))
        fun seen(ago: Duration) = jdbc.sql(
            """
            INSERT INTO quota_observations (id, pool_id, provider_remaining, observed_at, settled_watermark, recorded_at)
            VALUES (?, ?, 40, ?, 0, now())
            """,
        ).params(UUID.randomUUID(), pool, (now - ago).atOffset(ZoneOffset.UTC)).update()
        seen(Duration.ofHours(24) + Duration.ofMinutes(1))
        assertTrue(poolRow(pool)["available"].isNull)
        assertEquals(BudgetRefusal.OBSERVATION_STALE, account.refusal("0.1"))
        assertEquals("40", poolRow(pool)["observation"]["providerRemaining"].asString())
        seen(Duration.ofHours(23))
        assertEquals("40", poolRow(pool)["available"].asString())
    }

    /** 화면이 보이는 양까지는 예약되고 그보다 조금이라도 많으면 거절된다. */
    @ParameterizedTest
    @CsvSource(
        "MOCK, 10, , 3.5", "MOCK, 4, , 0", "LOCAL, 10, , 3.5", "OFFICIAL_API, 10, 100, 3.5", "OFFICIAL_API, 10, 6, 1.5",
        "OFFICIAL_API, 10, 2, 0", "MANUAL_IMPORT, 10, 6, 1.5",
    )
    fun `the shown amount is the amount that can be reserved`(
        mode: SourceMode, limit: String, observed: String?, expected: String,
    ) {
        val account = TestAccount(jdbc, mode)
        val pool = account.pool("10", at = now)
        if (mode == SourceMode.OFFICIAL_API || mode == SourceMode.MANUAL_IMPORT) {
            assertEquals(201, observe(account.id, pool, "50").statusCode())
        }
        val cash = if (mode == SourceMode.MOCK) "0" else null
        account.settled(account.submitted("2"), "2", cash)
        val last = account.submitted("1")
        account.held("2")
        ledger.markUnknown(account.submitted("1.5").id)
        // 관측 전에 정산한 것은 관측에 이미 들어 있고, 뒤에 정산한 것은 빠진다
        if (observed != null) assertEquals(201, observe(account.id, pool, observed).statusCode())
        account.settled(last, "1", cash)
        if (limit != "10") assertEquals(200, policy(pool, 1, limit).statusCode())

        assertEquals(expected, poolRow(pool)["available"].asString())
        assertEquals(BudgetRefusal.EXHAUSTED, account.refusal("${BigDecimal(expected) + BigDecimal("0.000000001")}"))
        if (BigDecimal(expected).signum() > 0) account.held(expected)
    }

    /** 닫히지 않은 요청이 남은 지난 기간도 보인다. 그 기간에는 더 예약할 수 없어 남은 양은 null 이다. */
    @Test
    fun `an open request keeps its past period in view`() {
        val account = TestAccount(jdbc)
        val past = account.pool("5", at = LONG_AGO)
        val command = account.command("2").copy(jobId = UUID.randomUUID())
        val sent = held(command, LONG_AGO)
        assertTrue(ledger.markSubmitting(sent.id, LONG_AGO))
        account.held("1")

        assertEquals(account.periods(PeriodUnit.MONTH).map { "$it" }.toSet(), account.shownPools())
        assertEquals("2" to true, poolRow(past).let { it["reservedEstimate"].asString() to it["available"].isNull })
        fun shown() = overview()["unresolvedRequests"].values().single { it["id"].asString() == "${sent.id}" }
        val before = shown()
        val expected = json(
            """
            {"id":"${sent.id}","requestKey":"${sent.requestKey}","jobId":"${command.jobId}","accountId":"${account.id}",
             "provider":"FAKE","sourceMode":"MOCK","model":"${account.model}","capability":"IMAGE","unit":"IMAGES",
             "estimatedMax":"2","state":"SUBMITTED","accepted":false,"createdAt":"$LONG_AGO"}
            """,
        )
        assertEquals(expected, before)
        ledger.recordSubmission(sent.id, ProviderRequestRef(EXTERNAL_ID))
        assertTrue(shown()["accepted"].booleanValue())

        assertReconciled(true, "SETTLED", reconcile(sent.id, account.receipt(sent)))
        assertFalse("$past" in account.shownPools())
        assertFalse(overview()["unresolvedRequests"].values().any { it["id"].asString() == "${sent.id}" })
    }

    @Test
    fun `unresolved requests stop at the limit and say so`() {
        fun open() = jdbc.count("provider_requests WHERE state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN')")
        fun OverviewList.assertHonest() = assertEquals(open() > BudgetAdmin.MAX_UNRESOLVED, truncated)
        unresolved().assertHonest()
        val account = TestAccount(jdbc)
        // 하나씩 예약하면 느려 요청 행만 넣는다. 목록은 예약을 보지 않는다. 새 버전의 worker 가 쓴 기능 이름도 그대로 보인다
        jdbc.sql(
            """
            INSERT INTO provider_requests
                (id, request_key, account_id, price_version_id, model, capability, unit, estimated_max, input_hash, created_at)
            SELECT gen_random_uuid(), 'many:' || a.id || ':' || i, a.id, p.id, p.model, 'NEWER_THAN_THIS_BUILD', p.unit, 1,
                repeat('0', 64), TIMESTAMPTZ '2019-01-01 00:00:00Z' + i * INTERVAL '1 second'
            FROM provider_accounts a, provider_price_versions p, generate_series(1, ?) i WHERE a.id = ? AND p.model = ?
            """,
        ).params(BudgetAdmin.MAX_UNRESOLVED + 1, account.id, account.model).update()
        try {
            val sent = jdbc.sql("SELECT id::text FROM provider_requests WHERE account_id = ? ORDER BY created_at")
                .param(account.id).query(String::class.java).list()
            val shown = unresolved()
            assertEquals(sent.dropLast(1), shown.ids)
            assertTrue(shown.truncated)
        } finally {
            jdbc.sql("UPDATE provider_requests SET state = 'RELEASED', actual = 0, closed_at = now() WHERE account_id = ?")
                .param(account.id).update()
        }
        unresolved().assertHonest()
    }

    @Test
    fun `accounts list the prices that apply now`() {
        val account = TestAccount(jdbc, enabled = false)
        account.price(UsageUnit.CREDITS)
        fun price(ago: Duration, amount: String) = jdbc.sql(
            """
            INSERT INTO provider_price_versions (id, provider, model, capability, unit, cash_free, price_per_unit, currency,
                effective_at, checked_at, source_url)
            VALUES (?, 'FAKE', ?, 'IMAGE', 'IMAGES', false, ?, 'USD', ?, ?, 'https://example.com/pricing')
            """,
        ).params(
            UUID.randomUUID(), account.model, BigDecimal(amount), (now - ago).atOffset(ZoneOffset.UTC),
            LONG_AGO.atOffset(ZoneOffset.UTC),
        ).update()
        price(Duration.ofDays(2), "0.05")
        price(Duration.ofDays(1), "0.040")
        price(Duration.ofDays(-1), "0.03")

        val response = get("/provider-accounts")
        val shown = body(response, "ProviderAccountList")["items"].values().single { it["id"].asString() == "${account.id}" }
        assertEquals(json("""{"provider":"FAKE","label":"${account.id}","sourceMode":"MOCK","enabled":false}"""),
            shown.only("provider", "label", "sourceMode", "enabled"))
        val prices = shown["prices"].values().filter { it["model"].asString() == account.model }.associateBy { it["unit"].asString() }
        assertEquals(setOf("IMAGES", "CREDITS"), prices.keys)
        assertEquals(
            json(
                """
                {"cashFree":false,"pricePerUnit":"0.04","currency":"USD","checkedAt":"$LONG_AGO",
                 "sourceUrl":"https://example.com/pricing"}
                """,
            ),
            prices.getValue("IMAGES").only("cashFree", "pricePerUnit", "currency", "checkedAt", "sourceUrl"),
        )
        assertEquals(
            json("""{"cashFree":true,"pricePerUnit":null,"currency":null,"sourceUrl":null}"""),
            prices.getValue("CREDITS").only("cashFree", "pricePerUnit", "currency", "sourceUrl"),
        )
    }

    @Test
    fun `an observation is recorded once for its own account`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val pool = account.pool("5", at = now)
        val (key, at) = randomKey() to now()
        val first = observe(account.id, pool, "3.5", at, key)
        val seen = observed(first)
        assertEquals(json("""{"poolId":"$pool","providerRemaining":"3.5","observedAt":"$at","available":"3.5"}"""),
            seen.only("poolId", "providerRemaining", "observedAt", "available"))
        assertEquals(first.body(), observe(account.id, pool, "3.5", at, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", observe(account.id, pool, "4", at, key))
        assertEquals(
            json("""{"poolId":"$pool","providerRemaining":"3.5","observedAt":"$at"}"""),
            audited("QUOTA_OBSERVATION_RECORDED", seen["id"].asString()).single(),
        )

        val other = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        assertError(404, "RESOURCE_NOT_FOUND", observe(other.id, pool, "4"))
        assertError(404, "RESOURCE_NOT_FOUND", observe(account.id, UUID.randomUUID(), "4"))
        assertError(404, "RESOURCE_NOT_FOUND", observe(UUID.randomUUID(), pool, "4"))
        assertError(422, "UNPROCESSABLE_REQUEST", observe(account.id, pool, "4", at), "/observedAt")
        assertError(422, "UNPROCESSABLE_REQUEST", observe(account.id, pool, "4", "${now + Duration.ofDays(9)}"), "/observedAt")
        assertEquals(1, jdbc.count("quota_observations WHERE pool_id = ?", pool))
    }

    /** 끝난 기간의 한도를 보고 등록해도 지금 기간에 적히고, 응답이 그 한도를 알려 준다. */
    @Test
    fun `an observation of an ended period opens the current one`() {
        val account = TestAccount(jdbc, SourceMode.OFFICIAL_API)
        val past = account.pool("5", at = LONG_AGO)
        assertTrue(poolRow(past)["available"].isNull)
        val seen = observed(observe(account.id, past, "3"))
        val current = account.periods(PeriodUnit.MONTH).last()
        assertNotEquals(past, current)
        assertEquals("$current" to "3", seen["poolId"].asString() to seen["available"].asString())
        assertEquals(setOf("$current"), account.shownPools())
        val audited = audited("QUOTA_OBSERVATION_RECORDED", UUID.fromString(seen["id"].asString())).single()
        assertEquals("$current" to "$past", audited["poolId"].asString() to audited["requestedPoolId"].asString())
        assertError(422, "UNPROCESSABLE_REQUEST", observe(account.id, past, "3"), "/poolId")
    }

    @Test
    fun `a policy change needs the version that was read`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        assertError(400, "VALIDATION_FAILED", put(pool, null, """{"appLimit":"9","blocked":true}"""), "If-Match")
        assertError(400, "VALIDATION_FAILED", put(pool, "*", """{"appLimit":"9","blocked":true}"""), "If-Match")
        assertError(409, "VERSION_CONFLICT", policy(pool, 2, "9"))
        assertError(404, "RESOURCE_NOT_FOUND", policy(UUID.randomUUID(), 1, "9"))

        val same = policy(pool, 1, "5")
        assertEquals("\"1\"" to 1, etag(same) to body(same, "QuotaPool")["version"].asInt())
        assertEquals(emptyList<JsonNode>(), audited("QUOTA_POOL_POLICY_CHANGED", pool))

        val changed = policy(pool, 1, "0.5", blocked = true)
        assertEquals("\"2\"", etag(changed))
        assertEquals(poolRow(pool), body(changed, "QuotaPool"))
        assertEquals(json("""{"appLimit":"0.5","blockedReason":"MANUAL","available":"0.5"}"""),
            poolRow(pool).only("appLimit", "blockedReason", "available"))
        assertEquals("\"2\"", etag(policy(pool, 2, "0.5", blocked = true)))
        assertError(409, "VERSION_CONFLICT", policy(pool, 1, "9"))
        assertEquals("\"3\"", etag(policy(pool, 2, "100")))
        assertEquals(
            listOf(
                json("""{"fromAppLimit":"5","toAppLimit":"0.5","toBlockedReason":"MANUAL"}"""),
                json("""{"fromAppLimit":"0.5","toAppLimit":"100","fromBlockedReason":"MANUAL"}"""),
            ),
            audited("QUOTA_POOL_POLICY_CHANGED", pool),
        )

        // P3-24. DB 의 상한과 같은 값에서 500 이 아니라 422 다
        val characters = account.pool("5", unit = UsageUnit.CHARACTERS, at = now)
        assertError(422, "UNPROCESSABLE_REQUEST", policy(characters, 1, "500001"), "/appLimit")
        assertEquals("\"2\"", etag(policy(characters, 1, "500000")))
    }

    /** 다음 기간이 시작한 뒤에 지난 기간을 바꾸면 지금 한도는 그대로인데 성공으로 보인다. */
    @Test
    fun `the policy of a past period cannot change`() {
        val account = TestAccount(jdbc)
        val past = account.pool("5", at = LONG_AGO)
        account.held()
        assertError(409, "VERSION_CONFLICT", policy(past, 1, "9"))
        assertEquals("\"2\"", etag(policy(account.periods(PeriodUnit.MONTH).last(), 1, "9")))
    }

    @Test
    fun `an amount is a plain decimal of the contract`() {
        val pool = UUID.randomUUID()
        listOf("-1", "1e3", "01", "1.0", "1.", "+1", " 1", "1234567890123", "0.1234567891", "NaN", "").forEach { amount ->
            assertError(400, "VALIDATION_FAILED", policy(pool, 1, amount), "/appLimit")
            assertError(400, "VALIDATION_FAILED", observe(UUID.randomUUID(), pool, amount), "/providerRemaining")
        }
    }

    @Test
    fun `bodies carry only the documented fields and types`() {
        val pool = UUID.randomUUID()
        assertError(400, "VALIDATION_FAILED", put(pool, "\"1\"", """{"appLimit":5,"blocked":"true"}"""), "/appLimit", "/blocked")
        assertError(400, "VALIDATION_FAILED", put(pool, "\"1\"", """{"appLimit":"5","version":1}"""), "/blocked", "/version")
        assertError(400, "VALIDATION_FAILED", observe(pool, pool, "1", "2026-02-30T00:00:00Z"), "/observedAt")
        assertError(400, "VALIDATION_FAILED", observe(pool, pool, "1", "2026-12-01T00:00:00+09:00"), "/observedAt")
    }

    /** 보냈을 수 있는 요청의 해제에만 확인이 필요하다. 다른 키로 다시 보내면 바뀐 것이 없다고 답한다. */
    @ParameterizedTest
    @CsvSource("RESERVED, RELEASED, false", "SUBMITTED, RELEASED, true", "UNKNOWN, RELEASED, true", "SUBMITTED, SETTLED, false",
        "UNKNOWN, SETTLED, false")
    fun `a confirmed receipt closes the request once`(from: String, outcome: String, confirmed: Boolean) {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.requestIn(from)
        val receipt = account.receipt(sent, outcome)
        if (confirmed) {
            listOf(null, false).forEach {
                assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, receipt, it), "/confirmedNotAccepted")
            }
            assertEquals("1/0", jdbc.poolUsage(pool))
        }
        val key = randomKey()
        val closed = reconcile(sent.id, receipt, confirmed, key)
        assertReconciled(true, outcome, closed)
        assertEquals(closed.body(), reconcile(sent.id, receipt, confirmed, key).body())
        val other = receipt + ("observedAt" to "${now()}")
        assertError(409, "IDEMPOTENCY_CONFLICT", reconcile(sent.id, other, confirmed, key))
        assertReconciled(false, outcome, reconcile(sent.id, other))
        assertEquals(listOf(outcome), account.states())
        assertEquals(if (outcome == "SETTLED") "0/1" else "0/0", jdbc.poolUsage(pool))
        val actual = if (outcome == "SETTLED") "1" else "0"
        assertEquals(
            json(
                """
                {"settlement":"APPLIED","from":"$from","outcome":"$outcome","actual":"$actual","cashAmount":"0",
                 "currency":"USD","observedAt":"2026-12-15T03:00:00Z","confirmedNotAccepted":"$confirmed"}
                """,
            ),
            audited("PROVIDER_REQUEST_RECONCILED", sent.id).single(),
        )
    }

    /** 접수한 기록이 있으면 접수되지 않았다는 확인이 틀린 것이다. 풀면 다시 산다. 쓴 것이 없으면 사용량 0 으로 닫는다. */
    @ParameterizedTest
    @ValueSource(strings = ["SUBMITTED", "UNKNOWN"])
    fun `an accepted request is settled at zero, never released`(state: String) {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        ledger.recordSubmission(sent.id, ProviderRequestRef(EXTERNAL_ID))
        if (state == "UNKNOWN") ledger.markUnknown(sent.id)
        listOf(null, true).forEach {
            val answer = reconcile(sent.id, account.receipt(sent, "RELEASED"), confirmed = it)
            assertError(422, "UNPROCESSABLE_REQUEST", answer, "/confirmedNotAccepted")
            assertTrue("SETTLED" in answer.body(), answer.body())
        }
        assertEquals("1/0" to listOf(state), jdbc.poolUsage(pool) to account.states())

        assertReconciled(true, "SETTLED", reconcile(sent.id, account.receipt(sent, actual = "0")))
        assertEquals("0/0" to listOf("SETTLED"), jdbc.poolUsage(pool) to account.states())
        assertFalse(EXTERNAL_ID in audited("PROVIDER_REQUEST_RECONCILED", sent.id).single().toString())
    }

    /** 거절해도 더 큰 사용량의 차단과 알림은 커밋된다. 같은 키로 다시 보내도 답이 같고 알림은 하나다. */
    @ParameterizedTest
    @CsvSource("SETTLED, UNEXPECTED_USAGE, 0", "RELEASED, UNEXPECTED_USAGE, 0", "SETTLED, CASH_CHARGED, 0.4")
    fun `a larger usage than the closed one is refused but still blocks the pool`(closed: String, reason: String, cash: String) {
        val account = TestAccount(jdbc, if (cash == "0") SourceMode.MOCK else SourceMode.LOCAL)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        assertReconciled(true, closed, reconcile(sent.id, account.receipt(sent, closed), confirmed = true))
        assertTrue(poolRow(pool)["blockedReason"].isNull)
        val usage = jdbc.poolUsage(pool)

        val key = randomKey()
        val more = account.receipt(sent, actual = if (cash == "0") "2" else "1", cash = cash)
        repeat(2) { assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, more, key = key), "/receipt") }
        assertEquals(reason, poolRow(pool)["blockedReason"].asString())
        assertEquals(usage to listOf(closed), jdbc.poolUsage(pool) to account.states())
        assertEquals(BudgetRefusal.POOL_BLOCKED, account.refusal("1"))
        val subject = "provider-request:${sent.id}:more:${more["actual"]}:$cash:USD"
        assertEquals(1, jdbc.count("notifications WHERE event_id = ?", UUID.nameUUIDFromBytes(subject.toByteArray())))
        assertEquals(0, jdbc.count("idempotent_requests WHERE idempotency_key = ?", key))
        val audited = audited("PROVIDER_REQUEST_RECONCILED", sent.id)
        assertEquals(listOf("APPLIED", "CONFLICT", "CONFLICT"), audited.map { it["settlement"].asString() })
    }

    /** 적은 값보다 작다는 영수증은 차단할 이유가 없다. 그래도 성공으로 답하지 않는다. */
    @Test
    fun `a smaller usage than the closed one is refused and blocks nothing`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted("2")
        assertReconciled(true, "SETTLED", reconcile(sent.id, account.receipt(sent, actual = "2")))
        assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, account.receipt(sent, actual = "1")), "/receipt")
        assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, account.receipt(sent, "RELEASED"), true), "/receipt")
        assertTrue(poolRow(pool)["blockedReason"].isNull)
        assertEquals("0/2", jdbc.poolUsage(pool))
    }

    @Test
    fun `a receipt of another request changes nothing`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        val receipt = account.receipt(sent)
        mapOf(
            "requestKey" to "other", "provider" to "OTHER", "sourceMode" to "LOCAL", "capability" to "RESEARCH",
            "unit" to "CREDITS", "estimatedMax" to "2",
        ).forEach { (field, value) ->
            assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, receipt + (field to value)), "/receipt/$field")
        }
        assertError(404, "RESOURCE_NOT_FOUND", reconcile(UUID.randomUUID(), receipt))
        assertEquals("1/0" to listOf("SUBMITTED"), jdbc.poolUsage(pool) to account.states())

        val unsent = account.held()
        assertError(422, "UNPROCESSABLE_REQUEST", reconcile(unsent.id, account.receipt(unsent)), "/receipt/outcome")
        assertEquals(0, jdbc.count("audit_log WHERE entity_id IN (?, ?)", sent.id, unsent.id))
    }

    /** 필드마다의 규칙은 `ContractFixtureTest` 가 본다. 여기서는 틀린 필드를 알려 주는 400 으로 나가는지 본다. */
    @Test
    fun `a malformed receipt is a client error`() {
        val account = TestAccount(jdbc)
        account.pool("5", at = now)
        val sent = account.submitted()
        listOf(
            "outcome" to "UNKNOWN", "actual" to "1.0", "actual" to "-1", "actual" to null, "currency" to "usd",
            "currency" to null, "cashAmount" to "0.1", "capability" to "RENDER", "observedAt" to "2026-02-30T00:00:00Z",
        ).forEach { (field, value) ->
            val answer = reconcile(sent.id, account.receipt(sent) + (field to value))
            assertError(400, "VALIDATION_FAILED", answer, "/receipt/$field")
        }
        assertEquals(listOf("SUBMITTED"), account.states())
    }

    /** 앞의 실행이 아직 보낼 수 있으면 닫지 않는다. 작업 API 가 `REDISPATCH` 를 막는 것과 같은 때다. */
    @Test
    fun `a request of a job that may still send stays open`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val job = newJob()
        val sent = held(account.command().copy(jobId = job), now)
        assertTrue(ledger.markSubmitting(sent.id, now))
        fun release() = reconcile(sent.id, account.receipt(sent, "RELEASED"), confirmed = true)
        fun refused() = assertError(422, "UNPROCESSABLE_REQUEST", release(), "requestId")
        set(job, "RUNNING", "1 minute")
        refused()
        // lease 가 지났어도 복구가 작업을 되돌리기 전에는 실행 중이다
        set(job, "RUNNING", "-1 minute")
        refused()
        listOf("CANCELLED", "NEEDS_RECONCILIATION").forEach {
            set(job, it, "1 minute")
            refused()
        }
        assertEquals("1/0", jdbc.poolUsage(pool))
        set(job, "NEEDS_RECONCILIATION", "-1 second")
        assertReconciled(true, "RELEASED", release())
        // 닫힌 요청은 바뀌지 않으므로 다시 실행하는 작업이어도 견준다
        set(job, "RUNNING", "1 minute")
        assertReconciled(false, "RELEASED", release())
        set(job, "CANCELLED", "-1 second")
    }

    @ParameterizedTest
    @ValueSource(strings = ["READY", "RETRY_WAIT", "FAILED", "CANCELLED", "SUCCEEDED", "gone"])
    fun `a request of a job that no longer runs can be closed`(status: String) {
        val account = TestAccount(jdbc)
        account.pool("5", at = now)
        val job = if (status == "gone") UUID.randomUUID() else newJob().also { set(it, status, "-1 second") }
        val sent = held(account.command().copy(jobId = job), now)
        assertTrue(ledger.markSubmitting(sent.id, now))
        assertReconciled(true, "SETTLED", reconcile(sent.id, account.receipt(sent)))
    }

    /** 작업을 시작하는 트랜잭션이 먼저 잡았으면 그 커밋을 기다렸다가 본다. */
    @Test
    fun `a job that starts meanwhile is seen as running`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val job = newJob()
        val sent = held(account.command().copy(jobId = job), now)
        TestPostgres.connect().use { starting ->
            starting.autoCommit = false
            starting.createStatement().use { it.executeUpdate(setSql(job, "RUNNING", "1 minute")) }
            val answer = CompletableFuture.supplyAsync { reconcile(sent.id, account.receipt(sent, "RELEASED")) }
            await().atMost(Duration.ofSeconds(9)).until { starting.blocksAnother() }
            starting.commit()
            assertError(422, "UNPROCESSABLE_REQUEST", answer.get(20, TimeUnit.SECONDS), "requestId")
        }
        assertEquals("1/0", jdbc.poolUsage(pool))
        set(job, "CANCELLED", "-1 second")
    }

    @Test
    fun `nothing changes when the audit record cannot be written`() {
        val account = TestAccount(jdbc)
        val pool = account.pool("5", at = now)
        val sent = account.submitted()
        val key = randomKey()
        fun reconcile() = reconcile(sent.id, account.receipt(sent), key = key)
        fun failing(block: () -> Unit) = jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${admin.id}'", block)
        failing {
            assertError(500, "INTERNAL_ERROR", observe(account.id, pool, "1"))
            assertError(500, "INTERNAL_ERROR", policy(pool, 1, "9"))
            assertError(500, "INTERNAL_ERROR", reconcile())
        }
        assertEquals(0, jdbc.count("quota_observations WHERE pool_id = ?", pool))
        assertEquals("5" to "\"1\"", poolRow(pool)["appLimit"].asString() to etag(policy(pool, 1, "5")))
        assertEquals("1/0" to listOf("SUBMITTED"), jdbc.poolUsage(pool) to account.states())
        assertReconciled(true, "SETTLED", reconcile())

        // 차단을 커밋하지 못했으면 422 로 끝내지 않는다. 다시 보내야 차단이 남는다
        val more = account.receipt(sent, actual = "2")
        failing { assertError(500, "INTERNAL_ERROR", reconcile(sent.id, more)) }
        assertTrue(poolRow(pool)["blockedReason"].isNull)
        assertError(422, "UNPROCESSABLE_REQUEST", reconcile(sent.id, more), "/receipt")
        assertEquals("UNEXPECTED_USAGE", poolRow(pool)["blockedReason"].asString())
    }

    private class OverviewList(val ids: List<String>, val truncated: Boolean)

    private fun unresolved() = overview().let { view ->
        OverviewList(
            view["unresolvedRequests"].values().map { it["id"].asString() }, view["unresolvedRequestsTruncated"].booleanValue(),
        )
    }

    private fun verifyMfa(user: TestUser) {
        jdbc.sql("INSERT INTO user_mfa (user_id, key_id, secret_ciphertext, enabled_at) VALUES (?, '0123456789abcdef', ?, now())")
            .params(user.id, ByteArray(48)).update()
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() WHERE user_id = ?").param(user.id).update()
    }

    /** DB 가 저장하는 정밀도로 자른 지금. */
    private fun now(): Instant = jdbc.sql("SELECT clock_timestamp()").query { rs, _ ->
        rs.getObject(1, OffsetDateTime::class.java).toInstant()
    }.single()

    private fun TestAccount.command(estimatedMax: String = "1") = UUID.randomUUID().let {
        ReserveCommand(
            "$it:1", it, id, "FAKE", sourceMode, model, Capability.IMAGE, UsageUnit.IMAGES, BigDecimal(estimatedMax),
            stableHash("바다"),
        )
    }

    private fun held(command: ReserveCommand, at: Instant): BudgetRequest =
        (ledger.reserve(command, at) as Reservation.Held).request

    private fun TestAccount.held(estimatedMax: String = "1") = held(command(estimatedMax), Instant.now())

    private fun TestAccount.submitted(estimatedMax: String = "1") =
        held(estimatedMax).also { assertTrue(ledger.markSubmitting(it.id, Instant.now())) }

    private fun TestAccount.requestIn(state: String) = when (state) {
        "RESERVED" -> held()
        else -> submitted().also { if (state == "UNKNOWN") ledger.markUnknown(it.id) }
    }

    private fun TestAccount.refusal(amount: String) =
        (ledger.reserve(command(amount), Instant.now()) as? Reservation.Refused)?.reason

    /** 이 계정의 요청에 맞는 영수증. [cash] 가 null 이면 현금을 적지 않는다. */
    private fun TestAccount.receipt(
        sent: BudgetRequest, outcome: String = "SETTLED", actual: String = if (outcome == "SETTLED") "1" else "0",
        cash: String? = "0",
    ): Map<String, Any?> = mapOf(
        "schemaVersion" to 1, "requestKey" to sent.requestKey, "provider" to "FAKE", "capability" to "IMAGE",
        "unit" to "IMAGES", "estimatedMax" to sent.estimatedMax.stripTrailingZeros().toPlainString(), "actual" to actual,
        "outcome" to outcome, "sourceMode" to sourceMode.name, "observedAt" to "2026-12-15T03:00:00Z",
    ) + if (cash == null) emptyMap() else mapOf("cashAmount" to cash, "currency" to "USD")

    private fun TestAccount.settled(sent: BudgetRequest, actual: String, cash: String?) =
        assertReconciled(true, "SETTLED", reconcile(sent.id, receipt(sent, actual = actual, cash = cash)))

    private fun TestAccount.shownPools(): Set<String> = overview()["accounts"].values().single { it["id"].asString() == "$id" }["pools"].values()
        .map { it["id"].asString() }.toSet()

    private fun newJob(): UUID {
        val started = startDiscovery(port, session, newChannel(port, session))
        return UUID.fromString(Contracts.json.readTree(started.body())["jobId"].asString())
    }

    /** RUNNING 이면 lease 가 [until] 에, 아니면 다음 실행이 [until] 에 온다. */
    private fun setSql(job: UUID, status: String, until: String) = if (status == "RUNNING") {
        "UPDATE jobs SET status = 'RUNNING', lease_token = gen_random_uuid(), worker_id = 'test-worker', " +
            "lease_until = now() + INTERVAL '$until' WHERE id = '$job'"
    } else {
        "UPDATE jobs SET status = '$status', lease_token = NULL, worker_id = NULL, lease_until = NULL, " +
            "next_run_at = now() + INTERVAL '$until' WHERE id = '$job'"
    }

    private fun set(job: UUID, status: String, until: String) = assertEquals(1, jdbc.sql(setSql(job, status, until)).update())

    private fun get(path: String, session: TestSession = this.session) = request(port, "GET", "/api/v1$path", *session.headers)

    private fun observe(
        account: Any, pool: Any, remaining: String, at: Any = now(), key: String = randomKey(),
        session: TestSession = this.session,
    ) = request(
        port, "POST", "/api/v1/provider-accounts/$account/quota-observations", *session.headers, "Idempotency-Key", key,
        body = text(mapOf("poolId" to "$pool", "providerRemaining" to remaining, "observedAt" to "$at")),
    )

    private fun policy(
        pool: Any, version: Int, appLimit: String, blocked: Boolean = false, session: TestSession = this.session,
    ) = put(pool, "\"$version\"", text(mapOf("appLimit" to appLimit, "blocked" to blocked)), session)

    private fun put(pool: Any, ifMatch: String?, body: String, session: TestSession = this.session): HttpResponse<String> {
        val headers = session.headers + if (ifMatch == null) emptyArray() else arrayOf("If-Match", ifMatch)
        return request(port, "PUT", "/api/v1/quota-pools/$pool/policy", *headers, body = body)
    }

    private fun reconcile(
        sent: UUID, receipt: Map<String, Any?>, confirmed: Boolean? = null, key: String = randomKey(),
        session: TestSession = this.session,
    ): HttpResponse<String> {
        val body = mapOf("receipt" to receipt) + if (confirmed == null) emptyMap() else mapOf("confirmedNotAccepted" to confirmed)
        val path = "/api/v1/provider-requests/$sent/reconcile"
        return request(port, "POST", path, *session.headers, "Idempotency-Key", key, body = text(body))
    }

    private fun assertReconciled(applied: Boolean, state: String, response: HttpResponse<String>) {
        val body = body(response, "ReconciledProviderRequest")
        assertEquals(applied to state, body["applied"].booleanValue() to body["state"].asString())
    }

    private fun observed(response: HttpResponse<String>) = body(response, "RecordedQuotaObservation", status = 201)

    private fun overview(): JsonNode = body(get("/budgets"), "Budgets")

    private fun poolRow(pool: UUID): JsonNode =
        overview()["accounts"].values().flatMap { it["pools"].values() }.single { it["id"].asString() == "$pool" }

    private fun body(response: HttpResponse<String>, schema: String, status: Int = 200): JsonNode {
        assertEquals(status, response.statusCode(), response.body())
        assertFalse(EXTERNAL_ID in response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
        return body
    }

    private fun etag(response: HttpResponse<String>): String? {
        assertEquals(200, response.statusCode(), response.body())
        return response.headers().firstValue("ETag").orElse(null)
    }

    /** 이 관리자가 남긴 기록의 세부 값. 이른 것부터다. */
    private fun audited(action: String, entity: Any): List<JsonNode> = jdbc
        .sql(
            """
            SELECT safe_details FROM audit_log
            WHERE actor_id = ? AND channel_id IS NULL AND action = ? AND entity_id = CAST(? AS uuid) ORDER BY created_at
            """,
        )
        .params(admin.id, action, "$entity").query(String::class.java).list().map { json(checkNotNull(it)) }

    private fun json(text: String): JsonNode = Contracts.json.readTree(text)

    private fun text(body: Map<String, Any?>): String = Contracts.json.writeValueAsString(body)

    private fun JsonNode.only(vararg fields: String): JsonNode =
        Contracts.json.createObjectNode().also { picked -> fields.forEach { picked.set(it, this[it]) } }
}

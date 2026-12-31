package foundry.domainlayer.budget.application.service

import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.ProviderSubmissionGate
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.job.domain.model.attemptEnd
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import foundry.domainlayer.speech.adapter.out.googlechirp.FakeSpeechServer
import foundry.domainlayer.speech.adapter.out.googlechirp.GoogleChirpProvider
import foundry.global.hash.stableHash
import foundry.support.BUDGET_NOW
import foundry.support.PostgresApiTest
import foundry.support.TestAccount
import foundry.support.addChannel
import foundry.support.poolUsage
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 예약, 제출 표시, 제출, 정산의 순서와 중간에 멈춘 실행. P1-20. 실행이 멈춘 것은 앞의 단계만 불러서 만든다. */
@PostgresApiTest
class ProviderCallsPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val ledger: BudgetLedger,
    private val pauses: ProductionPauseStore,
    private val gate: ProviderSubmissionGate,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private val channel = jdbc.addChannel()
    private val job = newJob()

    private fun newJob(): UUID = UUID.randomUUID().also {
        jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id)
            VALUES (?, ?, 'CHANNEL', ?, 1, 'GENERATE_IMAGE', ?, 'READY', 'pause-test')
            """,
        ).params(it, channel, channel, stableHash(it.toString())).update()
    }

    private lateinit var account: TestAccount
    private lateinit var pool: UUID

    @BeforeEach
    fun openAccount() {
        account = TestAccount(jdbc)
        pool = account.pool("5")
    }

    private fun change(scope: ProductionPause, paused: Boolean) =
        transaction.executeWithoutResult { pauses.change(scope, paused) }

    @Test
    fun `each applicable pause blocks submission without retaining a reservation`() {
        val fake = provider()
        val scopes = listOf(ProductionPause.Global, ProductionPause.Channel(channel), ProductionPause.Provider("FAKE"))
        scopes.forEachIndexed { index, scope ->
            val request = call(index + 1)
            change(scope, true)
            try {
                val failure = assertThrows(RetryableJobException::class.java) { calls(fake).submit(request) }
                assertEquals("PRODUCTION_PAUSED", failure.errorCode)
                assertEquals(0, fake.submitCount(request.requestKey))
                assertEquals("0/0", jdbc.poolUsage(pool))
            } finally {
                change(scope, false)
            }
        }
        assertTrue(account.states().isEmpty())
        val unrelated = listOf(
            ProductionPause.Channel(jdbc.addChannel()), ProductionPause.Provider("OTHER"), ProductionPause.Publication,
        )
        try {
            unrelated.forEach { change(it, true) }
            calls(fake).run { collect(submit(call(4))) }
            assertEquals(1, fake.submitCount(call(4).requestKey))
        } finally {
            unrelated.forEach { change(it, false) }
        }
    }

    @Test
    fun `a pause committing first blocks a waiting submission and duplicate delivery`() {
        val fake = provider()
        val scope = ProductionPause.Channel(channel)
        val request = call(1)
        try {
            Executors.newSingleThreadExecutor().use { executor ->
                val pending = transaction.execute {
                    pauses.change(scope, true)
                    val result = executor.submit<Result<OpenRequest>> { runCatching { calls(fake).submit(request) } }
                    await().pollInSameThread().atMost(Duration.ofSeconds(8)).until {
                        jdbc.sql(
                            "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted " +
                                "AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))",
                        ).query(Boolean::class.java).single()
                    }
                    assertEquals(0, fake.submitCount(request.requestKey))
                    result
                }!!
                val failure = pending.get(10, TimeUnit.SECONDS).exceptionOrNull()
                assertEquals("PRODUCTION_PAUSED", (failure as RetryableJobException).errorCode)
                assertThrows(RetryableJobException::class.java) { calls(fake).submit(request) }
                assertEquals(0, fake.submitCount(request.requestKey))
                assertEquals(emptyList<String>() to "0/0", account.states() to jdbc.poolUsage(pool))
            }
        } finally {
            change(scope, false)
        }
        calls(fake).run { collect(submit(call(2))) }
        assertEquals(1, fake.submitCount(call(2).requestKey))
    }

    @Test
    fun `an in flight submit finishes before the pause commits and can settle while paused`() {
        val fake = provider()
        val scope = ProductionPause.Provider("FAKE")
        val pid = CompletableFuture<Int>()
        try {
            Executors.newSingleThreadExecutor().use { executor ->
                val calls = calls(fake) {
                    executor.submit {
                        transaction.executeWithoutResult {
                            pid.complete(jdbc.sql("SELECT pg_backend_pid()").query(Int::class.java).single())
                            pauses.change(scope, true)
                        }
                    }
                    val changing = pid.get(5, TimeUnit.SECONDS)
                    await().atMost(Duration.ofSeconds(8)).until {
                        jdbc.sql("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE pid = ? AND locktype = 'advisory' AND NOT granted)")
                            .param(changing).query(Boolean::class.java).single()
                    }
                    assertFalse(scope in pauses.active())
                }
                val open = calls.submit(call(1))
                await().atMost(Duration.ofSeconds(8)).until { scope in pauses.active() }
                assertEquals(open, calls.submit(call(1)))
                assertEquals(1, calls.collect(open)?.artifacts?.size)
                assertEquals(1, submits(fake))
                assertEquals("0/1", jdbc.poolUsage(pool))
            }
        } finally {
            change(scope, false)
        }
    }

    @Test
    fun `a paused replacement cannot hide the settled result on resume`() {
        val fake = provider()
        val open = calls(fake).submit(call(1))
        calls(fake).collect(open)
        val missing = provider()
        val pausing = object : ProviderPort by missing {
            override fun poll(ref: ProviderRequestRef): ProviderStatus {
                // 첫 판정은 허용됐다. 앞 결과를 찾는 사이 정지가 확정되면 대체 예약부터 막아야 한다.
                change(ProductionPause.Global, true)
                return missing.poll(ref)
            }
        }
        try {
            assertThrows(RetryableJobException::class.java) { calls(pausing).submit(call(2)) }
            assertEquals(0, submits(missing))
            assertEquals(listOf("SETTLED"), account.states())
        } finally {
            change(ProductionPause.Global, false)
        }
        assertEquals(open, calls(fake).submit(call(3)))
        assertEquals(0, fake.submitCount(call(3).requestKey))
    }

    @Test
    fun `a successful call settles the actual usage`() {
        val fake = provider()
        val calls = calls(fake) {
            // 커밋하지 않은 표시는 트랜잭션 밖에서 보이지 않는다
            assertEquals(listOf("SUBMITTED"), account.states())
            assertEquals("1/0", jdbc.poolUsage(pool))
        }
        val open = calls.submit(call(1))
        assertEquals("1/0", jdbc.poolUsage(pool))
        assertEquals(1, calls.collect(open)?.artifacts?.size)
        assertEquals("0/1", jdbc.poolUsage(pool))
        assertEquals(listOf("SETTLED"), account.states())
        assertEquals(1, fake.submitCount(call(1).requestKey))
    }

    @Test
    fun `an unfinished request is not settled and nothing is called inside a transaction`() {
        val fake = provider(Scenario.STAY_ACCEPTED)
        val calls = calls(fake)
        assertThrows(IllegalStateException::class.java) { transaction.execute { calls.submit(call(1)) } }
        assertEquals(emptyList<String>(), account.states())
        val open = calls.submit(call(1))
        assertThrows(IllegalStateException::class.java) { transaction.execute { calls.collect(open) } }
        assertNull(calls.collect(open))
        assertEquals(listOf("SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    @Test
    fun `a call over the budget sends nothing and fails the job`() {
        val fake = provider()
        ledger.changePolicy(pool, 1, BigDecimal.ZERO, blocked = false)
        val failure = assertThrows(PermanentJobException::class.java) { calls(fake).submit(call(1)) }
        assertEquals("BUDGET_EXHAUSTED" to JobStatus.FAILED, failure.errorCode to statusAfter(failure))
        assertEquals(0, fake.submitCount(call(1).requestKey))
    }

    @Test
    fun `speech is reserved and settled by characters within its own limit`() {
        account.price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
        val characters = account.pool("8", unit = UsageUnit.CHARACTERS)
        val fake = provider()
        fun speech(text: String, job: UUID) = ProviderCall(job, 1, account.id, SpeechInput("fake-ko", text))

        val open = calls(fake).submit(speech("두 초\n😀", job))
        assertEquals("5/0", jdbc.poolUsage(characters))
        assertEquals("audio/wav", calls(fake).collect(open)?.artifacts?.single()?.mediaType)
        assertEquals(listOf("SETTLED") to "0/5", account.states() to jdbc.poolUsage(characters))

        val over = speech("네 글자", newJob())
        val failure = assertThrows(PermanentJobException::class.java) { calls(fake).submit(over) }
        assertEquals("BUDGET_EXHAUSTED", failure.errorCode)
        assertEquals(0, fake.submitCount(over.requestKey))
        assertEquals(listOf("SETTLED") to "0/5", account.states() to jdbc.poolUsage(characters))
        assertEquals("0/0", jdbc.poolUsage(pool), "이미지 한도는 그대로다")
    }

    /** 응답에 온 음성은 어댑터의 메모리에만 있다. 정산 전에 다시 떠서 잃으면 사람에게 넘긴다. */
    @Test
    fun `speech lost by a restart before settlement keeps its reservation and is not bought again`() {
        val google = TestAccount(jdbc, SourceMode.OFFICIAL_API, provider = "GOOGLE", model = "chirp3-hd")
        google.price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
        val characters = google.pool("8", unit = UsageUnit.CHARACTERS)
        ledger.observe(characters, BigDecimal("8"), BUDGET_NOW, BUDGET_NOW)
        fun speech(generation: Int) = ProviderCall(job, generation, google.id, SpeechInput("chirp3-hd-kore", "두 초"))
        FakeSpeechServer().use { server ->
            val audio = Base64.getEncoder().encodeToString(FakeSpeech().generateWav("두 초"))
            server.reply("""{"audioContent":"$audio"}""")
            val first = calls(GoogleChirpProvider(server, clock))
            val open = first.submit(speech(1))

            val restarted = calls(GoogleChirpProvider(server, clock))
            assertEquals(open, restarted.submit(speech(2)))
            val lost = assertThrows(UnknownProviderRequestException::class.java) { restarted.collect(open) }
            assertEquals(JobStatus.NEEDS_RECONCILIATION, statusAfter(lost))
            assertEquals(listOf("SUBMITTED") to "3/0", google.states() to jdbc.poolUsage(characters))
            assertEquals(1, server.calls.size)

            // 결과가 남아 있는 어댑터에서는 현금을 모르는 영수증으로 정산한다
            assertEquals("audio/wav", first.collect(open)?.artifacts?.single()?.mediaType)
            assertEquals(listOf("SETTLED") to "0/3", google.states() to jdbc.poolUsage(characters))
            assertEquals(1, server.calls.size)
        }
    }

    /** 가짜 공급사로 띄운 채 실제 계정의 한도를 쓰지 않는다. */
    @Test
    fun `an account of another provider mode is not used`() {
        val official = TestAccount(jdbc, SourceMode.OFFICIAL_API).also { it.pool("5") }
        val fake = provider(to = official)
        val failure = assertThrows(PermanentJobException::class.java) { calls(fake).submit(call(1, to = official)) }
        assertEquals("BUDGET_ACCOUNT_MISMATCH", failure.errorCode)
        assertEquals(0 to emptyList<String>(), submits(fake) to official.states())
    }

    /** 값은 치렀지만 얼마인지 모른다. 결과를 버리지도, 한도를 돌려주지도 않는다. */
    @Test
    fun `a result with unknown usage is returned and keeps its reservation`() {
        val fake = provider()
        val calls = calls(object : ProviderPort by fake {
            override fun collect(ref: ProviderRequestRef) = fake.collect(ref).let {
                ProviderResult(it.artifacts, it.receipt.copy(actual = null, outcome = UsageOutcome.UNKNOWN))
            }
        })
        assertEquals(1, calls.collect(calls.submit(call(1)))?.artifacts?.size)
        assertEquals(listOf("UNKNOWN") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    /** 접수는 됐는데 DB 에 적지 못했다. 참조를 아는 곳이 이 실행뿐이다. */
    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a reference that cannot be recorded is left in the log`(output: CapturedOutput) {
        val fake = provider()
        fun requestId() = jdbc.sql("SELECT id FROM provider_requests WHERE job_id = ?").param(job)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) }.single()
        // 이미 적힌 참조는 DB 가 바꾸지 못하게 한다
        val calls = calls(fake) { ledger.recordSubmission(requestId(), ProviderRequestRef("other")) }
        val failure = assertThrows(DataIntegrityViolationException::class.java) { calls.submit(call(1)) }
        assertEquals(JobStatus.NEEDS_RECONCILIATION, statusAfter(failure))
        val ref = checkNotNull(fake.find(call(1).requestKey)).ref.value
        assertTrue("requestId=${requestId()} ref=$ref" in output.out, output.out)
        assertEquals(listOf("SUBMITTED"), account.states())
        assertFalse(IMAGE.prompt in "${call(1)}", "요청을 로그에 적어도 프롬프트는 남지 않는다")
    }

    /** 접수되지 않은 것이 확실한 유일한 경우다. 다음 실행은 새 키로 새로 예약한다. */
    @Test
    fun `a rejected request releases its reservation`() {
        val failure = assertThrows(RetryableJobException::class.java) { calls(provider(Scenario.REJECT)).submit(call(1)) }
        assertEquals("PROVIDER_REJECTED" to Duration.ofSeconds(30), failure.errorCode to failure.retryAfter)
        assertEquals(JobStatus.RETRY_WAIT, statusAfter(failure))
        assertEquals(listOf("RELEASED") to "0/0", account.states() to jdbc.poolUsage(pool))
        calls(provider()).submit(call(2))
        assertEquals(listOf("RELEASED", "SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    /** 요청이 닿기 전에 끊겼는지 응답만 잃었는지 구분할 수 없다. */
    @ParameterizedTest
    @EnumSource(Scenario::class, names = ["LOSE_REQUEST", "LOSE_RESPONSE"])
    fun `a lost response keeps the reservation and is never sent again`(scenario: Scenario) {
        val fake = provider(scenario)
        val calls = calls(fake)
        val failure = assertThrows(ProviderResponseLostException::class.java) { calls.submit(call(1)) }
        assertEquals(JobStatus.NEEDS_RECONCILIATION, statusAfter(failure))
        assertEquals(listOf("UNKNOWN") to "1/0", account.states() to jdbc.poolUsage(pool))

        val again = listOf(1, 2, 2).map { runCatching { calls.submit(call(it)) } }
        if (scenario == Scenario.LOSE_RESPONSE) {
            // 접수 기록을 찾아 잇는다
            assertEquals(1, again.map { it.getOrThrow() }.toSet().size)
            assertEquals(1, calls.collect(again.first().getOrThrow())?.artifacts?.size)
            assertEquals(listOf("SETTLED") to "0/1", account.states() to jdbc.poolUsage(pool))
        } else {
            again.forEach { assertUnresolved(it) }
            assertEquals(listOf("UNKNOWN") to "1/0", account.states() to jdbc.poolUsage(pool))
        }
        assertEquals(listOf(1, 0), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
    }

    /** 응답을 기다리다 종료됐다. 적지 못해도 제출 표시가 남는다. */
    @Test
    fun `an interrupted submit is never sent again`() {
        val fake = provider()
        val calls = calls(fake) {
            Thread.currentThread().interrupt()
            throw InterruptedException()
        }
        try {
            assertThrows(InterruptedException::class.java) { calls.submit(call(1)) }
        } finally {
            Thread.interrupted()
        }
        assertEquals("1/0", jdbc.poolUsage(pool))
        assertUnresolved(runCatching { calls(fake).submit(call(2)) })
        assertEquals(listOf("UNKNOWN"), account.states())
        assertEquals(listOf(0, 0), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
    }

    /** 보냈는지 알 수 없으므로 공급사에 기록이 없어도 다시 내지 않는다. 사람이 보내지 않은 것을 확인하면 열린다. */
    @Test
    fun `a crash after the submit mark stays unresolved until a person closes it`() {
        val stopped = reserve(call(1))
        assertTrue(ledger.markSubmitting(stopped, clock.instant()))
        val fake = provider()
        (2..3).forEach { generation ->
            val answer = runCatching { calls(fake).submit(call(generation)) }
            assertUnresolved(answer)
            assertEquals(JobStatus.NEEDS_RECONCILIATION, statusAfter(answer.exceptionOrNull()!!))
        }
        assertEquals(listOf("UNKNOWN") to "1/0", account.states() to jdbc.poolUsage(pool))

        ledger.settle(stopped, released(call(1)), clock.instant())
        calls(fake).submit(call(4))
        assertEquals(listOf("RELEASED", "SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
        assertEquals(listOf(0, 0, 0, 1), (1..4).map { fake.submitCount(call(it).requestKey) })
    }

    /** 표시가 없으면 보낸 적이 없다. 풀지 않으면 한도가 묶인 채 남는다. */
    @Test
    fun `a crash before the submit mark is released by the next generation`() {
        reserve(call(1))
        calls(provider()).submit(call(2))
        assertEquals(listOf("RELEASED", "SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    @Test
    fun `a stale run that wakes up after its reservation was released sends nothing`() {
        val stale = reserve(call(1))
        val fake = provider(Scenario.STAY_ACCEPTED)
        calls(fake).submit(call(2))
        assertFalse(ledger.markSubmitting(stale, clock.instant()))
        assertUnresolved(runCatching { calls(fake).submit(call(1)) })
        assertEquals(listOf(0, 1), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
        assertEquals(listOf("RELEASED", "SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    /** 풀려는 순간 옛 실행이 제출 표시를 커밋한다. 기다리기 전에 읽은 상태로 풀면 둘 다 보낸다. */
    @Test
    fun `a reservation that is being submitted is not released`() {
        val stopped = reserve(call(1))
        val fake = provider()
        val marking = "UPDATE provider_requests SET state = 'SUBMITTED', submit_started_at = now() WHERE id = '$stopped'"
        val answer = account.race(1, holding = marking) { runCatching { calls(fake).submit(call(2)) } }.single()
        assertUnresolved(answer)
        assertEquals(listOf("UNKNOWN") to "1/0", account.states() to jdbc.poolUsage(pool))
        assertEquals(0, submits(fake))
    }

    /** 다른 계정의 예약은 그 계정을 잠가야 풀 수 있어 사람에게 맡긴다. DB 도 작업의 열린 요청을 하나만 받는다. */
    @Test
    fun `a reservation left in another account stops the job from reserving again`() {
        val stopped = reserve(call(1))
        val other = TestAccount(jdbc).also { it.pool("5") }
        assertUnresolved(runCatching { calls(provider(to = other)).submit(call(2, to = other)) })
        assertEquals(listOf("RESERVED") to emptyList<String>(), account.states() to other.states())
        val rejected = assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.sql(
                """
                INSERT INTO provider_requests (id, request_key, job_id, account_id, price_version_id, model, capability, unit,
                    estimated_max, input_hash, created_at)
                SELECT gen_random_uuid(), request_key || '-2', job_id, account_id, price_version_id, model, capability, unit,
                    estimated_max, input_hash, created_at
                FROM provider_requests WHERE id = ?
                """,
            ).param(stopped).update()
        }
        assertTrue("provider_requests_open_job_key" in rejected.message.orEmpty(), rejected.message)
    }

    /** 다른 계정은 다른 공급사일 수 있다. 앞에 보낸 것이 있으면 묻지도, 새로 사지도 않는다. */
    @ParameterizedTest
    @ValueSource(strings = ["SETTLED", "SUBMITTED", "UNKNOWN"])
    fun `a job moved to another account neither asks nor buys again`(state: String) {
        val first = calls(provider(if (state == "UNKNOWN") Scenario.LOSE_RESPONSE else Scenario.SUCCEED))
        val open = runCatching { first.submit(call(1)) }
        if (state == "SETTLED") first.collect(open.getOrThrow())
        assertEquals(listOf(state), account.states())

        val other = TestAccount(jdbc).also { it.pool("5") }
        val untouched = object : ProviderPort by provider(to = other) {
            override fun submit(prepared: PreparedRequest) = error("보내지 않는다")
            override fun poll(ref: ProviderRequestRef) = error("묻지 않는다")
            override fun find(requestKey: String) = error("묻지 않는다")
        }
        assertUnresolved(runCatching { calls(untouched).submit(call(2, to = other)) })
        assertEquals(listOf(state) to emptyList<String>(), account.states() to other.states())
    }

    @Test
    fun `a request that cost nothing may be sent from another account`() {
        calls(provider(Scenario.FAIL)).run { collect(submit(call(1))) }
        val other = TestAccount(jdbc).also { it.pool("5") }
        calls(provider(to = other)).submit(call(2, to = other))
        assertEquals(listOf("SETTLED") to listOf("SUBMITTED"), account.states() to other.states())
    }

    /** 접수된 뒤 적기 전에 멈췄거나, 적은 뒤에 멈췄다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a redispatched job picks up the accepted request instead of sending a new one`(recorded: Boolean) {
        val fake = provider()
        val stopped = reserve(call(1))
        ledger.markSubmitting(stopped, clock.instant())
        val accepted = fake.submit(fake.prepare(ProviderRequest(call(1).requestKey, IMAGE, clock.instant())))
        if (recorded) ledger.recordSubmission(stopped, accepted.ref)

        // 입력이 바뀌었으면 그 결과를 쓸 수 없지만, 열린 요청이 있는 동안은 새로 보내지도 않는다
        assertUnresolved(runCatching { calls(fake).submit(call(2, "산")) })
        change(ProductionPause.Global, true)
        val open = try {
            calls(fake).submit(call(2)).also {
                assertEquals(OpenRequest(stopped, accepted.ref), it)
                assertEquals(1, calls(fake).collect(it)?.artifacts?.size)
            }
        } finally {
            change(ProductionPause.Global, false)
        }
        assertEquals(open, calls(fake).submit(call(3)))
        assertEquals(0, fake.submitCount(call(3).requestKey))
        assertEquals(listOf("SETTLED") to "0/1", account.states() to jdbc.poolUsage(pool))
        assertEquals(listOf(1, 0), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
    }

    /** 조회가 실패한 것은 기록이 없는 것과 다르다. */
    @Test
    fun `a provider that cannot be asked changes nothing`() {
        val paid = provider()
        val down = object : ProviderPort by paid {
            override fun find(requestKey: String) = throw ProviderUnavailableException(IOException())
            override fun poll(ref: ProviderRequestRef) = throw ProviderUnavailableException(IOException())
        }
        ledger.markSubmitting(reserve(call(1)), clock.instant())
        assertThrows(ProviderUnavailableException::class.java) { calls(down).submit(call(2)) }
        assertEquals(listOf("SUBMITTED"), account.states())

        val otherJob = newJob()
        calls(paid).run { collect(submit(call(1, job = otherJob))) }
        assertThrows(ProviderUnavailableException::class.java) { calls(down).submit(call(2, job = otherJob)) }
        assertEquals(listOf("SUBMITTED", "SETTLED"), account.states())
    }

    /** 정산한 뒤 작업의 결과를 적기 전에 멈췄다. */
    @Test
    fun `a redispatched job reuses the paid result instead of buying it again`() {
        val fake = provider()
        val calls = calls(fake)
        val open = calls.submit(call(1))
        val first = calls.collect(open)
        // 한도가 끝났어도 이미 치른 결과는 받는다
        ledger.changePolicy(pool, 1, BigDecimal.ZERO, blocked = true)
        assertEquals(open, calls.submit(call(2)))
        val second = calls.collect(open)
        assertEquals(first?.artifacts?.map { it.sha256 }, second?.artifacts?.map { it.sha256 })
        assertEquals(listOf("SETTLED") to "0/1", account.states() to jdbc.poolUsage(pool))
        assertEquals(listOf(1, 0), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
    }

    @Test
    fun `a failed request is bought again only after a redispatch`() {
        val fake = provider(Scenario.FAIL)
        val calls = calls(fake)
        assertEquals(0, calls.collect(calls.submit(call(1)))?.artifacts?.size)
        assertEquals(listOf("SETTLED") to "0/0", account.states() to jdbc.poolUsage(pool))
        assertUnresolved(runCatching { calls.submit(call(1)) })
        calls.submit(call(2))
        assertEquals(listOf(1, 1), listOf(1, 2).map { fake.submitCount(call(it).requestKey) })
        assertEquals(listOf("SETTLED", "SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    /** 공급사가 기록을 지웠거나 입력이 바뀌어 앞의 결과를 쓸 수 없다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a paid result that is gone or for another input is bought again`(gone: Boolean) {
        val first = provider()
        calls(first).run { collect(submit(call(1))) }
        val fake = if (gone) provider() else first
        val next = if (gone) call(2) else call(2, "산")
        calls(fake).run { collect(submit(next)) }
        assertEquals(1, fake.submitCount(next.requestKey))
        assertEquals(listOf("SETTLED", "SETTLED") to "0/2", account.states() to jdbc.poolUsage(pool))
    }

    /** 보낸 직후, 접수되기 전에 다른 실행이 들어온다. 뒤의 실행이 불명으로 적어도 앞의 실행이 접수를 적는다. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `a run that overlaps an unanswered submit sends nothing`(generation: Int) {
        val fake = provider()
        var second: Result<OpenRequest>? = null
        val first = calls(fake) { second = runCatching { calls(fake).submit(call(generation)) } }
        val open = first.submit(call(1))
        assertUnresolved(checkNotNull(second))
        assertEquals(listOf("SUBMITTED"), account.states())
        first.collect(open)
        assertEquals(listOf("SETTLED") to "0/1", account.states() to jdbc.poolUsage(pool))
        assertEquals(1, submits(fake))
    }

    /** lease 를 잃은 실행과 새 실행, 또는 같은 실행 둘이 함께 예약하러 온다. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `two runs of one job submit once`(generation: Int) {
        val fake = provider()
        val answers = account.race(2) { runCatching { calls(fake).submit(call(if (it == 0) 1 else generation)) } }
        assertEquals(1, submits(fake))
        assertTrue(answers.any { it.isSuccess }, answers.toString())
        answers.filter { it.isFailure }.forEach(::assertUnresolved)
        calls(fake).collect(answers.firstNotNullOf { it.getOrNull() })
        assertEquals("0/1", jdbc.poolUsage(pool))
    }

    /** 기본은 막지 않는다. 같은 것을 다시 묻는 다른 작업도 정상이다. 잃어버린 결과의 대체 요청도 같은 규칙을 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `only an exclusive input waits for the same request of another job`(exclusive: Boolean) {
        val otherJob = newJob()
        fun other(generation: Int) = call(generation, job = otherJob, exclusive = exclusive)
        calls(provider()).run { collect(submit(other(1))) }
        val fake = provider()
        val open = calls(fake).submit(call(1))
        val answer = runCatching { calls(fake).submit(other(2)) }
        if (!exclusive) {
            assertTrue(answer.isSuccess, answer.toString())
            assertEquals("2/1", jdbc.poolUsage(pool))
            return
        }
        val refusal = answer.exceptionOrNull() as? RetryableJobException
        assertEquals("SAME_INPUT_REQUEST_OPEN" to Duration.ofMinutes(3), refusal?.errorCode to refusal?.retryAfter)
        assertEquals("1/1" to 0, jdbc.poolUsage(pool) to fake.submitCount(other(2).requestKey))
        calls(fake).submit(call(1, "산", job = newJob(), exclusive = true))
        calls(fake).collect(open)
        calls(fake).submit(other(3))
        assertEquals("2/2", jdbc.poolUsage(pool))
    }

    @Test
    fun `two jobs racing with one exclusive input submit once`() {
        val fake = provider()
        val jobs = List(2) { newJob() }
        val answers = account.race(2) { runCatching { calls(fake).submit(call(1, job = jobs[it], exclusive = true)) } }
        assertEquals(1 to 1, answers.count { it.isSuccess } to jobs.sumOf { fake.submitCount(call(1, job = it).requestKey) })
        assertEquals(listOf("SUBMITTED") to "1/0", account.states() to jdbc.poolUsage(pool))
    }

    private fun provider(scenario: Scenario = Scenario.SUCCEED, to: TestAccount = account) = FakeProvider(scenario, to.model)

    private fun call(
        generation: Int, prompt: String = IMAGE.prompt, to: TestAccount = account, job: UUID = this.job, exclusive: Boolean = false,
    ) = ProviderCall(job, generation, to.id, IMAGE.copy(prompt = prompt), exclusive)

    /** 외부 호출이 모두 트랜잭션 밖인지 본다. [beforeSubmit] 은 공급사가 접수하기 직전에 부른다. */
    private fun calls(provider: ProviderPort, beforeSubmit: () -> Unit = {}) = ProviderCalls(
        ledger,
        object : ProviderPort by provider {
            override fun submit(prepared: PreparedRequest) = outside { beforeSubmit(); provider.submit(prepared) }
            override fun poll(ref: ProviderRequestRef) = outside { provider.poll(ref) }
            override fun collect(ref: ProviderRequestRef) = outside { provider.collect(ref) }
            override fun find(requestKey: String) = outside { provider.find(requestKey) }
        },
        gate,
        clock,
    )

    private fun <T> outside(call: () -> T): T {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "외부 호출이 트랜잭션 안에 있다")
        return call()
    }

    /** 예약한 뒤 보내기 전에 멈춘 실행. 요청 ID 를 돌려준다. */
    private fun reserve(call: ProviderCall): UUID {
        val prepared = provider().prepare(ProviderRequest(call.requestKey, call.input, clock.instant()))
        val command = ReserveCommand(
            call.requestKey, call.jobId, call.accountId, prepared.provider, prepared.sourceMode, prepared.model,
            call.input.capability, prepared.unit, prepared.estimatedMax, prepared.inputHash,
        )
        return (ledger.reserve(command, clock.instant()) as Reservation.Held).request.id
    }

    /** 사람이 보내지 않은 것을 확인하고 넣는 영수증. */
    private fun released(call: ProviderCall) = provider().prepare(ProviderRequest(call.requestKey, IMAGE, BUDGET_NOW)).let {
        UsageReceipt(
            it.requestKey, it.provider, IMAGE.capability, it.unit, it.estimatedMax, BigDecimal.ZERO, UsageOutcome.RELEASED,
            it.sourceMode, BUDGET_NOW, BigDecimal.ZERO, "USD",
        )
    }

    private fun submits(fake: FakeProvider) = (1..2).sumOf { fake.submitCount(call(it).requestKey) }

    private fun assertUnresolved(answer: Result<OpenRequest>) =
        assertEquals(ProviderRequestUnresolvedException::class, answer.exceptionOrNull()?.let { it::class }, "$answer")

    /** 외부 효과가 있는 작업이 [failure] 로 끝났을 때의 상태. */
    private fun statusAfter(failure: Throwable) = attemptEnd(failure, externalEffect = true, attempt = 1, maxAttempts = 3).status

    /** 읽을 때마다 1초씩 간다. 요청을 만든 순서가 시각에 남는다. */
    private val clock = object : Clock() {
        private val ticks = AtomicLong()
        override fun instant(): Instant = BUDGET_NOW.plusSeconds(ticks.incrementAndGet())
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(zone: ZoneId) = this
    }

    private companion object {
        val IMAGE = ImageInput("바다", 1080, 1920)
    }
}

// 기존 복구 픽스처도 동일한 worker 테스트 컨텍스트의 정지 저장소를 사용한다.
internal fun ProviderCallRecoveryPostgresTest.ProviderCalls(ledger: BudgetLedger, provider: FakeProvider, clock: Clock): ProviderCalls {
    val context = org.springframework.test.context.TestContextManager(javaClass).testContext.applicationContext
    return ProviderCalls(ledger, provider, context.getBean(ProviderSubmissionGate::class.java), clock)
}

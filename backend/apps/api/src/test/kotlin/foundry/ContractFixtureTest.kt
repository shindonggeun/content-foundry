package foundry

import foundry.domainlayer.budget.adapter.`in`.web.reconcileProblems
import foundry.domainlayer.budget.adapter.`in`.web.toReconcile
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.web.InvalidRequestException
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant

/** P0-05: 정상 fixture 는 통과하고 잘못된 형식은 의도한 위치에서 거절된다. */
class ContractFixtureTest {
    private val schemas = mapOf(
        "event-envelope-v1" to "kafka/event-envelope-v1.schema.json",
        "claim-pack" to "claim-pack.schema.json",
        "asset-ref" to "asset-ref.schema.json",
        "usage-receipt" to "usage-receipt.schema.json",
        "push-message-v1" to "push-message-v1.schema.json",
        "script-draft" to "script-draft.schema.json",
        "research-draft" to "research-draft.schema.json",
    )

    @Test
    fun `every schema is a valid 2020-12 schema`() {
        val files = Contracts.dir.walk().filter { it.name.endsWith(".schema.json") }.toList()
        assertEquals(schemas.size + 1, files.size, "timeline 과 fixture 가 있는 스키마")
        val metaSchema = Contracts.schema(
            Contracts.json.readTree("""{"${'$'}ref":"https://json-schema.org/draft/2020-12/schema"}"""),
        )
        files.forEach { file ->
            assertEquals(emptySet<String>(), Contracts.violations(metaSchema, Contracts.json.readTree(file)), file.name)
        }
    }

    @TestFactory
    fun `valid fixtures pass`(): List<DynamicTest> = schemas.flatMap { (name, path) ->
        val schema = Contracts.schema(path)
        val instances = Contracts.read("fixtures/$name.valid.json").toList()
        assertFalse(instances.isEmpty())
        instances.mapIndexed { index, instance ->
            dynamicTest("$name $index") {
                assertEquals(emptySet<String>(), Contracts.violations(schema, instance))
            }
        }
    }

    @TestFactory
    fun `invalid fixtures fail only at the expected path`(): List<DynamicTest> = schemas.flatMap { (name, path) ->
        val schema = Contracts.schema(path)
        val cases = Contracts.read("fixtures/$name.invalid.json").toList()
        assertFalse(cases.isEmpty())
        cases.map { case ->
            dynamicTest("$name ${case["name"].asString()}") {
                assertEquals(
                    setOf(case["expectedPath"].asString()),
                    Contracts.violations(schema, case["instance"]),
                )
            }
        }
    }

    /** 스키마마다 첫 정상 fixture 는 모든 최상위 키가 필수인 사례다. */
    @TestFactory
    fun `removing any top-level key is rejected`(): List<DynamicTest> = schemas.flatMap { (name, path) ->
        val schema = Contracts.schema(path)
        val instance = Contracts.read("fixtures/$name.valid.json")[0] as ObjectNode
        instance.propertyNames().map { key ->
            dynamicTest("$name $key") {
                assertTrue("/$key" in Contracts.violations(schema, instance.deepCopy().apply { remove(key) }))
            }
        }
    }

    @Test
    fun `sizes are limited`() {
        fun rejects(name: String, pointer: String, change: (ObjectNode) -> Unit) {
            val instance = Contracts.read("fixtures/$name.valid.json")[0] as ObjectNode
            val violations = Contracts.violations(Contracts.schema(schemas.getValue(name)), instance.also(change))
            assertEquals(setOf(pointer), violations)
        }
        fun JsonNode.claim() = this["claims"][0] as ObjectNode
        fun JsonNode.evidence() = claim()["evidence"][0] as ObjectNode
        rejects("event-envelope-v1", "/traceId") { it.put("traceId", "a".repeat(129)) }
        rejects("usage-receipt", "/requestKey") { it.put("requestKey", "a".repeat(201)) }
        rejects("claim-pack", "/claims") { pack -> repeat(200) { pack.withArray("claims").add(pack.claim().deepCopy()) } }
        rejects("claim-pack", "/claims/0/evidence") { pack ->
            repeat(50) { pack.claim().withArray("evidence").add(pack.evidence().deepCopy()) }
        }
        rejects("claim-pack", "/claims/0/statement") { it.claim().put("statement", "가".repeat(2001)) }
        rejects("claim-pack", "/claims/0/scope") { it.claim().put("scope", "가".repeat(1001)) }
        rejects("claim-pack", "/claims/0/evidence/0/locator") { it.evidence().put("locator", "가".repeat(1001)) }
        rejects("claim-pack", "/claims/0/evidence/0/url") { it.evidence().put("url", "https://a/" + "b".repeat(2039)) }
        rejects("research-draft", "/claims") { draft -> repeat(200) { draft.withArray("claims").add(draft.claim().deepCopy()) } }
        rejects("research-draft", "/claims/0/evidence") { draft ->
            repeat(50) { draft.claim().withArray("evidence").add(draft.evidence().deepCopy()) }
        }
        rejects("research-draft", "/claims/0/statement") { it.claim().put("statement", "가".repeat(2001)) }
        rejects("research-draft", "/claims/0/scope") { it.claim().put("scope", "가".repeat(1001)) }
        rejects("research-draft", "/claims/0/evidence/0/quote") { it.evidence().put("quote", "가".repeat(1001)) }
        rejects("research-draft", "/claims/0/evidence/0/url") { it.evidence().put("url", "https://a/" + "b".repeat(2039)) }
    }

    @Test
    fun `receipt code and schema accept the same combinations`() {
        val schema = Contracts.schema(schemas.getValue("usage-receipt"))
        val documented = Contracts.openApiSchema("UsageReceipt")
        val amounts = listOf(null, "0", "1.5", "-1")
        var accepted = 0
        for (outcome in UsageOutcome.entries) for (mode in SourceMode.entries) for (actual in amounts) for (cash in amounts) {
            val wire = (Contracts.read("fixtures/usage-receipt.valid.json")[0] as ObjectNode)
                .put("outcome", outcome.name).put("sourceMode", mode.name).put("actual", actual)
            if (cash == null) wire.remove(listOf("cashAmount", "currency")) else wire.put("cashAmount", cash)
            // 뒤 0 이 붙은 값도 같은 금액으로 본다
            fun amount(text: String?) = text?.let { BigDecimal(it).setScale(4) }
            val code = runCatching {
                UsageReceipt(
                    "key", "FAKE", Capability.IMAGE, UsageUnit.IMAGES, BigDecimal.ONE, amount(actual), outcome, mode,
                    Instant.EPOCH, amount(cash), cash?.let { "USD" },
                )
            }.isSuccess
            assertEquals(Contracts.violations(schema, wire).isEmpty(), code, "$outcome $mode $actual $cash")
            // 정산 API 는 닫지 못하는 UNKNOWN 만 뺐다
            val closes = code && outcome != UsageOutcome.UNKNOWN
            assertEquals(closes, Contracts.violations(documented, wire).isEmpty(), "$outcome $mode $actual $cash")
            if (code) accepted++
        }
        // SETTLED 는 MOCK 2, 나머지 3가지 6. RELEASED 는 1, 2. UNKNOWN 은 1, 1
        assertEquals((2 + 1 + 1) + 3 * (6 + 2 + 1), accepted)
    }

    /** 정산 API 는 같은 영수증에서 닫지 못하는 UNKNOWN 과 이 서버가 모르는 capability 만 더 거절한다. */
    @TestFactory
    fun `reconcile accepts the same receipts as the schema`(): List<DynamicTest> {
        val receiptSchema = Contracts.schema(schemas.getValue("usage-receipt"))
        val bodySchema = Contracts.openApiSchema("ProviderRequestReconcile")
        val invalid = Contracts.read("fixtures/usage-receipt.invalid.json").values().map { it["name"].asString() to it["instance"] }
        val valid = Contracts.read("fixtures/usage-receipt.valid.json").values().mapIndexed { index, it -> "valid $index" to it }
        return (valid + invalid).map { (name, receipt) ->
            dynamicTest(name) {
                val body = Contracts.json.createObjectNode().set("receipt", receipt) as ObjectNode
                val closes = receipt["outcome"].asString() != "UNKNOWN"
                val documented = Contracts.violations(bodySchema, body)
                assertEquals(closes && Contracts.violations(receiptSchema, receipt).isEmpty(), documented.isEmpty(), "$documented")
                val known = Capability.entries.any { it.name == receipt["capability"].asString() }
                assertEquals(documented.isEmpty() && known, reconcileErrors(body).isEmpty(), "${reconcileErrors(body)}")
                if (closes && documented.isNotEmpty()) assertEquals(documented, reconcileErrors(body))
            }
        }
    }

    @Test
    fun `reconcile reads the confirmation and nothing else beside the receipt`() {
        val receipt = """"receipt":${Contracts.read("fixtures/usage-receipt.valid.json")[0]}"""
        mapOf(
            "{$receipt}" to emptySet(),
            """{$receipt,"confirmedNotAccepted":true}""" to emptySet(),
            """{$receipt,"confirmedNotAccepted":null}""" to setOf("/confirmedNotAccepted"),
            """{$receipt,"confirmedNotAccepted":"true"}""" to setOf("/confirmedNotAccepted"),
            """{$receipt,"note":"x"}""" to setOf("/note"),
            """{"receipt":[]}""" to setOf("/receipt"),
            """{"confirmedNotAccepted":true}""" to setOf("/receipt"),
        ).forEach { (text, paths) ->
            val body = Contracts.json.readTree(text)
            assertEquals(paths, reconcileErrors(body), text)
            assertEquals(paths, Contracts.violations(Contracts.openApiSchema("ProviderRequestReconcile"), body), text)
        }
        // 확인을 빼면 false 와 같은 요청이다
        val unconfirmed = listOf("{$receipt}", """{$receipt,"confirmedNotAccepted":false}""")
            .map { Contracts.json.readTree(it).toReconcile() }
        assertEquals(unconfirmed[0].fields, unconfirmed[1].fields)
    }

    private fun reconcileErrors(body: JsonNode): Set<String> {
        val problems = reconcileProblems(body)
        if (problems.isNotEmpty()) return problems.map { it.path }.toSet()
        return try {
            body.toReconcile()
            emptySet()
        } catch (invalid: InvalidRequestException) {
            invalid.details.map { it.path }.toSet()
        }
    }
}

package foundry

import foundry.application.provider.Capability
import foundry.application.provider.SourceMode
import foundry.application.provider.UsageOutcome
import foundry.application.provider.UsageReceipt
import foundry.application.provider.UsageUnit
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
    }

    @Test
    fun `receipt code and schema accept the same combinations`() {
        val schema = Contracts.schema(schemas.getValue("usage-receipt"))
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
            if (code) accepted++
        }
        // SETTLED 는 MOCK 2, 나머지 3가지 6. RELEASED 는 1, 2. UNKNOWN 은 1, 1
        assertEquals((2 + 1 + 1) + 3 * (6 + 2 + 1), accepted)
    }
}

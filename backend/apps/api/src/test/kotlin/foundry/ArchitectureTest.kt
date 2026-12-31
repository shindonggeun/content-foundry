package foundry

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.base.DescribedPredicate.not
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClass.Predicates.belongToAnyOf
import com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.conditions.ArchConditions
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.net.URLConnection

/**
 * 계층은 core(유스케이스 · 포트 · 모델) ← infra(밖으로 나가는 어댑터, Kafka · 주기 실행) · web · cli 다 (ADR-063).
 * 바이트코드로 보므로 import 없이 쓴 타입도 잡지만 const val 참조는 남지 않는다.
 */
class ArchitectureTest {
    @Test
    fun `모든 운영 클래스는 정해진 자리에 있다`() {
        // 새 최상위 패키지나 새 도메인이 아래 규칙을 모두 비켜 가지 않게 한다
        classes().should(ArchConditions.be(those("정해진 자리에 있는 것") { it.isRoot() || placed(it) })).check(production)
    }

    @Test
    fun `core 는 허용한 타입에만 의존한다`() {
        // 새 라이브러리가 필요하면 포트 뒤에 두는 것을 먼저 검토한다
        classes().that(core).should().onlyDependOnClassesThat(
            core.or(
                resideInAnyPackage(
                    "java..",
                    "javax.crypto..",
                    "kotlin..",
                    "org.jetbrains.annotations..",
                    "org.slf4j..",
                    "org.springframework.context.annotation..",
                    "org.springframework.stereotype..",
                    "org.springframework.transaction..",
                    "tools.jackson..",
                ),
            ),
        ).check(production)
    }

    @Test
    fun `core 는 DB 와 HTTP, 파일, 외부 프로세스를 직접 쓰지 않는다`() {
        noClasses().that(core)
            .should().dependOnClassesThat().resideInAnyPackage("java.sql..", "java.net.http..", "java.nio.file..")
            .orShould().dependOnClassesThat().belongToAnyOf(ProcessBuilder::class.java, Process::class.java)
            .check(production)
    }

    @Test
    fun `infra 는 진입점에 의존하지 않는다`() {
        noClasses().that(infra).should().dependOnClassesThat(web.or(cli)).check(production)
    }

    @Test
    fun `web 은 infra 와 cli, 외부 연결 기술을 직접 쓰지 않는다`() {
        noClasses().that(web).should().dependOnClassesThat(infra.or(cli).or(connections)).check(production)
    }

    @Test
    fun `cli 는 infra 와 web, 외부 연결 기술을 직접 쓰지 않는다`() {
        noClasses().that(cli).should().dependOnClassesThat(infra.or(web).or(connections)).check(production)
    }

    @Test
    fun `global 은 도메인과 조립 코드를 참조하지 않는다`() {
        noClasses().that().resideInAPackage("foundry.global..")
            .should().dependOnClassesThat().resideInAnyPackage("foundry", "foundry.domainlayer..")
            .check(production)
    }

    @Test
    fun `도메인은 허용한 도메인만 참조하고 서로 순환하지 않는다`() {
        classes().that(those("도메인 코드") { domainOf(it) != null }).should(onlyUseAllowedDomains).check(production)
        // 표에 순환이 없으면 코드에도 없다. 나가는 간선이 모두 풀린 도메인을 차례로 빼면 아무것도 남지 않아야 한다
        val cyclic = generateSequence(DOMAINS) { left ->
            left.filterTo(mutableSetOf()) { domain -> ALLOWED[domain].orEmpty().any { it in left } }.takeIf { it.size < left.size }
        }.last()
        assertEquals(emptySet<String>(), cyclic)
    }

    @Test
    fun `도메인 안에서는 model ← port ← service ← adapter 방향이다`() {
        noClasses().that().resideInAPackage("foundry.domainlayer.*.domain..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "foundry.domainlayer.*.application..", "foundry.domainlayer.*.adapter..", "org.springframework..", "tools.jackson..",
            )
            .allowEmptyShould(true).check(production)
        noClasses().that().resideInAPackage("foundry.domainlayer.*.application.port..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "foundry.domainlayer.*.application.service..", "foundry.domainlayer.*.adapter..",
            )
            .allowEmptyShould(true).check(production)
    }

    @Test
    fun `다른 도메인의 어댑터는 정해 둔 곳에서만 쓴다`() {
        classes().that(those("도메인의 어댑터") { isAdapter(it) }).should(notUseOtherAdapters).check(production)
    }

    /**
     * 장면 영상은 운영자가 Muse 같은 곳에서 직접 만들어 가져온다(#320). 콘텐츠와 제작, 렌더, 음성은 밖으로 요청을 보내지 않는다.
     * 보내는 도메인을 더하려면 비용과 승인을 어디서 확인하는지 함께 정한다.
     */
    @Test
    fun `밖으로 HTTP 요청을 보내는 도메인은 정해져 있다`() {
        val senders = production.filter { sender -> sender.directDependenciesFromSelf.any { httpClients.test(it.targetClass) } }
        assertEquals(HTTP_DOMAINS, senders.map { domainOf(it) ?: it.packageName }.toSet())
    }

    private companion object {
        val DOMAINS = setOf(
            "asset", "audio", "auth", "budget", "channel", "connection", "content", "conversation", "discovery",
            "job", "notification", "production", "prompt", "provider", "publishing", "render", "search", "speech", "storage",
            "text", "topic",
        )

        /** 도메인이 참조해도 되는 다른 도메인 (docs/system-design.md 의 표). 간선을 더하려면 표와 함께 고친다. */
        val ALLOWED = mapOf(
            "asset" to setOf("auth", "channel", "provider", "storage"),
            "audio" to setOf("asset", "auth", "channel", "content", "provider"),
            "budget" to setOf("auth", "job", "notification", "provider"),
            "channel" to setOf("auth"),
            "connection" to setOf("auth", "channel"),
            "content" to setOf("auth", "channel", "topic"),
            "conversation" to setOf("auth", "channel", "connection", "content", "discovery", "job", "prompt", "search", "text"),
            "discovery" to setOf("auth", "channel", "connection", "content", "job", "search", "topic"),
            "job" to setOf("auth", "channel", "content"),
            "notification" to setOf("auth", "job"),
            "production" to setOf(
                "asset", "auth", "budget", "channel", "content", "discovery", "job", "provider", "speech", "topic",
            ),
            "prompt" to setOf("auth", "channel"),
            "publishing" to setOf("audio", "auth", "channel", "content", "discovery", "production", "render", "speech"),
            "render" to setOf("asset", "audio", "content", "job", "notification", "production", "provider", "speech", "storage"),
            "search" to setOf("connection", "text"),
            "speech" to setOf("asset", "auth", "budget", "channel", "content", "job", "provider"),
            "text" to setOf("connection"),
            "topic" to setOf("auth", "channel"),
        )

        /** 다른 도메인의 어댑터를 쓰는 곳 (docs/system-design.md). 늘리지 않는다. */
        val ADAPTER_CROSSINGS = setOf("conversation>prompt", "notification>auth", "discovery>search", "text>connection")

        /** 구독 연결, 알림, 검색과 원문, 저장소. provider 는 이 컴퓨터로만 보내는 시험용 연결이다(`LoopbackImageHttp`). */
        val HTTP_DOMAINS = setOf("connection", "notification", "provider", "search", "storage")

        /** 조립 코드. 여러 도메인을 알아도 된다. */
        val ROOT = setOf("ContentFoundryApplication", "RoleGuard", "ApiExceptionHandler")

        val SLOTS = listOf("adapter.in", "adapter.out", "application.port.in", "application.port.out", "application.service", "domain.model")

        fun those(description: String, test: (JavaClass) -> Boolean): DescribedPredicate<JavaClass> =
            DescribedPredicate.describe(description) { test(it) }

        fun JavaClass.top(): String = name.removePrefix("$packageName.").substringBefore('$').removeSuffix("Kt")

        fun JavaClass.isRoot() = packageName == "foundry" && top() in ROOT

        fun placed(c: JavaClass): Boolean {
            if (c.packageName.startsWith("foundry.global.")) return true
            val rest = c.packageName.removePrefix("foundry.domainlayer.")
            if (rest == c.packageName || rest.substringBefore('.') !in DOMAINS) return false
            return SLOTS.any { "${rest.substringAfter('.')}.".startsWith("$it.") }
        }

        fun domainOf(c: JavaClass): String? =
            c.packageName.split('.').takeIf { it.getOrNull(1) == "domainlayer" }?.getOrNull(2)?.takeIf { it in DOMAINS }

        fun isAdapter(c: JavaClass): Boolean = domainOf(c) != null && ".adapter." in "${c.packageName}."

        val onlyUseAllowedDomains = object : ArchCondition<JavaClass>("허용한 도메인만 참조한다") {
            override fun check(item: JavaClass, events: ConditionEvents) {
                val from = domainOf(item) ?: return
                item.directDependenciesFromSelf.forEach {
                    val to = domainOf(it.targetClass)
                    if (to != null && to != from && to !in ALLOWED[from].orEmpty()) {
                        events.add(SimpleConditionEvent.violated(it, "$from → $to: ${it.description}"))
                    }
                }
            }
        }

        val notUseOtherAdapters = object : ArchCondition<JavaClass>("다른 도메인의 어댑터를 정해 둔 곳에서만 쓴다") {
            override fun check(item: JavaClass, events: ConditionEvents) {
                val from = domainOf(item) ?: return
                item.directDependenciesFromSelf.forEach {
                    val target = it.targetClass
                    val to = domainOf(target)
                    if (to != null && to != from && isAdapter(target) && "$from>$to" !in ADAPTER_CROSSINGS) {
                        events.add(SimpleConditionEvent.violated(it, "$from → $to: ${it.description}"))
                    }
                }
            }
        }

        val connections: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "org.springframework.jdbc..",
            "org.springframework.kafka..",
            "org.apache.kafka..",
            "software.amazon..",
            "java.sql..",
            "java.net.http..",
        )

        val httpClients: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "java.net.http..", "software.amazon.awssdk..", "org.springframework.web.client..", "org.springframework.http.client..",
        ).or(belongToAnyOf(URL::class.java, URLConnection::class.java, HttpURLConnection::class.java, Socket::class.java))

        val web: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.global.web..", "foundry.domainlayer.*.adapter.in.web..",
        ).or(those("ApiExceptionHandler") { it.isRoot() && it.top() == "ApiExceptionHandler" })

        val cli: DescribedPredicate<JavaClass> = resideInAnyPackage("foundry.domainlayer.*.adapter.in.cli..")

        /** global 에 core 가 쓰지 못하는 타입을 쓰는 패키지를 더하면 여기에 적는다. 적지 않은 global 패키지는 core 규칙을 받는다. */
        val globalInfra: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.global.kafka..", "foundry.global.metrics..", "foundry.global.persistence..", "foundry.global.role..",
        )

        val infra: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.domainlayer.*.adapter.out..", "foundry.domainlayer.*.adapter.in..",
        ).and(not(web)).and(not(cli)).or(globalInfra)

        val core: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.domainlayer.*.application..", "foundry.domainlayer.*.domain..",
        ).or(resideInAnyPackage("foundry.global..").and(not(web)).and(not(globalInfra)))

        val production: JavaClasses = ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("foundry")
    }
}

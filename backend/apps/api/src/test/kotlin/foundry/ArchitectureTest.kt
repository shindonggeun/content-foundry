package foundry

import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.base.DescribedPredicate.not
import com.tngtech.archunit.core.domain.JavaClass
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

/**
 * 계층은 core(유스케이스 · 포트 · 모델) ← infra(밖으로 나가는 어댑터, Kafka · 주기 실행) · web · cli 다 (ADR-063).
 * 옮기는 동안에는 이전 패키지와 domainlayer 를 같은 계층으로 묶어 본다. 도메인을 옮긴 이슈는 [MOVED] 에 이름만 더한다.
 * 바이트코드로 보므로 import 없이 쓴 타입도 잡지만 const val 참조는 남지 않는다.
 */
class ArchitectureTest {
    @Test
    fun `모든 운영 클래스는 정해진 자리에 있다`() {
        // 새 최상위 패키지나 새 도메인이 아래 규칙을 모두 비켜 가지 않게 한다
        classes().should(ArchConditions.be(those("정해진 자리에 있는 것") { it.isRoot() || placed(it) || legacy(it) })).check(production)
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
        // 공통 코드를 모두 옮긴 뒤라 이전 패키지에 남은 것은 모두 도메인 코드다
        noClasses().that().resideInAPackage("foundry.global..")
            .should().dependOnClassesThat().resideInAnyPackage(
                "foundry",
                "foundry.domainlayer..",
                "foundry.application..",
                "foundry.api..",
                "foundry.adapter..",
                "foundry.cli..",
            )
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

    private companion object {
        /** 옮기기를 마친 도메인. 이슈마다 여기에 더하고, 모두 옮기면 [legacy] 와 함께 지운다. */
        val MOVED = emptySet<String>()

        /** 아직 옮기지 않은 `foundry.adapter.<기술>`. 비면 지우고, 새로 더하지 않는다. */
        val LEGACY_ADAPTERS = setOf(
            "chatgpt", "discovery", "kafka", "metrics", "persistence", "provider", "push", "recovery", "search", "security",
            "storage", "text",
        )

        val DOMAINS = setOf(
            "asset", "audio", "auth", "budget", "channel", "connection", "content", "conversation", "discovery",
            "job", "notification", "prompt", "provider", "search", "storage", "text", "topic",
        )

        /** 도메인이 참조해도 되는 다른 도메인 (docs/system-design.md 의 표). 간선을 더하려면 표와 함께 고친다. */
        val ALLOWED = mapOf(
            "asset" to setOf("auth", "channel", "provider", "storage"),
            "audio" to setOf("asset", "auth", "channel", "content", "provider"),
            "budget" to setOf("auth", "job", "notification", "provider"),
            "channel" to setOf("auth"),
            "connection" to setOf("auth"),
            "content" to setOf("auth", "channel", "topic"),
            "conversation" to setOf("auth", "channel", "connection", "prompt", "search", "text"),
            "discovery" to setOf("auth", "channel", "connection", "content", "job", "search", "topic"),
            "job" to setOf("auth", "channel", "content"),
            "notification" to setOf("auth", "job"),
            "prompt" to setOf("auth", "channel"),
            "search" to setOf("connection", "text"),
            "text" to setOf("connection"),
            "topic" to setOf("auth", "channel"),
        )

        /** 이전 패키지 이름과 소속 도메인이 다른 진입점 파일. 패키지 이름의 도메인을 옮길 때 소속 도메인으로 먼저 간다. */
        val REHOMED = mapOf("ContentEventController.kt" to "job", "WebActivityController.kt" to "conversation")

        /** 다른 도메인의 어댑터를 쓰는 곳 (docs/system-design.md). 늘리지 않는다. */
        val ADAPTER_CROSSINGS = setOf("conversation>prompt", "notification>auth", "discovery>search", "notification>job", "text>connection")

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

        /** 아직 옮기지 않은 코드의 자리. 여러 도메인이 섞인 adapter 폴더에 옮긴 도메인의 파일이 남아도 알 수 없다. */
        fun legacy(c: JavaClass): Boolean {
            val parts = c.packageName.split('.')
            return when (parts.getOrNull(1)) {
                "application", "api" -> parts.size > 2 && parts[2] in DOMAINS && parts[2] !in MOVED
                "adapter" -> parts.getOrNull(2) in LEGACY_ADAPTERS
                "cli" -> true
                else -> false
            }
        }

        /** 이전 패키지에서는 application 과 api 만 도메인을 알 수 있다. adapter 는 기술 이름이라 옮긴 뒤에 본다. */
        fun domainOf(c: JavaClass): String? {
            val parts = c.packageName.split('.')
            val name = when (parts.getOrNull(1)) {
                "domainlayer" -> parts.getOrNull(2)
                "application", "api" -> REHOMED[c.sourceCodeLocation.sourceFileName] ?: parts.getOrNull(2)
                else -> null
            }
            return name?.takeIf { it in DOMAINS }
        }

        /** 이전 `foundry.adapter.<기술>` 은 이름으로 도메인을 알 수 없어 옮긴 뒤에야 검사한다. */
        fun isAdapter(c: JavaClass): Boolean = domainOf(c) != null &&
            (c.packageName.startsWith("foundry.api.") || ".adapter." in "${c.packageName}.")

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

        val web: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.api..", "foundry.global.web..", "foundry.domainlayer.*.adapter.in.web..",
        ).or(those("ApiExceptionHandler") { it.isRoot() && it.top() == "ApiExceptionHandler" })

        val cli: DescribedPredicate<JavaClass> = resideInAnyPackage("foundry.cli..", "foundry.domainlayer.*.adapter.in.cli..")

        /** global 에 밖으로 나가는 패키지를 더하면 여기에 적는다. 적지 않은 global 패키지는 core 규칙을 받는다. */
        val globalInfra: DescribedPredicate<JavaClass> = resideInAnyPackage("foundry.global.persistence..")

        val infra: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.adapter..", "foundry.domainlayer.*.adapter.out..", "foundry.domainlayer.*.adapter.in..",
        ).and(not(web)).and(not(cli)).or(globalInfra)

        val core: DescribedPredicate<JavaClass> = resideInAnyPackage(
            "foundry.application..", "foundry.domainlayer.*.application..", "foundry.domainlayer.*.domain..",
        ).or(resideInAnyPackage("foundry.global..").and(not(web)).and(not(globalInfra)))

        val production: JavaClasses = ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("foundry")
    }
}

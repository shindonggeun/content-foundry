package foundry

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test

/** 의존 방향은 application ← adapter · api · cli 다. 바이트코드로 보므로 import 없이 쓴 타입도 잡지만 const val 참조는 남지 않는다. */
class ArchitectureTest {
    @Test
    fun `모든 운영 클래스는 정해진 계층에 있다`() {
        // 새 최상위 패키지가 아래 규칙을 모두 비켜 가지 않게 한다
        classes().should().resideInAnyPackage(
            "foundry",
            "foundry.application..",
            "foundry.adapter..",
            "foundry.api..",
            "foundry.cli..",
        ).check(production)
    }

    @Test
    fun `application 은 허용한 타입에만 의존한다`() {
        // 새 라이브러리가 필요하면 포트 뒤에 두는 것을 먼저 검토한다
        classes().that().resideInAPackage("foundry.application..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                "foundry.application..",
                "java..",
                "javax.crypto..",
                "kotlin..",
                "org.jetbrains.annotations..",
                "org.slf4j..",
                "org.springframework.context.annotation..",
                "org.springframework.stereotype..",
                "org.springframework.transaction..",
                "tools.jackson..",
            )
            .check(production)
    }

    @Test
    fun `application 은 DB 와 HTTP, 파일, 외부 프로세스를 직접 쓰지 않는다`() {
        noClasses().that().resideInAPackage("foundry.application..")
            .should().dependOnClassesThat().resideInAnyPackage("java.sql..", "java.net.http..", "java.nio.file..")
            .orShould().dependOnClassesThat().belongToAnyOf(ProcessBuilder::class.java, Process::class.java)
            .check(production)
    }

    @Test
    fun `adapter 는 진입점에 의존하지 않는다`() {
        noClasses().that().resideInAPackage("foundry.adapter..")
            .should().dependOnClassesThat().resideInAnyPackage("foundry.api..", "foundry.cli..")
            .check(production)
    }

    @Test
    fun `api 는 adapter 와 cli, 외부 연결 기술을 직접 쓰지 않는다`() {
        noClasses().that().resideInAPackage("foundry.api..")
            .should().dependOnClassesThat().resideInAnyPackage("foundry.adapter..", "foundry.cli..", *connections)
            .check(production)
    }

    @Test
    fun `cli 는 adapter 와 api, 외부 연결 기술을 직접 쓰지 않는다`() {
        noClasses().that().resideInAPackage("foundry.cli..")
            .should().dependOnClassesThat().resideInAnyPackage("foundry.adapter..", "foundry.api..", *connections)
            .check(production)
    }

    private companion object {
        val connections = arrayOf(
            "org.springframework.jdbc..",
            "org.springframework.kafka..",
            "org.apache.kafka..",
            "software.amazon..",
            "java.sql..",
            "java.net.http..",
        )

        val production: JavaClasses = ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("foundry")
    }
}

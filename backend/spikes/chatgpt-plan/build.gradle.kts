import java.nio.charset.Charset

// 운영자가 자기 PC 에서만 돌리는 시험이다. apps/api 는 이 모듈에 의존하지 않는다
plugins {
    kotlin("jvm") version "2.2.21"
    application
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
}

dependencyLocking {
    lockAllConfigurations()
    lockMode = LockMode.STRICT
}

dependencies {
    // Jackson 3 이 함께 온다
    implementation("com.networknt:json-schema-validator:3.0.9")
    // 라이브러리 로그를 화면에 내지 않는다
    runtimeOnly("org.slf4j:slf4j-nop:2.0.20")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

application {
    mainClass = "foundry.spike.chatgptplan.MainKt"
}

tasks.named<JavaExec>("run") {
    // Gradle 이 이 문자셋으로 읽어 콘솔에 맞게 바꿔 준다. 다르면 Windows 에서 한글이 깨진다
    systemProperty("spike.stdout.charset", Charset.defaultCharset().name())
}

tasks.test {
    useJUnitPlatform()
    // 멈춘 테스트를 2분 안에 실패시키고 어디서 멈췄는지 남긴다
    systemProperty("junit.jupiter.execution.timeout.default", "2m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    testLogging {
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

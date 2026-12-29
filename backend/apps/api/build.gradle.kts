import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.spring") version "2.2.21"
    id("org.springframework.boot") version "4.0.11"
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
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // 내보내는 형식만 쓴다. 경로는 global/metrics 의 별도 포트가 연다
    implementation("io.micrometer:micrometer-registry-prometheus")
    // 자동 구성은 쓰지 않는다. 역할별 설정은 job 과 notification 의 kafka 어댑터에 있다
    implementation("org.springframework.kafka:spring-kafka")
    // MinIO 저장(S3 API). 동기 스트리밍만 쓰므로 netty 와 apache 클라이언트를 빼고 JDK 연결을 쓴다
    implementation(platform("software.amazon.awssdk:bom:2.61.7"))
    implementation("software.amazon.awssdk:s3") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "apache5-client")
    }
    implementation("software.amazon.awssdk:url-connection-client")
    // 대화가 읽은 웹 문서에서 본문을 꺼낸다
    implementation("org.jsoup:jsoup:1.24.1")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // 계약 스키마 검증은 테스트에서만 쓴다
    testImplementation("com.networknt:json-schema-validator:3.0.9")
    // 계층 의존 방향 검사 (ArchitectureTest)
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
    // Docker 없이 앱 기동을 확인한다
    testRuntimeOnly("com.h2database:h2")
    // Docker 없는 로컬은 건너뛰고 CI 는 실행한다 (EnabledWithDockerOrOnCi)
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // backend-ci 의 테스트 제한 시간은 8분이다. 프로세스마다 컨테이너를 따로 띄우므로 서로의 데이터를 보지 않는다
    maxParallelForks = 2
    // 512MiB 파일이 이 안에서 오가야 한다(AssetContentTest)
    maxHeapSize = "512m"
    // 계약 파일(토픽, 스키마, OpenAPI)을 바꾸면 테스트를 다시 돌린다
    val contracts = rootProject.file("../contracts")
    inputs.dir(contracts).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("contracts.dir", contracts.path)
    systemProperty("topics.file", contracts.resolve("kafka/topics.txt").path)
    // backend/.env 의 값으로 여러 컨텍스트가 같은 포트를 열거나 지표를 읽지 못하는 일이 없게 한다
    systemProperty("METRICS_PORT", "")
    systemProperty("METRICS_BIND_ADDRESS", "127.0.0.1")
    systemProperty("METRICS_ALLOWED_HOSTS", "127.0.0.1,localhost")
    // 멈춘 테스트를 2분 안에 실패시키고 어디서 멈췄는지 남긴다
    systemProperty("junit.jupiter.execution.timeout.default", "2m")
    systemProperty("junit.jupiter.execution.timeout.thread.mode.default", "SEPARATE_THREAD")
    testLogging {
        events("started", "passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

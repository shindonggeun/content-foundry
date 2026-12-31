package foundry

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.audio.domain.model.AudioTrackKind
import foundry.domainlayer.audio.domain.model.EffectPurpose
import foundry.domainlayer.audio.domain.model.RightsDecision
import foundry.domainlayer.auth.adapter.`in`.web.CSRF_HEADER
import foundry.domainlayer.auth.adapter.`in`.web.SESSION_COOKIE
import foundry.domainlayer.budget.domain.model.BlockReason
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.content.domain.model.ReapprovalReason
import foundry.domainlayer.content.domain.model.SceneChange
import foundry.domainlayer.conversation.application.service.AnswerFormat
import foundry.domainlayer.conversation.domain.model.AnswerReason
import foundry.domainlayer.conversation.domain.model.AnswerState
import foundry.domainlayer.conversation.domain.model.ImportedFrom
import foundry.domainlayer.discovery.adapter.`in`.web.PhraseStatus
import foundry.domainlayer.discovery.domain.model.CandidateStatus
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.PickOutcome
import foundry.domainlayer.discovery.domain.model.ScoreItem
import foundry.domainlayer.discovery.domain.model.SignalKind
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.job.application.service.PauseReason
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.SearchProvider
import foundry.domainlayer.search.domain.model.ToolFailure
import foundry.domainlayer.text.domain.model.TextFailure
import foundry.domainlayer.text.domain.model.TextProvider
import foundry.domainlayer.text.domain.model.TextRole
import foundry.domainlayer.text.domain.model.ToolState
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.web.ErrorCode
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.JsonNode

/** `contracts/openapi.yaml` 과 코드가 같은 오류 코드, 인증, 경로를 쓴다. */
@ApiServerTest
class OpenApiContractTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    @param:Qualifier("requestMappingHandlerMapping") private val mappings: RequestMappingHandlerMapping,
) {
    private class Operation(val method: String, val path: String, val node: JsonNode)

    private val document = Contracts.openApi
    private val operations = document["paths"].properties().flatMap { (path, methods) ->
        methods.properties().map { (method, node) -> Operation(method.uppercase(), path, node) }
    }

    @Test
    fun `error codes and statuses match the code`() {
        val code = document.at("/components/schemas/Error/properties/code")
        val kotlin = ErrorCode.entries.associate { it.name to it.status.value() }
        assertEquals(kotlin.keys.toList(), code["enum"].values().map { it.asString() })
        assertEquals(kotlin, code["x-http-status"].properties().associate { (name, status) -> name to status.asInt() })
    }

    @Test
    fun `states match the code`() {
        val enums = mapOf(
            "JobStatus" to JobStatus.entries,
            "TopicStatus" to TopicStatus.entries,
            "ContentState" to ContentState.entries,
            "SceneChange" to SceneChange.entries,
            "VoiceSource" to VoiceSource.entries,
            "CandidateStatus" to CandidateStatus.entries,
            "SignalKind" to SignalKind.entries,
            "ScoreItem" to ScoreItem.entries,
            "PickOutcome" to PickOutcome.entries,
            "ClaimType" to ClaimType.entries,
            "EvidenceRelation" to EvidenceRelation.entries,
            "EvidenceFinding" to EvidenceFinding.entries,
            "VerificationStatus" to VerificationStatus.entries,
            "ResearchEvidence/properties/provider" to PageProvider.entries,
            "ClaimTarget" to ClaimTarget.entries,
            "NoClaimReason" to NoClaimReason.entries,
            "ClaimLinkPhrase/properties/status" to PhraseStatus.entries,
            "ApprovalRequest/properties/decision" to ApprovalDecision.entries,
            "ScriptDecision/properties/decision" to ApprovalDecision.entries,
            "ScriptReapproval/properties/reason" to ReapprovalReason.entries,
            "EvidenceApprovalRequest/properties/decision" to ApprovalDecision.entries,
            "EvidenceDecision/properties/decision" to ApprovalDecision.entries,
        )
        enums.forEach { (schema, entries) ->
            val states = document.at("/components/schemas/$schema/enum").values().map { it.asString() }
            assertEquals(entries.map { it.name }, states, schema)
        }
    }

    @Test
    fun `production pause HTTP schemas match allowed scope shapes and reasons`() {
        fun violations(schema: String, json: String) =
            Contracts.violations(Contracts.openApiSchema(schema), Contracts.json.readTree(json))

        val reason = document.at("/components/schemas/ProductionPauseReason/enum").values().map { it.asString() }
        assertEquals(PauseReason.entries.map { it.name }, reason)

        val channel = "da23f439-2268-449d-ba7a-8a9cb48e5932"
        val scopes = listOf(
            """"scope":"GLOBAL"""",
            """"scope":"CHANNEL","channelId":"$channel"""",
            """"scope":"PROVIDER","provider":"FAKE_TEST"""",
            """"scope":"PUBLICATION"""",
        )
        scopes.forEach { scope ->
            val json = """{$scope,"paused":false,"reason":"RESOLVED"}"""
            assertTrue(violations("ProductionPauseChange", json).isEmpty(), json)
        }
        listOf(
            """"scope":"CHANNEL"""",
            """"scope":"CHANNEL","channelId":null""",
            """"scope":"CHANNEL","channelId":"$channel","provider":"FAKE_TEST"""",
            """"scope":"GLOBAL","provider":"FAKE_TEST"""",
            """"scope":"GLOBAL","channelId":null""",
            """"scope":"PROVIDER","provider":"fake-test"""",
            """"scope":"PUBLICATION","channelId":"$channel"""",
        ).forEach { scope ->
            val json = """{$scope,"paused":true,"reason":"INCIDENT"}"""
            assertTrue(violations("ProductionPauseChange", json).isNotEmpty(), json)
        }
        assertTrue(violations("ProductionPauseChange", """{"scope":"GLOBAL","paused":"true","reason":"INCIDENT"}""").isNotEmpty())
        assertTrue(violations("ProductionPauseChange", """{"scope":"GLOBAL","paused":true,"reason":"free text"}""").isNotEmpty())
        assertTrue(violations("ProductionPauseChange", """{"scope":"GLOBAL","paused":true,"reason":"INCIDENT","actor":"other"}""").isNotEmpty())
        val snapshot = scopes.joinToString(",", "{\"active\":[", "]}") { "{$it}" }
        assertTrue(violations("ProductionPauseSnapshot", snapshot).isEmpty())
        assertTrue(violations("ProductionPauseSnapshot", """{"active":[{"scope":"GLOBAL","reason":"INCIDENT"}]}""").isNotEmpty())
        assertTrue(violations("ProductionPauseChanged", """{"changed":false}""").isEmpty())
    }

    @Test
    fun `asset values match the code`() {
        fun values(pointer: String) = document.at("/components/schemas/$pointer/enum").values().map { it.asString() }
        assertEquals(AssetKind.entries.map { it.name }, values("AssetKind"))
        assertEquals(AssetStatus.entries.map { it.name }, values("Asset/properties/status"))
        assertEquals(SourceMode.entries.map { it.name }, values("Asset/properties/sourceMode"))
        assertEquals(RightsStatus.entries.map { it.name }, values("Asset/properties/rightsStatus"))
        assertEquals(RightsStatus.entries.map { it.name }, values("AudioTrack/properties/rightsStatus"))
        val filter = operations.single { it.node["operationId"].asString() == "listChannelAssets" }
            .node["parameters"].values().single { it.path("name").asString() == "rightsStatus" }
        assertEquals(RightsStatus.entries.map { it.name }, filter.at("/schema/enum").values().map { it.asString() })
        assertEquals(AudioTrackKind.entries.map { it.name }, values("AudioTrackKind"))
        assertEquals(EffectPurpose.entries.map { it.name }, values("EffectPurpose"))
        assertEquals(RightsDecision.entries.map { it.name }, values("RightsDecision"))
    }

    @Test
    fun `notification values match the code`() {
        fun values(pointer: String) = document.at("/components/schemas/$pointer/enum").values().map { it.asString() }
        assertEquals(NotificationKind.entries.map { it.name }, values("NotificationKind"))
        assertEquals(SubjectType.entries.map { it.name }, values("Notification/properties/subjectType"))
    }

    @Test
    fun `conversation values match the code`() {
        val enums = mapOf(
            "MessageRole" to TextRole.entries,
            "AnswerState" to AnswerState.entries,
            "AnswerReason" to AnswerReason.entries,
            "TextProvider" to TextProvider.entries,
            "ImportedFrom" to ImportedFrom.entries,
            "AnswerFormat" to AnswerFormat.entries,
            "AnswerToolEvent/properties/state" to ToolState.entries,
            "ToolFailure" to ToolFailure.entries,
            "WebSearch/properties/provider" to SearchProvider.entries,
            "WebPageRead/properties/provider" to PageProvider.entries,
            "WebPageVersion/properties/provider" to PageProvider.entries,
        )
        enums.forEach { (schema, entries) ->
            val values = document.at("/components/schemas/$schema/enum").values().map { it.asString() }
            assertEquals(entries.map { it.name }, values, schema)
        }
        // 공급사의 실패는 모두 답변의 이유가 된다
        assertEquals(TextFailure.entries.map { it.name }, TextFailure.entries.map { AnswerReason.of(it).name })
    }

    @Test
    fun `youtube connection values match the code`() {
        fun values(field: String) = document.at("/components/schemas/YouTubeConnection/properties/$field/enum").values()
            .filterNot { it.isNull }.map { it.asString() }
        assertEquals(YouTubeConnectionStatus.entries.map { it.name }, values("status"))
        assertEquals(RemoteRevocation.entries.map { it.name }, values("remoteRevocation"))
    }

    @Test
    fun `budget values match the code`() {
        fun values(pointer: String) = document.at("/components/schemas/$pointer/enum").values().filterNot { it.isNull }.map { it.asString() }
        assertEquals(UsageUnit.entries.map { it.name }, values("UsageUnit"))
        assertEquals(SourceMode.entries.map { it.name }, values("SourceMode"))
        assertEquals(BlockReason.entries.map { it.name }, values("QuotaPool/properties/blockedReason"))
        val open = RequestState.entries - setOf(RequestState.SETTLED, RequestState.RELEASED)
        assertEquals(open.map { it.name }, values("UnresolvedProviderRequest/properties/state"))
    }

    /** 보안 필터가 비동기 디스패치를 인증하지 않아, 비동기 응답은 보내던 파일이 401 로 끝난다(ADR-033). */
    @Test
    fun `file content is written on the request thread`() {
        val handlers = mappings.handlerMethods.filterKeys { "/api/v1/assets/{assetId}/content" in it.patternValues }
        assertEquals(listOf(Void.TYPE, Void.TYPE), handlers.values.map { it.returnType.parameterType })
    }

    /** 답변과 진행의 스트림도 같은 이유로 요청 스레드에서 쓴다. */
    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/conversations/{conversationId}/messages", "/api/v1/contents/{contentId}/events"])
    fun `events are streamed on the request thread`(path: String) {
        val handlers = mappings.handlerMethods.filterKeys { path in it.patternValues }
        assertEquals(listOf(Void.TYPE), handlers.values.map { it.returnType.parameterType })
        assertEquals(emptySet<Any>(), handlers.keys.single().producesCondition.producibleMediaTypes, "오류 본문까지 막는다")
        val content = operations.single { it.path == path }.node.at("/responses/200/content")
        assertEquals(setOf("text/event-stream"), content.propertyNames().toSet())
    }

    @Test
    fun `actual 401 body matches the Error schema`() {
        val response = request(port, "GET", "/api/v1/channels")
        assertEquals(401, response.statusCode())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Error"), body))
        assertEquals("AUTHENTICATION_REQUIRED", body["code"].asString())
    }

    @Test
    fun `every operation declares its phase and only health and login are public`() {
        operations.forEach { assertTrue(it.node.path("x-phase").asString().matches(Regex("P[0-6]")), it.path) }
        val public = operations.filter { (it.node["security"] ?: document["security"]).isEmpty }
        assertEquals(
            setOf("GET /actuator/health", "POST /api/v1/auth/login"),
            public.map { "${it.method} ${it.path}" }.toSet(),
        )
        val api = operations.filter { it.path.startsWith("/api/v1/") }
        assertEquals(operations.size - 1, api.size)
        api.forEach { assertTrue(it.node["responses"].has("401"), "${it.method} ${it.path}") }
    }

    @Test
    fun `every change needs the session cookie and its csrf token`() {
        val schemes = document.at("/components/securitySchemes").properties()
            .associate { (name, scheme) -> name to "${scheme["in"].asString()} ${scheme["name"].asString()}" }
        assertEquals(mapOf("sessionCookie" to "cookie $SESSION_COOKIE", "csrfToken" to "header $CSRF_HEADER"), schemes)
        operations.filterNot { it.path in setOf("/actuator/health", "/api/v1/auth/login") }.forEach { operation ->
            val required = (operation.node["security"] ?: document["security"]).values().single().propertyNames().toSet()
            val expected = if (operation.method == "GET") setOf("sessionCookie") else setOf("sessionCookie", "csrfToken")
            assertEquals(expected, required, "${operation.method} ${operation.path}")
        }
    }

    /**
     * 로그인과 로그아웃은 여러 번 와도 같은 키로 묶을 일이 없다. 미리보기는 쓰는 것이 없어 다시 보내도 된다.
     * ChatGPT 로그인과 YouTube 연결은 일회용 주소를 주고받아 저장하지 않는다. 시도를 한 번만 쓰므로 다시 보내도 교환은 하나다.
     */
    @Test
    fun `every POST outside auth that writes requires an idempotency key`() {
        val signIn = "/api/v1/provider-connections/chatgpt/sign-in"
        val withoutKey = setOf(
            "/api/v1/prompt-templates/{templateId}/versions/{version}/preview", signIn, "$signIn/complete",
            "/api/v1/channels/{channelId}/connections/youtube",
        )
        val key = document.at("/components/parameters/IdempotencyKey")
        assertEquals("Idempotency-Key", key["name"].asString())
        assertEquals("header", key["in"].asString())
        assertTrue(key["required"].asBoolean())
        assertEquals(listOf(8, 128), listOf(key.at("/schema/minLength").asInt(), key.at("/schema/maxLength").asInt()))
        operations.filter { it.method == "POST" && !it.path.startsWith("/api/v1/auth/") }.forEach { operation ->
            val refs = operation.node.path("parameters").values().map { it.path("\$ref").asString() }
            assertEquals(operation.path !in withoutKey, "#/components/parameters/IdempotencyKey" in refs, operation.path)
        }
    }

    @Test
    fun `every reference resolves`() {
        val refs = document.findValues("\$ref").map { it.asString() }
        assertTrue(refs.isNotEmpty())
        val broken = refs.filter { !it.startsWith("#/") || document.at(it.removePrefix("#")).isMissingNode }
        assertEquals(emptyList<String>(), broken)
    }

    @Test
    fun `health media type matches the document`() {
        val type = request(port, "GET", "/actuator/health").headers().firstValue("Content-Type").orElseThrow()
        val responses = operations.single { it.path == "/actuator/health" }.node["responses"]
        listOf("200", "503").forEach { status ->
            assertEquals(setOf(type), responses[status]["content"].propertyNames().toSet())
        }
    }

    @Test
    fun `every api mapping is documented`() {
        val isAuth = { operation: String -> " /api/v1/auth/" in operation }
        val documented = operations.map { "${it.method} ${it.path}" }.toSet()
        val implemented = mappings.handlerMethods.keys.flatMap { mapping ->
            val methods = mapping.methodsCondition.methods.map { it.name }.ifEmpty { listOf("ANY") }
            mapping.patternValues.filter { it.startsWith("/api/") }.flatMap { path -> methods.map { "$it $path" } }
        }.toSet()
        assertEquals(emptySet<String>(), implemented - documented)
        // 인증 경로는 모두 구현했으므로 문서에만 있는 경로도 없어야 한다
        assertEquals(documented.filter(isAuth).toSet(), implemented.filter(isAuth).toSet())
    }
}

package foundry.global.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.global.logging.LogKeys
import foundry.global.logging.withLogContext
import foundry.support.ApiServerTest
import foundry.support.FakeAuthStore
import foundry.support.request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.servlet.HandlerMapping
import java.util.UUID

/** 로그 줄 앞의 ID. 겹쳐 써도 바깥 값이 남고, 요청과 작업이 끝나면 다음 것에 새지 않는다. */
@ApiServerTest
@ExtendWith(OutputCaptureExtension::class)
class LogContextTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private val interceptor = LogContextInterceptor()

    @AfterEach
    fun clear() = MDC.clear()

    @Test
    fun `the outer ids come back after nested work`() {
        val (outer, inner) = List(2) { UUID.randomUUID() }
        withLogContext("trace-outer", outer) {
            withLogContext("trace-inner", inner, outer) {
                assertEquals(listOf("trace-inner", "$inner", "$outer"), ids())
            }
            assertEquals(listOf("trace-outer", "$outer", null), ids())
            withLogContext(null) { assertEquals(listOf("trace-outer", "$outer", null), ids(), "모르는 값은 바꾸지 않는다") }
        }
        assertEquals(listOf(null, null, null), ids())
    }

    @Test
    fun `the outer ids come back after a failure`() {
        val failure = IllegalStateException()
        withLogContext("trace-outer") {
            val thrown = assertThrows(IllegalStateException::class.java) {
                withLogContext("trace-inner", UUID.randomUUID(), UUID.randomUUID()) { throw failure }
            }
            assertTrue(thrown === failure)
            assertEquals(listOf("trace-outer", null, null), ids())
        }
    }

    @Test
    fun `only well formed ids of the path are used`() {
        val id = "${UUID.randomUUID()}"
        assertEquals(listOf(null, id, null), idsDuring("jobId" to id))
        assertEquals(listOf(null, null, id), idsDuring("contentId" to id))
        // 사용자가 적은 글자가 로그에 들어가지 않게 한다
        listOf("not-a-uuid", "$id\nfake log line", id.uppercase()).forEach {
            assertEquals(listOf(null, null, null), idsDuring("jobId" to it, "contentId" to it, "channelId" to id))
        }
    }

    /** 비동기 응답이 시작되면 afterCompletion 은 다른 스레드에서 불린다. */
    @Test
    fun `ids do not stay on the thread that started an asynchronous response`() {
        val request = requestWith("contentId" to "${UUID.randomUUID()}")
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, this)
        interceptor.afterConcurrentHandlingStarted(request, response, this)
        assertEquals(listOf(null, null, null), ids())
    }

    /** H2 에는 테이블이 없어 조회가 500 이고, 그 원인이 로그에 남는다. */
    @Test
    fun `a failed request is logged with the id of its path only`(output: CapturedOutput) {
        val session = store.addUser(passwords).openSession(port)
        val (job, content) = List(2) { UUID.randomUUID() }
        listOf("/api/v1/jobs/$job", "/api/v1/contents/$content").forEach {
            assertEquals(500, request(port, "GET", it, *session.headers).statusCode())
        }
        val errors = output.all.lines().filter { " ERROR " in it && "요청을 처리하지 못했습니다" in it }
        assertEquals(
            listOf("$job" to "", "" to "$content"),
            errors.map { it.substringAfter("jobId=").substringBefore(' ') to it.substringAfter("contentId=").substringBefore(']') },
        )
        assertTrue(errors.all { Regex("traceId=[0-9a-f-]{36} ").containsMatchIn(it) }, errors.toString())
    }

    /** 한 요청 동안의 값. 끝나면 비어 있어야 한다. */
    private fun idsDuring(vararg variables: Pair<String, String>): List<String?> {
        val request = requestWith(*variables)
        val response = MockHttpServletResponse()
        interceptor.preHandle(request, response, this)
        return ids().also {
            interceptor.afterCompletion(request, response, this, null)
            assertEquals(listOf(null, null, null), ids())
        }
    }

    private fun requestWith(vararg variables: Pair<String, String>) = MockHttpServletRequest().apply {
        setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, variables.toMap())
    }

    private fun ids() = listOf(LogKeys.TRACE_ID, LogKeys.JOB_ID, LogKeys.CONTENT_ID).map(MDC::get)
}

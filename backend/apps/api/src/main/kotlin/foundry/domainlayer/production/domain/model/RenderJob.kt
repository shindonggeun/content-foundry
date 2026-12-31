package foundry.domainlayer.production.domain.model

import java.util.UUID

/** 제작 하나를 합성하는 작업의 입력. 멈춘 작업을 다시 접수하면 [round] 가 1씩 오른다. */
data class RenderJob(val productionId: UUID, val round: Int) {
    /** 같은 제작의 같은 차례는 언제나 같은 작업이다. */
    val id: UUID get() = UUID.nameUUIDFromBytes("render-final-job-v1:$productionId:$round".toByteArray())

    val next: RenderJob get() = RenderJob(productionId, round + 1)

    fun toInput(): Map<String, String> = mapOf("productionId" to "$productionId", "round" to "$round")

    companion object {
        /** [toInput] 이 만든 값이 아니면 null. */
        fun parse(input: Map<String, String>): RenderJob? {
            return RenderJob(input.uuid("productionId") ?: return null, input.positive("round") ?: return null)
        }
    }
}

/** 작업 입력에 적은 모양 그대로인 UUID. 아니면 null. */
internal fun Map<String, String>.uuid(name: String): UUID? = try {
    // fromString 은 자리가 모자란 값도 채워 읽는다
    this[name]?.let(UUID::fromString)?.takeIf { "$it" == this[name] }
} catch (_: IllegalArgumentException) {
    null
}

/** 작업 입력에 적은 모양 그대로인 양수. 아니면 null. */
internal fun Map<String, String>.positive(name: String): Int? = this[name]?.toIntOrNull()?.takeIf { it > 0 && "$it" == this[name] }

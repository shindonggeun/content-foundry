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
            // fromString 은 자리가 모자란 값도 채워 읽는다
            val id = try {
                input["productionId"]?.let(UUID::fromString)?.takeIf { "$it" == input["productionId"] }
            } catch (_: IllegalArgumentException) {
                null
            }
            val round = input["round"]?.toIntOrNull()?.takeIf { it > 0 && "$it" == input["round"] }
            return if (id == null || round == null) null else RenderJob(id, round)
        }
    }
}

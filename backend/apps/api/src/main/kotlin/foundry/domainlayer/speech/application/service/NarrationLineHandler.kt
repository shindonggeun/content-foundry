package foundry.domainlayer.speech.application.service

import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import java.util.UUID

/** 작업 입력에 적힌 줄 하나를 만든다. 다른 키(`round`, `scriptApprovalId`)는 읽지 않는다. */
class NarrationLineHandler(private val generator: NarrationLineGenerator) : JobHandler {
    override val type = JobType.NARRATION_LINE

    override fun run(job: AcceptedJob, lease: Lease) {
        val trackId = uuid(job, "trackId")
        val lineNo = job.input["lineNo"]?.toIntOrNull()?.takeIf { it >= 1 } ?: invalid()
        generator.generate(job, lease, uuid(job, "accountId"), trackId, lineNo)
    }

    private fun uuid(job: AcceptedJob, name: String): UUID = try {
        // fromString 은 자리가 모자란 값도 채워 읽는다
        job.input[name]?.let(UUID::fromString)?.takeIf { it.toString() == job.input[name] }
    } catch (_: IllegalArgumentException) {
        null
    } ?: invalid()

    private fun invalid(): Nothing = throw PermanentJobException("NARRATION_INPUT_INVALID")
}

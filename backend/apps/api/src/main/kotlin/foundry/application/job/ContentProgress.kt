package foundry.application.job

import foundry.domainlayer.content.domain.model.ContentState
import foundry.global.hash.stableHash
import java.util.UUID

/**
 * 콘텐츠와, 그 모든 revision 을 대상으로 하는 작업들의 지금 상태. revision 이 없으면 [revisionNo] 가 null 이다.
 * [jobs] 에는 이 빌드가 모르는 종류의 작업이 없다.
 */
data class ContentProgress(
    val contentId: UUID,
    val version: Int,
    val state: ContentState,
    val revisionNo: Int?,
    val jobs: List<JobProgress> = emptyList(),
) {
    /** 현재 revision 의 작업만 센다. 작업이 없는 상태는 빠진다. */
    val jobCounts: Map<JobStatus, Int> get() = jobs.filter { it.onCurrentRevision }.groupingBy { it.status }.eachCount()

    /**
     * 화면에 알릴 것이 바뀌면 달라지는 값. 작업은 콘텐츠의 [version] 을 올리지 않으므로 따로 묶는다. 새 revision
     * 때문에 막히는 것은 지난 revision 의 작업이라 그것도 넣는다. 작업이 앞의 상태로 되돌아올 때는 generation 이 오른다.
     */
    val id: String by lazy {
        val parts = jobs.sortedBy { "${it.jobId}" }.flatMap { listOf("${it.jobId}", it.status.name, "${it.generation}") }
        "$version-${stableHash(*parts.toTypedArray()).take(16)}"
    }
}

class JobProgress(val jobId: UUID, val status: JobStatus, val generation: Int, val onCurrentRevision: Boolean)

fun interface ContentProgressStore {
    /** 한 문장으로 읽는다. 콘텐츠가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(contentId: UUID, userId: UUID): ContentProgress?
}

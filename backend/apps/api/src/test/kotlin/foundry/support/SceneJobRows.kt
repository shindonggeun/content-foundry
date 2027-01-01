package foundry.support

import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.sceneAssetJobId
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * [production] 의 작업과 상태. 이름은 `장면:단계차례<기다리는 작업` 이고 장면, 단계, 차례 순서다. 장면은 0부터 세고 차례는 3까지 찾는다.
 */
fun JdbcClient.sceneJobs(reviewed: ReviewedProduction, production: Production): Map<String, String> {
    val names = reviewed.scenes.flatMapIndexed { index, scene ->
        SceneStep.entries.flatMap { step -> (1..3).map { sceneAssetJobId(production.id, scene, step, it) to "$index:$step$it" } }
    } + (1..3).map { RenderJob(production.id, it).id to "RENDER$it" }
    val statuses = sql("SELECT id, status FROM jobs WHERE id IN (:ids)").param("ids", names.map { it.first })
        .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("status") }.list().toMap()
    val waits = sql("SELECT job_id, depends_on_job_id FROM job_dependencies WHERE job_id IN (:ids)").param("ids", names.map { it.first })
        .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }.list().groupBy({ it.first }, { it.second })
    val byId = names.toMap()
    return names.filter { it.first in statuses }.associate { (id, name) ->
        val after = waits[id].orEmpty().map(byId::getValue).sorted()
        (if (after.isEmpty()) name else "$name<${after.joinToString(",")}") to statuses.getValue(id)
    }
}

/** 작업을 [state] 로 바꾼다. `상태` 나 `상태/오류` 다. 실행 중이면 lease 도 넣는다. */
fun JdbcClient.putJob(job: UUID, state: String) {
    val (status, error) = "$state/".split('/')
    val changed = sql(
        """
        UPDATE jobs SET status = :status, last_error_code = NULLIF(:error, ''),
                        lease_token = CASE WHEN :status = 'RUNNING' THEN gen_random_uuid() END,
                        lease_until = CASE WHEN :status = 'RUNNING' THEN now() + interval '1 minute' END,
                        worker_id = CASE WHEN :status = 'RUNNING' THEN 'test' END
        WHERE id = :id
        """,
    ).param("status", status).param("error", error).param("id", job).update()
    check(changed == 1) { "작업이 없습니다: $job" }
}

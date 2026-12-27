package foundry.support

import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import org.springframework.context.annotation.Primary
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** H2 에는 `audit_log` 가 없으므로 메모리에 둔다. */
@Primary
class FakeAuditStore : AuditStore {
    val events = CopyOnWriteArrayList<AuditEvent>()

    /** 이 행동을 적을 때 실패한다. */
    @Volatile
    var failing: String? = null

    val actions: List<String> get() = events.map { it.action }

    /** 이 사용자가 한 일의 이름. 기록한 순서다. */
    fun actionsOf(user: TestUser): List<String> = eventsOf(user.id).map { it.action }

    fun eventsOf(actor: UUID): List<AuditEvent> = events.filter { it.actorId == actor }

    override fun record(event: AuditEvent) {
        check(event.action != failing) { "테스트 장애" }
        events += event
    }
}

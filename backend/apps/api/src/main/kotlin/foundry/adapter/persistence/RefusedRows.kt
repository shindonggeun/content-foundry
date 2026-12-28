package foundry.adapter.persistence

import foundry.application.kinds
import org.springframework.dao.DataIntegrityViolationException

/** PostgreSQL 은 거절한 행을 오류 문장에 적는다. 사람이 쓴 글이 로그에 남지 않게 원인을 붙이지 않는다. */
internal fun <T> withoutRefusedRow(write: () -> T): T = try {
    write()
} catch (e: DataIntegrityViolationException) {
    throw IllegalStateException("글을 저장하지 못했습니다(${e.kinds()})")
}

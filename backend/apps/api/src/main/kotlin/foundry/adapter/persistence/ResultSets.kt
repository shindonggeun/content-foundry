package foundry.adapter.persistence

import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** NOT NULL 컬럼에만 쓴다. */
internal fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)

/** NOT NULL 컬럼에만 쓴다. */
internal fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

internal fun ResultSet.instantOrNull(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()

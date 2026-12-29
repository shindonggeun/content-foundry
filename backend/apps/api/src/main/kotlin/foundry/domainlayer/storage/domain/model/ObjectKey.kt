package foundry.domainlayer.storage.domain.model

import java.util.UUID

/** object 의 위치. 종류를 나눠, 확정한 파일을 덮어쓰거나 지우는 호출은 컴파일되지 않는다. */
sealed interface ObjectKey {
    val value: String
}

/** 확정한 파일. `contracts/asset-ref.schema.json` 의 `objectKey` 다. */
data class FinalKey(override val value: String) : ObjectKey {
    constructor(channelId: UUID, assetId: UUID, extension: String) :
        this("channels/$channelId/assets/$assetId/original.$extension")

    val extension: String get() = value.substringAfterLast('.')

    init {
        require(value.startsWith("channels/")) { "최종 위치가 아닙니다: $value" }
    }
}

/** 확정하기 전의 파일. 올릴 때마다 새 위치를 쓴다. */
data class TempKey(override val value: String) : ObjectKey {
    init {
        require(value.startsWith("uploads/")) { "임시 위치가 아닙니다: $value" }
    }

    companion object {
        fun next(channelId: UUID, assetId: UUID) = TempKey(prefix(channelId, assetId) + UUID.randomUUID())

        /** 한 asset 이 올린 모든 임시 파일의 접두어. */
        fun prefix(channelId: UUID, assetId: UUID) = "uploads/$channelId/$assetId/"
    }
}

/** 양 끝을 포함한다. */
data class ByteRange(val first: Long, val last: Long) {
    val length: Long get() = last - first + 1
}

package foundry.domainlayer.storage.domain.model

/** 저장소를 쓸 수 없거나 요청의 결과를 모른다. 저장됐는지는 `ObjectStorage.exists` 로 확인한다. */
class StorageUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ObjectMissingException(key: ObjectKey) : RuntimeException("object 가 없습니다: ${key.value}")

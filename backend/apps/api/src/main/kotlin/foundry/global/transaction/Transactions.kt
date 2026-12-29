package foundry.global.transaction

import org.springframework.transaction.support.TransactionSynchronizationManager

/** 토큰 파일을 잠그거나 외부를 부르는 동안 DB 연결을 잡고 있지 않게 한다. */
internal fun requireNoTransaction() = check(!TransactionSynchronizationManager.isActualTransactionActive()) {
    "토큰과 공급사 호출은 DB 트랜잭션 밖에서 다뤄야 합니다"
}

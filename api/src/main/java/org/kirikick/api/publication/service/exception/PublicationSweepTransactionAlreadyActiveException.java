package org.kirikick.api.publication.service.exception;

public final class PublicationSweepTransactionAlreadyActiveException extends IllegalStateException {
  public PublicationSweepTransactionAlreadyActiveException() {
    super("스위퍼는 활성 트랜잭션 안에서 실행할 수 없습니다.");
  }
}

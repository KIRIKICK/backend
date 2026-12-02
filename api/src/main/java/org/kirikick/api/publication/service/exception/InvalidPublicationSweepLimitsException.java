package org.kirikick.api.publication.service.exception;

public final class InvalidPublicationSweepLimitsException extends IllegalArgumentException {
  public InvalidPublicationSweepLimitsException() {
    super("스위퍼 처리 상한이 유효하지 않습니다.");
  }
}

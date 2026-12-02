package org.kirikick.api.publication.service.exception;

public final class UnexpectedPublicationSweepDeleteCountException extends IllegalStateException {
  public UnexpectedPublicationSweepDeleteCountException() {
    super("스위퍼 삭제 건수는 0건 또는 1건이어야 합니다.");
  }
}

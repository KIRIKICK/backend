package org.kirikick.api.publication.service.model;

import java.time.Instant;
import java.util.Objects;
import org.kirikick.api.publication.domain.PublicationRequestKey;

public record PublicationSweepCursor(
    Instant scanCutoff, Instant recordExpiresAt, long userId, PublicationRequestKey requestKey) {
  public PublicationSweepCursor {
    Objects.requireNonNull(scanCutoff, "Missing sweep cutoff");
    Objects.requireNonNull(recordExpiresAt, "Missing sweep position");
    Objects.requireNonNull(requestKey, "Missing sweep key");
  }

  @Override
  public String toString() {
    return "Cursor[redacted]";
  }
}

package org.kirikick.api.publication.repository.model;

import java.time.Instant;
import java.util.UUID;
import org.kirikick.api.publication.domain.PublicationRequestKey;

public record PublicationSweepCandidate(
    Instant recordExpiresAt,
    long userId,
    PublicationRequestKey requestKey,
    UUID claimId,
    long gameId) {
  @Override
  public String toString() {
    return "PublicationSweepCandidate[redacted]";
  }
}

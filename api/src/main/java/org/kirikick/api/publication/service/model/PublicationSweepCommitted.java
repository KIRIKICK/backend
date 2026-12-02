package org.kirikick.api.publication.service.model;

import java.util.Objects;
import org.springframework.lang.Nullable;

public record PublicationSweepCommitted(
    int candidateLimit,
    int deleteLimit,
    PublicationSweepStats stats,
    int committedDeleted,
    @Nullable PublicationSweepCursor nextCursor)
    implements PublicationSweepResult {

  public PublicationSweepCommitted {
    Objects.requireNonNull(stats, "Missing sweep stats");
  }

  @Override
  public PublicationSweepStatus status() {
    return PublicationSweepStatus.COMMITTED;
  }
}

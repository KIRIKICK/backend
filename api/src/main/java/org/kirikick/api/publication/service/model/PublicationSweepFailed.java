package org.kirikick.api.publication.service.model;

public record PublicationSweepFailed(
    PublicationSweepStatus status, PublicationSweepStage stage, int candidateLimit, int deleteLimit)
    implements PublicationSweepResult {
  @Override
  public int committedDeleted() {
    return 0;
  }
}

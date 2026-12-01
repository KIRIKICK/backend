package org.kirikick.api.publication.service.model;

public sealed interface PublicationSweepResult
    permits PublicationSweepCommitted, PublicationSweepFailed {
  PublicationSweepStatus status();

  int committedDeleted();
}

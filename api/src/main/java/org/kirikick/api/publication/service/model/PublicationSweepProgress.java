package org.kirikick.api.publication.service.model;

import java.util.Objects;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.Nullable;

@RequiredArgsConstructor
public final class PublicationSweepProgress {
  private final int selected;
  private int inspected;
  private int acquired;
  private int unacquiredOrMissing;
  private int staleGeneration;
  private int unreadableOrInconsistent;
  private int notExpiredAfterLock;
  private int deleteNotApplied;
  @Getter private int deleted;
  @Nullable private PublicationSweepCursor nextCursor;

  public void recordInspection(PublicationSweepCursor cursor) {
    nextCursor = Objects.requireNonNull(cursor, "스위퍼 검사 커서가 필요합니다.");
    inspected++;
  }

  public void recordAcquisition() {
    acquired++;
  }

  public void recordUnacquiredOrMissing() {
    unacquiredOrMissing++;
  }

  public void recordStaleGeneration() {
    staleGeneration++;
  }

  public void recordUnreadableOrInconsistent() {
    unreadableOrInconsistent++;
  }

  public void recordNotExpiredAfterLock() {
    notExpiredAfterLock++;
  }

  public void recordDeleteNotApplied() {
    deleteNotApplied++;
  }

  public void recordDeletion() {
    deleted++;
  }

  public PublicationSweepCommitted toCommitted(int candidateLimit, int deleteLimit) {
    var stats =
        new PublicationSweepStats(
            selected,
            inspected,
            acquired,
            unacquiredOrMissing,
            staleGeneration,
            unreadableOrInconsistent,
            notExpiredAfterLock,
            deleteNotApplied);
    var continuation = inspected == selected && selected < candidateLimit ? null : nextCursor;
    return new PublicationSweepCommitted(candidateLimit, deleteLimit, stats, deleted, continuation);
  }
}

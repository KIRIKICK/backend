package org.kirikick.api.publication.service.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.kirikick.api.publication.domain.PublicationRequestKey;

class PublicationSweepProgressTest {
  @Test
  @DisplayName("진행 객체는 검사와 처리 결과를 누적해 확정 결과의 통계를 만든다")
  void accumulatesCountersIntoCommittedSnapshot() {
    var progress = new PublicationSweepProgress(10);
    for (int id = 1; id <= 9; id++) {
      progress.recordInspection(cursor(id));
    }
    for (int count = 0; count < 8; count++) {
      progress.recordAcquisition();
    }
    progress.recordUnacquiredOrMissing();
    progress.recordStaleGeneration();
    progress.recordStaleGeneration();
    progress.recordUnreadableOrInconsistent();
    progress.recordNotExpiredAfterLock();
    progress.recordDeleteNotApplied();
    progress.recordDeletion();
    progress.recordDeletion();
    progress.recordDeletion();

    var committed = progress.toCommitted(10, 3);

    assertThat(committed.status()).isEqualTo(PublicationSweepStatus.COMMITTED);
    assertThat(committed.candidateLimit()).isEqualTo(10);
    assertThat(committed.deleteLimit()).isEqualTo(3);
    assertThat(committed.stats()).isEqualTo(new PublicationSweepStats(10, 9, 8, 1, 2, 1, 1, 1));
    assertThat(committed.committedDeleted()).isEqualTo(3);
    assertThat(committed.nextCursor()).isEqualTo(cursor(9));
  }

  @Test
  @DisplayName("진행 상태가 바뀌어도 이미 생성한 확정 결과의 통계와 커서는 바뀌지 않는다")
  void keepsCommittedSnapshotImmutable() {
    var progress = new PublicationSweepProgress(2);
    progress.recordInspection(cursor(1));
    progress.recordAcquisition();
    progress.recordDeletion();
    var first = progress.toCommitted(2, 2);

    progress.recordInspection(cursor(2));
    progress.recordAcquisition();
    progress.recordDeletion();
    var second = progress.toCommitted(2, 2);

    assertThat(first.stats()).isEqualTo(new PublicationSweepStats(2, 1, 1, 0, 0, 0, 0, 0));
    assertThat(first.committedDeleted()).isOne();
    assertThat(first.nextCursor()).isEqualTo(cursor(1));
    assertThat(second.stats()).isEqualTo(new PublicationSweepStats(2, 2, 2, 0, 0, 0, 0, 0));
    assertThat(second.committedDeleted()).isEqualTo(2);
    assertThat(second.nextCursor()).isEqualTo(cursor(2));
  }

  @Test
  @DisplayName("새 진행 객체는 다른 진행 객체의 집계를 공유하지 않는다")
  void isolatesProgressInstances() {
    var first = new PublicationSweepProgress(1);
    first.recordInspection(cursor(1));
    first.recordAcquisition();
    first.recordDeletion();

    var second = new PublicationSweepProgress(1).toCommitted(2, 1);

    assertThat(second.stats()).isEqualTo(new PublicationSweepStats(1, 0, 0, 0, 0, 0, 0, 0));
    assertThat(second.committedDeleted()).isZero();
    assertThat(second.nextCursor()).isNull();
  }

  @ParameterizedTest(name = "후보={0}, 검사={1}, 상한={2}, 예상 커서={3}")
  @CsvSource({"0,0,3,0", "2,2,3,0", "3,3,3,3", "2,1,3,1"})
  @DisplayName("마지막 후보까지 검사한 미달 페이지에서만 다음 커서를 제거한다")
  void preservesCursorUntilCandidateScanIsExhausted(
      int selected, int inspected, int candidateLimit, int expectedCursorId) {
    var progress = new PublicationSweepProgress(selected);
    for (int id = 1; id <= inspected; id++) {
      progress.recordInspection(cursor(id));
    }

    var committed = progress.toCommitted(candidateLimit, 1);

    if (expectedCursorId == 0) {
      assertThat(committed.nextCursor()).isNull();
    } else {
      assertThat(committed.nextCursor()).isEqualTo(cursor(expectedCursorId));
    }
  }

  @Test
  @DisplayName("검사 커서가 없으면 집계 상태를 변경하지 않고 거절한다")
  void rejectsMissingInspectionCursorWithoutChangingProgress() {
    var progress = new PublicationSweepProgress(1);

    assertThatThrownBy(() -> progress.recordInspection(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("스위퍼 검사 커서가 필요합니다.");
    var committed = progress.toCommitted(1, 1);
    assertThat(committed.stats()).isEqualTo(new PublicationSweepStats(1, 0, 0, 0, 0, 0, 0, 0));
    assertThat(committed.nextCursor()).isNull();
  }

  private static PublicationSweepCursor cursor(long id) {
    var expiry = Instant.parse("2030-01-01T00:00:00Z");
    return new PublicationSweepCursor(
        expiry.plusSeconds(1), expiry, id, new PublicationRequestKey("sweep-progress-" + id));
  }
}

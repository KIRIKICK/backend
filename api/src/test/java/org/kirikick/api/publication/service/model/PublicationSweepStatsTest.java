package org.kirikick.api.publication.service.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PublicationSweepStatsTest {
  @Test
  @DisplayName("스위퍼 관측 통계는 여덟 카운터를 순서대로 보존한다")
  void preservesAllCounters() {
    var stats = new PublicationSweepStats(1, 2, 3, 4, 5, 6, 7, 8);

    assertThat(stats)
        .extracting(
            PublicationSweepStats::selected,
            PublicationSweepStats::inspected,
            PublicationSweepStats::acquired,
            PublicationSweepStats::unacquiredOrMissing,
            PublicationSweepStats::staleGeneration,
            PublicationSweepStats::unreadableOrInconsistent,
            PublicationSweepStats::notExpiredAfterLock,
            PublicationSweepStats::deleteNotApplied)
        .containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
  }

  @Test
  @DisplayName("스위퍼 성공 결과는 관측 통계 누락을 거절한다")
  void rejectsMissingStats() {
    assertThatThrownBy(() -> new PublicationSweepCommitted(2, 1, null, 0, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("Missing sweep stats");
  }
}

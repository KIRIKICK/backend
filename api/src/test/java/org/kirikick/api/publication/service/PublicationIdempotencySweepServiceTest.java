package org.kirikick.api.publication.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.kirikick.api.common.exception.DomainException;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.domain.exception.PublicationErrorCode;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.repository.model.ExistingReservation;
import org.kirikick.api.publication.repository.model.PublicationSweepCandidate;
import org.kirikick.api.publication.repository.model.PublicationSweepLock;
import org.kirikick.api.publication.service.exception.InvalidPublicationSweepLimitsException;
import org.kirikick.api.publication.service.exception.PublicationSweepTransactionAlreadyActiveException;
import org.kirikick.api.publication.service.model.PublicationSweepCommitted;
import org.kirikick.api.publication.service.model.PublicationSweepCursor;
import org.kirikick.api.publication.service.model.PublicationSweepFailed;
import org.kirikick.api.publication.service.model.PublicationSweepStage;
import org.kirikick.api.publication.service.model.PublicationSweepStatus;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.CallbackPreferringPlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PublicationIdempotencySweepServiceTest {
  private static final Instant EXPIRY = Instant.parse("2030-01-01T00:00:00Z");
  private static final Instant CUTOFF = EXPIRY.plusSeconds(1);
  private final PublicationIdempotencyRepository records =
      mock(PublicationIdempotencyRepository.class);
  private final DbTimeSource clock = mock(DbTimeSource.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final PublicationIdempotencySweepService sweeper =
      new PublicationIdempotencySweepService(records, clock, transactions);

  @BeforeEach
  void transaction() {
    given(transactions.getTransaction(any())).willReturn(new SimpleTransactionStatus());
    given(clock.readCurrentTime()).willReturn(CUTOFF);
  }

  @ParameterizedTest(name = "candidate={0}, delete={1}")
  @CsvSource({"0,1", "-1,1", "1,0", "1,-1", "1,2"})
  @DisplayName("U1: 잘못된 상한은 DB와 트랜잭션 매니저 접근 전에 거부한다")
  void rejectsInvalidLimits(int candidates, int deletes) {
    assertThatThrownBy(() -> sweeper.sweep(candidates, deletes, null))
        .isExactlyInstanceOf(InvalidPublicationSweepLimitsException.class)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("스위퍼 처리 상한이 유효하지 않습니다.");
    then(records).shouldHaveNoInteractions();
    then(clock).shouldHaveNoInteractions();
    then(transactions).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("U1: 외부 실제 트랜잭션은 DB와 TM 접근 전에 거부한다")
  void rejectsAmbientTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> sweeper.sweep(1, 1, null))
          .isExactlyInstanceOf(PublicationSweepTransactionAlreadyActiveException.class)
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("스위퍼는 활성 트랜잭션 안에서 실행할 수 없습니다.");
      then(records).shouldHaveNoInteractions();
      then(clock).shouldHaveNoInteractions();
      then(transactions).shouldHaveNoInteractions();
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  @DisplayName("U1/U2: null 시작은 DB cutoff를 읽고 독립 REQUIRED READ COMMITTED로 빈 순회를 마친다")
  void emptyCycleUsesRequiredReadCommitted() {
    given(records.findSweepCandidates(eq(CUTOFF), isNull(), eq(0L), isNull(), eq(3)))
        .willReturn(List.of());
    var result = (PublicationSweepCommitted) sweeper.sweep(3, 2, null);
    assertThat(result.stats().selected()).isZero();
    assertThat(result.nextCursor()).isNull();
    assertCounts(result);
    var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
    then(transactions).should().getTransaction(definition.capture());
    assertThat(definition.getValue().getPropagationBehavior())
        .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
    assertThat(definition.getValue().getIsolationLevel())
        .isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
    then(transactions).should().commit(any());
  }

  @Test
  @DisplayName("U2/U4: 배타적 제외와 DELETE0도 시도한 후보까지만 cursor를 전진시킨다")
  void classifiesEachAttemptExactlyOnce() {
    var candidates =
        List.of(candidate(1), candidate(2), candidate(3), candidate(4), candidate(5), candidate(6));
    given(records.findSweepCandidates(any(), isNull(), anyLong(), isNull(), anyInt()))
        .willReturn(candidates);
    given(records.lockForSweep(candidates.get(0))).willReturn(Optional.empty());
    for (int i = 1; i < candidates.size(); i++) {
      var row = row(candidates.get(i));
      given(records.lockForSweep(candidates.get(i)))
          .willReturn(Optional.of(new PublicationSweepLock(row, i != 1)));
      given(records.requireCompletedRecordExpiresAt(row)).willReturn(EXPIRY);
    }
    given(records.requireCompletedRecordExpiresAt(row(candidates.get(2))))
        .willThrow(new DomainException(PublicationErrorCode.UNREADABLE_PUBLICATION_RECORD));
    given(clock.readCurrentTime()).willReturn(CUTOFF, EXPIRY.minusNanos(1000), CUTOFF, CUTOFF);
    given(records.deleteForSweep(candidates.get(4))).willReturn(0);
    given(records.deleteForSweep(candidates.get(5))).willReturn(1);
    var result = (PublicationSweepCommitted) sweeper.sweep(6, 2, null);
    assertThat(result.stats().selected()).isEqualTo(6);
    assertThat(result.stats().inspected()).isEqualTo(6);
    assertThat(result.stats().acquired()).isEqualTo(5);
    assertThat(result.stats().unacquiredOrMissing()).isEqualTo(1);
    assertThat(result.stats().staleGeneration()).isEqualTo(1);
    assertThat(result.stats().unreadableOrInconsistent()).isEqualTo(1);
    assertThat(result.stats().notExpiredAfterLock()).isEqualTo(1);
    assertThat(result.stats().deleteNotApplied()).isEqualTo(1);
    assertThat(result.committedDeleted()).isEqualTo(1);
    assertThat(result.nextCursor().requestKey()).isEqualTo(candidates.getLast().requestKey());
    assertCounts(result);
  }

  @Test
  @DisplayName("U2: 삭제 상한 뒤 미시도 prefetch를 넘지 않고 continuation에서 cutoff를 유지한다")
  void deleteCapPreservesUnattemptedCandidates() {
    var first = candidate(1);
    var second = candidate(2);
    given(records.findSweepCandidates(eq(CUTOFF), isNull(), eq(0L), isNull(), eq(3)))
        .willReturn(List.of(first, second));
    given(records.lockForSweep(first))
        .willReturn(Optional.of(new PublicationSweepLock(row(first), true)));
    given(records.requireCompletedRecordExpiresAt(row(first))).willReturn(EXPIRY);
    given(records.deleteForSweep(first)).willReturn(1);
    var result = (PublicationSweepCommitted) sweeper.sweep(3, 1, null);
    assertThat(result.stats().selected()).isEqualTo(2);
    assertThat(result.stats().inspected()).isEqualTo(1);
    assertThat(result.nextCursor())
        .isEqualTo(new PublicationSweepCursor(CUTOFF, EXPIRY, 1, first.requestKey()));
    then(records).should(never()).lockForSweep(second);
    given(records.findSweepCandidates(CUTOFF, EXPIRY, 1, first.requestKey(), 3))
        .willReturn(List.of());
    assertThat(((PublicationSweepCommitted) sweeper.sweep(3, 1, result.nextCursor())).nextCursor())
        .isNull();
    then(clock).should(times(2)).readCurrentTime();
    assertCounts(result);
  }

  @Test
  @DisplayName("U2: 유효한 저장 키는 UUID v4 추가 정책 없이 cursor에서 허용한다")
  void cursorAcceptsPersistedKeysAndRedactsAllSortKeys() {
    var cursor =
        new PublicationSweepCursor(
            CUTOFF, EXPIRY, 987654321L, new PublicationRequestKey("sentinel-key"));
    assertThat(cursor.toString()).doesNotContain("sentinel", "987654321", "2030");
    assertThat(candidate(1).toString()).doesNotContain("sentinel", "2030");
    assertThatThrownBy(
            () -> new PublicationSweepCursor(null, EXPIRY, 1, new PublicationRequestKey("key")))
        .isInstanceOf(NullPointerException.class);
  }

  @ParameterizedTest(name = "expiry 대비 now {0} microseconds, deleted={1}")
  @CsvSource({"-1,0", "0,1", "1,1"})
  @DisplayName("U3: 검증 후 별도 시각의 만료 미만·동일·초과 경계를 적용한다")
  void rechecksTimeAfterValidation(long microseconds, int deleted) {
    var c = candidate(1);
    given(clock.readCurrentTime()).willReturn(CUTOFF, EXPIRY.plusNanos(microseconds * 1000));
    given(records.findSweepCandidates(any(), isNull(), anyLong(), isNull(), anyInt()))
        .willReturn(List.of(c));
    given(records.lockForSweep(c)).willReturn(Optional.of(new PublicationSweepLock(row(c), true)));
    given(records.requireCompletedRecordExpiresAt(row(c))).willReturn(EXPIRY);
    given(records.deleteForSweep(c)).willReturn(1);
    var result = (PublicationSweepCommitted) sweeper.sweep(2, 1, null);
    assertThat(result.committedDeleted()).isEqualTo(deleted);
    assertThat(result.stats().notExpiredAfterLock()).isEqualTo(1 - deleted);
    assertThat(result.nextCursor()).isNull();
    var order = inOrder(records, clock);
    then(records).should(order).requireCompletedRecordExpiresAt(row(c));
    then(clock).should(order).readCurrentTime();
    if (deleted == 1) {
      then(records).should(order).deleteForSweep(c);
    } else {
      then(records).should(never()).deleteForSweep(c);
    }
    assertCounts(result);
  }

  @Test
  @DisplayName("U1: 임의의 절대 최대 상한을 추가하지 않는다")
  void acceptsAllPositiveIntLimits() {
    given(
            records.findSweepCandidates(
                eq(CUTOFF), isNull(), eq(0L), isNull(), eq(Integer.MAX_VALUE)))
        .willReturn(List.of());
    assertThat(sweeper.sweep(Integer.MAX_VALUE, Integer.MAX_VALUE, null).status())
        .isEqualTo(PublicationSweepStatus.COMMITTED);
  }

  @Test
  @DisplayName("U1: Grace 설정 없이 내부 스위퍼 빈을 등록한다")
  void registersWithoutGraceConfiguration() {
    new ApplicationContextRunner()
        .withBean(PublicationIdempotencyRepository.class, () -> records)
        .withBean(DbTimeSource.class, () -> clock)
        .withBean(PlatformTransactionManager.class, () -> transactions)
        .withUserConfiguration(PublicationIdempotencySweepService.class)
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .hasSingleBean(PublicationIdempotencySweepService.class));
  }

  @Test
  @DisplayName("U3/U4: 알려진 손상 외 SQL·도메인·런타임 오류는 작업 실패로 중단한다")
  void unexpectedErrorsAbortWithoutProvisionalBreakdown() {
    for (RuntimeException failure :
        List.of(
            new DataAccessResourceFailureException("sentinel SQL parameter"),
            new DomainException(PublicationErrorCode.IDEMPOTENCY_KEY_CONFLICT),
            new IllegalStateException("sentinel raw input"))) {
      var c = candidate(1);
      given(records.findSweepCandidates(any(), any(), anyLong(), any(), anyInt()))
          .willReturn(List.of(c));
      given(records.lockForSweep(c))
          .willReturn(Optional.of(new PublicationSweepLock(row(c), true)));
      willThrow(failure).given(records).requireCompletedRecordExpiresAt(row(c));
      var result = (PublicationSweepFailed) sweeper.sweep(2, 1, null);
      assertThat(result.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
      assertThat(result.stage()).isEqualTo(PublicationSweepStage.WORK);
      assertFailureShape(result);
    }
  }

  @Test
  @DisplayName("배치별 집계는 독립적이며 일부 삭제 후 작업 실패도 성공 삭제로 노출하지 않는다")
  void isolatesBatchProgressAndDiscardsPartialWorkOnFailure() {
    var first = candidate(1);
    var second = candidate(2);
    given(records.findSweepCandidates(any(), any(), anyLong(), any(), anyInt()))
        .willReturn(List.of(first), List.of(first, second), List.of());
    given(records.lockForSweep(first))
        .willReturn(Optional.of(new PublicationSweepLock(row(first), true)));
    given(records.requireCompletedRecordExpiresAt(row(first))).willReturn(EXPIRY);
    given(records.deleteForSweep(first)).willReturn(1);
    given(records.lockForSweep(second))
        .willThrow(new DataAccessResourceFailureException("sentinel later lock failure"));

    var committed = (PublicationSweepCommitted) sweeper.sweep(2, 2, null);
    var failed = (PublicationSweepFailed) sweeper.sweep(2, 2, null);
    var empty = (PublicationSweepCommitted) sweeper.sweep(2, 2, null);

    assertThat(committed.stats().selected()).isOne();
    assertThat(committed.stats().inspected()).isOne();
    assertThat(committed.committedDeleted()).isOne();
    assertThat(committed.nextCursor()).isNull();
    assertThat(failed.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
    assertThat(failed.stage()).isEqualTo(PublicationSweepStage.WORK);
    assertThat(failed.committedDeleted()).isZero();
    assertThat(empty.stats().selected()).isZero();
    assertThat(empty.stats().inspected()).isZero();
    assertThat(empty.committedDeleted()).isZero();
    assertThat(empty.nextCursor()).isNull();
    then(transactions).should(times(2)).commit(any());
    then(transactions).should().rollback(any());
  }

  @Test
  @DisplayName("U4/U5: callback 완료 후 commit 오류는 미확인으로만 반환하고 원문·잠정 집계를 로그에 남기지 않는다")
  void commitFailureIsUnconfirmedAndRedacted() {
    var logger = (Logger) LoggerFactory.getLogger(PublicationIdempotencySweepService.class);
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      var c = candidate(1);
      given(records.findSweepCandidates(any(), any(), anyLong(), any(), anyInt()))
          .willReturn(List.of(c));
      given(records.lockForSweep(c))
          .willReturn(Optional.of(new PublicationSweepLock(row(c), true)));
      given(records.requireCompletedRecordExpiresAt(row(c))).willReturn(EXPIRY);
      given(records.deleteForSweep(c)).willReturn(1);
      willThrow(new IllegalStateException("sentinel-secret SQL")).given(transactions).commit(any());
      var result = (PublicationSweepFailed) sweeper.sweep(2, 1, null);
      assertThat(result.status()).isEqualTo(PublicationSweepStatus.COMMIT_UNCONFIRMED);
      assertThat(result.stage()).isEqualTo(PublicationSweepStage.COMMIT_OR_COMPLETION);
      assertFailureShape(result);
      assertThat(events.list).hasSize(1);
      var event = events.list.getFirst();
      assertThat(event.getThrowableProxy()).isNull();
      assertThat(event.getFormattedMessage())
          .contains(
              "COMMIT_UNCONFIRMED", "COMMIT_OR_COMPLETION", "candidateLimit=2", "deleteLimit=1")
          .doesNotContain("sentinel", "2030", "selected", "inspected", "acquired", "Deleted");
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  @DisplayName("U4: 트랜잭션 경계의 null 반환은 확정 집계 대신 안전한 작업 실패로 처리한다")
  void nullTransactionResultIsNotReportedAsCommitted() {
    var returningNull = mock(CallbackPreferringPlatformTransactionManager.class);
    given(returningNull.execute(any(), any())).willReturn(null);

    var result =
        new PublicationIdempotencySweepService(records, clock, returningNull).sweep(2, 1, null);

    assertThat(result)
        .isEqualTo(
            new PublicationSweepFailed(
                PublicationSweepStatus.BATCH_FAILED, PublicationSweepStage.WORK, 2, 1));
    then(records).shouldHaveNoInteractions();
    then(clock).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("성공 로그는 숫자 통계를 묶고 요청 키와 커서는 출력하지 않는다")
  void successfulLogGroupsStatsWithoutLoggingCursorOrInput() {
    var logger = (Logger) LoggerFactory.getLogger(PublicationIdempotencySweepService.class);
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      var c = candidate(1);
      given(records.findSweepCandidates(any(), any(), anyLong(), any(), anyInt()))
          .willReturn(List.of(c));
      given(records.lockForSweep(c))
          .willReturn(Optional.of(new PublicationSweepLock(row(c), true)));
      given(records.requireCompletedRecordExpiresAt(row(c))).willReturn(EXPIRY);
      given(records.deleteForSweep(c)).willReturn(1);

      var result = (PublicationSweepCommitted) sweeper.sweep(1, 1, null);

      assertThat(result.nextCursor()).isNotNull();
      assertThat(events.list).hasSize(1);
      var event = events.list.getFirst();
      assertThat(event.getLevel()).isEqualTo(Level.INFO);
      assertThat(event.getThrowableProxy()).isNull();
      assertThat(event.getFormattedMessage())
          .contains(
              "publication_sweep",
              "status=COMMITTED",
              "candidateLimit=1",
              "deleteLimit=1",
              "stats=PublicationSweepStats[",
              "selected=1",
              "inspected=1",
              "acquired=1",
              "unacquiredOrMissing=0",
              "staleGeneration=0",
              "unreadableOrInconsistent=0",
              "notExpiredAfterLock=0",
              "deleteNotApplied=0",
              "committedDeleted=1")
          .doesNotContain("sentinel", "2030", "Cursor", "nextCursor", "requestKey");
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @ParameterizedTest(name = "삭제 건수={0}")
  @CsvSource({"-1", "2"})
  @DisplayName("삭제 건수가 예상 범위를 벗어나면 집계를 노출하지 않고 배치를 롤백한다")
  void unexpectedDeleteCountRollsBackBatch(int affectedRows) {
    var c = candidate(1);
    given(records.findSweepCandidates(any(), any(), anyLong(), any(), anyInt()))
        .willReturn(List.of(c));
    given(records.lockForSweep(c)).willReturn(Optional.of(new PublicationSweepLock(row(c), true)));
    given(records.requireCompletedRecordExpiresAt(row(c))).willReturn(EXPIRY);
    given(records.deleteForSweep(c)).willReturn(affectedRows);

    var result = (PublicationSweepFailed) sweeper.sweep(2, 1, null);

    assertThat(result.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
    assertThat(result.stage()).isEqualTo(PublicationSweepStage.WORK);
    assertFailureShape(result);
    then(transactions).should().rollback(any());
    then(transactions).should(never()).commit(any());
  }

  private static void assertFailureShape(PublicationSweepFailed result) {
    assertThat(result.committedDeleted()).isZero();
    assertThat(result.candidateLimit()).isEqualTo(2);
    assertThat(result.deleteLimit()).isEqualTo(1);
    assertThat(
            Arrays.stream(PublicationSweepFailed.class.getRecordComponents()).map(c -> c.getName()))
        .containsExactly("status", "stage", "candidateLimit", "deleteLimit");
    assertThat(result.toString()).doesNotContain("sentinel");
  }

  private static void assertCounts(PublicationSweepCommitted result) {
    assertThat(result.status()).isEqualTo(PublicationSweepStatus.COMMITTED);
    assertThat(result.stats().selected())
        .isBetween(result.stats().inspected(), result.candidateLimit());
    assertThat(result.stats().inspected())
        .isEqualTo(result.stats().acquired() + result.stats().unacquiredOrMissing());
    assertThat(result.stats().acquired())
        .isEqualTo(
            result.committedDeleted()
                + result.stats().staleGeneration()
                + result.stats().unreadableOrInconsistent()
                + result.stats().notExpiredAfterLock()
                + result.stats().deleteNotApplied());
    assertThat(result.committedDeleted()).isBetween(0, result.deleteLimit());
  }

  private static PublicationSweepCandidate candidate(long id) {
    return new PublicationSweepCandidate(
        EXPIRY, id, new PublicationRequestKey("sentinel-key-" + id), new UUID(0, id), id);
  }

  private static ExistingReservation row(PublicationSweepCandidate c) {
    return new ExistingReservation(
        c.userId(),
        c.requestKey(),
        "sentinel-raw",
        c.gameId(),
        c.recordExpiresAt().toString(),
        true,
        c.claimId());
  }
}

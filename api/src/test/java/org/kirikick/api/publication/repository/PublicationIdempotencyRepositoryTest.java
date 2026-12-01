package org.kirikick.api.publication.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.kirikick.api.common.exception.DomainException;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.domain.PublicationInput;
import org.kirikick.api.publication.domain.PublicationKind;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.domain.exception.PublicationErrorCode;
import org.kirikick.api.publication.repository.model.ExistingReservation;
import org.kirikick.api.publication.repository.model.PublicationClaim;
import org.kirikick.api.publication.repository.model.PublicationReplay;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.MappedQuerySpec;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;

class PublicationIdempotencyRepositoryTest {
  @Test
  @DisplayName("만료 시각이 있는 이어 조회는 요청 키가 없으면 명시적으로 거절한다")
  void requiresKeyWhenSweepCursorHasExpiry() {
    var jdbc = mock(JdbcClient.class);
    var statement = mock(StatementSpec.class);
    given(jdbc.sql(anyString())).willReturn(statement);
    given(statement.param(anyString(), any())).willReturn(statement);
    var records = new PublicationIdempotencyRepository(jdbc, mock(DbTimeSource.class));

    assertThatNullPointerException()
        .isThrownBy(() -> records.findSweepCandidates(Instant.EPOCH, Instant.EPOCH, 1, null, 1))
        .withMessage("Missing sweep cursor key");
  }

  @Test
  @DisplayName("kick-add 선점 성공은 잠금 재조회를 하지 않는다")
  void returnsFirstClaimWithoutLockedReread() {
    var jdbc = mock(JdbcClient.class);
    var records = spy(new PublicationIdempotencyRepository(jdbc, mock(DbTimeSource.class)));
    var claim = claim();
    willReturn(Optional.of(claim)).given(records).tryClaim(USER_ID, KEY, INPUT);

    assertThat(records.reserveNkKickAdd(USER_ID, KEY, INPUT)).isSameAs(claim);

    then(records).should().tryClaim(USER_ID, KEY, INPUT);
    then(jdbc).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("첫 선점이 비어도 현재 행을 잠그면 재시도하지 않는다")
  void returnsFirstLockedExistingWithoutRetry() {
    var existing = existing();
    var fixture = recordsWithLockedReads(Optional.of(existing));
    willReturn(Optional.empty()).given(fixture.records).tryClaim(USER_ID, KEY, INPUT);

    assertThat(fixture.records.reserveNkKickAdd(USER_ID, KEY, INPUT)).isSameAs(existing);

    then(fixture.records).should().tryClaim(USER_ID, KEY, INPUT);
    then(fixture.query).should().optional();
  }

  @Test
  @DisplayName("첫 선점과 잠금 조회가 모두 비면 두번째 선점만 시도한다")
  void retriesOnceWhenFirstPairIsAbsentAndSecondClaimSucceeds() {
    var claim = claim();
    var fixture = recordsWithLockedReads(Optional.empty());
    willReturn(Optional.empty(), Optional.of(claim))
        .given(fixture.records)
        .tryClaim(USER_ID, KEY, INPUT);

    assertThat(fixture.records.reserveNkKickAdd(USER_ID, KEY, INPUT)).isSameAs(claim);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, KEY, INPUT);
    then(fixture.query).should().optional();
  }

  @Test
  @DisplayName("두번째 잠금 조회에서 현재 행을 얻으면 즉시 반환한다")
  void returnsSecondLockedExistingWithoutThirdClaim() {
    var existing = existing();
    var fixture = recordsWithLockedReads(Optional.empty(), Optional.of(existing));
    willReturn(Optional.empty(), Optional.empty())
        .given(fixture.records)
        .tryClaim(USER_ID, KEY, INPUT);

    assertThat(fixture.records.reserveNkKickAdd(USER_ID, KEY, INPUT)).isSameAs(existing);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, KEY, INPUT);
    then(fixture.query).should(times(2)).optional();
  }

  @Test
  @DisplayName("두 선점과 잠금 조회가 모두 비면 기존 claim-state 오류로 끝난다")
  void rejectsAfterExactlyTwoAbsentPairs() {
    var fixture = recordsWithLockedReads(Optional.empty(), Optional.empty());
    willReturn(Optional.empty(), Optional.empty())
        .given(fixture.records)
        .tryClaim(USER_ID, KEY, INPUT);

    assertThatThrownBy(() -> fixture.records.reserveNkKickAdd(USER_ID, KEY, INPUT))
        .isInstanceOf(DomainException.class)
        .extracting(exception -> ((DomainException) exception).getErrorCode())
        .isEqualTo(PublicationErrorCode.PUBLICATION_CLAIM_STATE_INVALID);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, KEY, INPUT);
    then(fixture.query).should(times(2)).optional();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  @DisplayName("선점 SQL과 런타임 오류는 재시도하지 않고 그대로 전파한다")
  void doesNotRetryClaimFailures(String ignored, RuntimeException failure) {
    var jdbc = mock(JdbcClient.class);
    var clock = mock(DbTimeSource.class);
    var records = spy(new PublicationIdempotencyRepository(jdbc, clock));
    willThrow(failure).given(records).tryClaim(USER_ID, KEY, INPUT);

    assertThatThrownBy(() -> records.reserveNkKickAdd(USER_ID, KEY, INPUT)).isSameAs(failure);

    then(records).should().tryClaim(USER_ID, KEY, INPUT);
    then(jdbc).shouldHaveNoInteractions();
    then(clock).shouldHaveNoInteractions();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  @DisplayName("잠금 조회 SQL과 런타임 오류는 재시도하지 않고 그대로 전파한다")
  void doesNotRetryLockedRereadFailures(String ignored, RuntimeException failure) {
    var fixture = recordsWithLockedReads(Optional.empty());
    willReturn(Optional.empty()).given(fixture.records).tryClaim(USER_ID, KEY, INPUT);
    willThrow(failure).given(fixture.statement).query(any(RowMapper.class));

    assertThatThrownBy(() -> fixture.records.reserveNkKickAdd(USER_ID, KEY, INPUT))
        .isSameAs(failure);

    then(fixture.records).should().tryClaim(USER_ID, KEY, INPUT);
    then(fixture.query).shouldHaveNoInteractions();
    then(fixture.clock).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("create 선점 성공은 잠금 재조회를 하지 않는다")
  void returnsFirstCreateClaimWithoutLockedReread() {
    var jdbc = mock(JdbcClient.class);
    var records = spy(new PublicationIdempotencyRepository(jdbc, mock(DbTimeSource.class)));
    var claim = createClaim();
    willReturn(Optional.of(claim)).given(records).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThat(records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT)).isSameAs(claim);

    then(records).should().tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(jdbc).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("create 현재 행은 strict restore 실패여도 선점을 재시도하지 않는다")
  void doesNotRetryCreateWhenFirstLockedRowIsUnreadable() {
    var fixture = recordsWithLockedReads(Optional.of(existing()));
    willReturn(Optional.empty()).given(fixture.records).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThatThrownBy(() -> fixture.records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT))
        .isInstanceOf(DomainException.class);

    then(fixture.records).should().tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(fixture.query).should().optional();
    then(fixture.clock).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("create 첫 부재 조합 뒤 두번째 선점 성공은 정확히 두번만 시도한다")
  void retriesCreateOnceWhenFirstPairIsAbsentAndSecondClaimSucceeds() {
    var claim = createClaim();
    var fixture = recordsWithLockedReads(Optional.empty());
    willReturn(Optional.empty(), Optional.of(claim))
        .given(fixture.records)
        .tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThat(fixture.records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT)).isSameAs(claim);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(fixture.query).should().optional();
  }

  @Test
  @DisplayName("create 두번째 현재 행은 strict restore 실패여도 세번째 선점이 없다")
  void doesNotRetryCreateAfterSecondLockedUnreadableRow() {
    var fixture = recordsWithLockedReads(Optional.empty(), Optional.of(existing()));
    willReturn(Optional.empty(), Optional.empty())
        .given(fixture.records)
        .tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThatThrownBy(() -> fixture.records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT))
        .isInstanceOf(DomainException.class);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(fixture.query).should(times(2)).optional();
    then(fixture.clock).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("create 두 부재 조합은 기존 claim-state 오류로 유한 종료한다")
  void rejectsCreateAfterExactlyTwoAbsentPairs() {
    var fixture = recordsWithLockedReads(Optional.empty(), Optional.empty());
    willReturn(Optional.empty(), Optional.empty())
        .given(fixture.records)
        .tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThatThrownBy(() -> fixture.records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT))
        .isInstanceOf(DomainException.class)
        .extracting(exception -> ((DomainException) exception).getErrorCode())
        .isEqualTo(PublicationErrorCode.PUBLICATION_CLAIM_STATE_INVALID);

    then(fixture.records).should(times(2)).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(fixture.query).should(times(2)).optional();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  @DisplayName("create 선점 SQL과 런타임 오류는 재시도하지 않고 그대로 전파한다")
  void doesNotRetryCreateClaimFailures(String ignored, RuntimeException failure) {
    var jdbc = mock(JdbcClient.class);
    var clock = mock(DbTimeSource.class);
    var records = spy(new PublicationIdempotencyRepository(jdbc, clock));
    willThrow(failure).given(records).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);

    assertThatThrownBy(() -> records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT))
        .isSameAs(failure);

    then(records).should().tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(jdbc).shouldHaveNoInteractions();
    then(clock).shouldHaveNoInteractions();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("failures")
  @DisplayName("create 잠금 조회 SQL과 런타임 오류는 재시도하지 않고 그대로 전파한다")
  void doesNotRetryCreateLockedRereadFailures(String ignored, RuntimeException failure) {
    var fixture = recordsWithLockedReads(Optional.empty());
    willReturn(Optional.empty()).given(fixture.records).tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    willThrow(failure).given(fixture.statement).query(any(RowMapper.class));

    assertThatThrownBy(() -> fixture.records.reserveNkCreate(USER_ID, CREATE_KEY, CREATE_INPUT))
        .isSameAs(failure);

    then(fixture.records).should().tryClaim(USER_ID, CREATE_KEY, CREATE_INPUT);
    then(fixture.query).shouldHaveNoInteractions();
    then(fixture.clock).shouldHaveNoInteractions();
  }

  @ParameterizedTest
  @EnumSource(PublicationKind.class)
  @DisplayName("만료 세대 교체 SQL 실패는 선점을 재시도하지 않고 전파한다")
  void doesNotRetryAcquisitionWhenExpiredReplacementSqlFails(PublicationKind kind) {
    var input = kind == PublicationKind.NK_CREATE ? CREATE_INPUT : INPUT;
    var requestKey = kind == PublicationKind.NK_CREATE ? CREATE_KEY : KEY;
    var jdbc = mock(JdbcClient.class);
    var rawStatement = mock(StatementSpec.class);
    var restoreStatement = mock(StatementSpec.class);
    var replacementStatement = mock(StatementSpec.class);
    @SuppressWarnings("unchecked")
    MappedQuerySpec<ExistingReservation> rawQuery = mock(MappedQuerySpec.class);
    @SuppressWarnings("unchecked")
    MappedQuerySpec<PublicationReplay> restoreQuery = mock(MappedQuerySpec.class);
    var clock = mock(DbTimeSource.class);
    var records = spy(new PublicationIdempotencyRepository(jdbc, clock));
    var expiry = Instant.parse("2026-01-01T00:00:00Z");
    var failure = new DataAccessResourceFailureException("replacement failed");
    var existing =
        new ExistingReservation(
            USER_ID,
            requestKey,
            PublicationInputJsonConverter.encode(input),
            10L,
            "2026-01-01 00:00:00+00",
            true,
            UUID.randomUUID());
    var replay =
        new PublicationReplay(
            20L, 10L, Instant.parse("2025-12-31T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));

    willAnswer(
            invocation -> {
              String sql = invocation.getArgument(0);
              if (sql.contains("from publication_idempotency")) {
                return rawStatement;
              }
              if (sql.contains("from games g join rooms r")) {
                return restoreStatement;
              }
              if (sql.startsWith("update publication_idempotency")) {
                return replacementStatement;
              }
              throw new AssertionError("Unexpected SQL");
            })
        .given(jdbc)
        .sql(anyString());
    given(rawStatement.param(anyString(), any())).willReturn(rawStatement);
    given(rawStatement.query(any(RowMapper.class))).willReturn(rawQuery);
    given(rawQuery.optional()).willReturn(Optional.of(existing));
    given(restoreStatement.param(anyString(), any())).willReturn(restoreStatement);
    given(restoreStatement.query(any(RowMapper.class))).willReturn(restoreQuery);
    given(restoreQuery.optional()).willReturn(Optional.of(replay));
    given(replacementStatement.param(anyString(), any())).willReturn(replacementStatement);
    willThrow(failure).given(replacementStatement).query(any(RowMapper.class));
    willReturn(Optional.empty()).given(records).tryClaim(USER_ID, requestKey, input);
    if (kind == PublicationKind.NK_CREATE) {
      given(clock.readCurrentTime()).willReturn(expiry);
    }

    assertThatThrownBy(
            () -> {
              if (kind == PublicationKind.NK_CREATE) {
                records.reserveNkCreate(USER_ID, requestKey, input);
              } else {
                var reservation = records.reserveNkKickAdd(USER_ID, requestKey, input);
                records.resolveNkKickAdd((ExistingReservation) reservation, input, expiry);
              }
            })
        .isSameAs(failure);

    then(records).should().tryClaim(USER_ID, requestKey, input);
    then(rawQuery).should().optional();
    then(restoreQuery).should().optional();
    if (kind == PublicationKind.NK_CREATE) {
      then(clock).should().readCurrentTime();
    } else {
      then(clock).shouldHaveNoInteractions();
    }
  }

  private static LockedReadFixture recordsWithLockedReads(Optional<ExistingReservation>... reads) {
    var jdbc = mock(JdbcClient.class);
    var statement = mock(StatementSpec.class);
    @SuppressWarnings("unchecked")
    MappedQuerySpec<ExistingReservation> query = mock(MappedQuerySpec.class);
    given(jdbc.sql(anyString())).willReturn(statement);
    given(statement.param(anyString(), any())).willReturn(statement);
    given(statement.query(any(RowMapper.class))).willReturn(query);
    given(query.optional())
        .willReturn(reads[0], List.of(reads).subList(1, reads.length).toArray(Optional[]::new));
    var clock = mock(DbTimeSource.class);
    return new LockedReadFixture(
        spy(new PublicationIdempotencyRepository(jdbc, clock)), statement, query, clock);
  }

  private static Stream<Arguments> failures() {
    return Stream.of(
        Arguments.of("runtime", new IllegalStateException("boom")),
        Arguments.of("data-access", new DataAccessResourceFailureException("sql")));
  }

  private static PublicationClaim claim() {
    return new PublicationClaim(USER_ID, KEY, INPUT, "1", UUID.randomUUID());
  }

  private static PublicationClaim createClaim() {
    return new PublicationClaim(USER_ID, CREATE_KEY, CREATE_INPUT, "1", UUID.randomUUID());
  }

  private static ExistingReservation existing() {
    return new ExistingReservation(
        USER_ID, KEY, "not-decoded", null, null, false, UUID.randomUUID());
  }

  private record LockedReadFixture(
      PublicationIdempotencyRepository records,
      StatementSpec statement,
      MappedQuerySpec<ExistingReservation> query,
      DbTimeSource clock) {}

  private static final long USER_ID = 1L;
  private static final PublicationRequestKey KEY = new PublicationRequestKey("race-key");
  private static final PublicationInput INPUT =
      new PublicationInput(PublicationKind.NK_KICK_ADD, 1L, null, 2L, List.of(1L, 2L, 3L, 4L), 1L);
  private static final PublicationRequestKey CREATE_KEY =
      new PublicationRequestKey("create-race-key");
  private static final PublicationInput CREATE_INPUT =
      new PublicationInput(PublicationKind.NK_CREATE, null, 1L, 2L, List.of(1L, 2L, 3L, 4L), 1L);
}

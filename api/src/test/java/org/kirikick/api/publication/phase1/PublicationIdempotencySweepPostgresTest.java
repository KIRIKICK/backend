package org.kirikick.api.publication.phase1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.domain.PublicationInput;
import org.kirikick.api.publication.domain.PublicationKind;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.repository.model.PublicationClaim;
import org.kirikick.api.publication.repository.model.PublicationSweepCandidate;
import org.kirikick.api.publication.service.PublicationIdempotencySweepService;
import org.kirikick.api.publication.service.exception.PublicationSweepTransactionAlreadyActiveException;
import org.kirikick.api.publication.service.model.PublicationSweepCommitted;
import org.kirikick.api.publication.service.model.PublicationSweepFailed;
import org.kirikick.api.publication.service.model.PublicationSweepStage;
import org.kirikick.api.publication.service.model.PublicationSweepStatus;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** PostgreSQL-only contract checks for the internal expiry sweeper. */
class PublicationIdempotencySweepPostgresTest {

  private static final PublicationPhase1Postgres POSTGRES = new PublicationPhase1Postgres();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.close();
  }

  @Test
  @DisplayName("U1: 실제 PostgreSQL 외부 트랜잭션에서는 전용 예외로 작업 전에 거절한다")
  void rejectsAmbientPostgresTransactionBeforeSweepWork() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      var fixture = fixture(db, PublicationKind.NK_CREATE);
      complete(tx, records, fixture, Instant.parse("2000-01-01T00:00:00Z"));
      var before = graph(db);
      PublicationIdempotencyRepository target = AopTestUtils.getUltimateTargetObject(records);
      var observedRecords = spy(target);
      var observedClock = spy(new DbTimeSource(db));
      var guarded =
          new PublicationIdempotencySweepService(
              observedRecords, observedClock, tx.getTransactionManager());

      tx.executeWithoutResult(status -> {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThatThrownBy(() -> guarded.sweep(1, 1, null))
            .isExactlyInstanceOf(PublicationSweepTransactionAlreadyActiveException.class)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("스위퍼는 활성 트랜잭션 안에서 실행할 수 없습니다.");
        assertThat(status.isRollbackOnly()).isFalse();
      });

      then(observedRecords).shouldHaveNoInteractions();
      then(observedClock).shouldHaveNoInteractions();
      assertThat(rowCount(db, fixture)).isOne();
      assertThat(graph(db)).isEqualTo(before);
      assertThat(sweeper.sweep(1, 1, null).committedDeleted()).isOne();
    });
  }

  @Test
  @DisplayName("S1: finite expired CREATE와 KICK_ADD만 저장된 expiry 기준으로 삭제한다")
  void deletesBothKindsWithoutUsingCurrentGrace() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      Fixture create = fixture(db, PublicationKind.NK_CREATE);
      Fixture add = fixture(db, PublicationKind.NK_KICK_ADD);
      complete(tx, records, create, Instant.parse("2000-01-01T00:00:00Z"));
      complete(tx, records, add, Instant.parse("2000-01-01T00:00:00Z"));
      var before = graph(db);

      var result = sweeper.sweep(10, 10, null);

      assertThat(result).isInstanceOf(PublicationSweepCommitted.class);
      var committed = (PublicationSweepCommitted) result;
      assertThat(committed.committedDeleted()).isEqualTo(2);
      assertThat(rowCount(db, create)).isZero();
      assertThat(rowCount(db, add)).isZero();
      assertThat(graph(db)).isEqualTo(before);
      assertThat(
              db.sql("select count(*) from games where id in (?, ?)")
                  .params(create.gameId(), add.gameId())
                  .query(Long.class)
                  .single())
          .isEqualTo(2);
    });
  }

  @Test
  @DisplayName("S2: 미완료와 무한 expiry는 후보가 아니며 보존한다")
  void preservesIncompleteAndInfiniteRecords() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      Fixture incomplete = fixture(db, PublicationKind.NK_CREATE);
      Fixture plusInfinity = fixture(db, PublicationKind.NK_CREATE);
      Fixture minusInfinity = fixture(db, PublicationKind.NK_CREATE);
      tx.executeWithoutResult(status ->
          records.reserveNkCreate(
              incomplete.userId(), incomplete.requestKey(), incomplete.input()));
      complete(tx, records, plusInfinity, Instant.parse("2000-01-01T00:00:00Z"));
      complete(tx, records, minusInfinity, Instant.parse("2000-01-01T00:00:00Z"));
      setExpiry(db, plusInfinity, "infinity");
      setExpiry(db, minusInfinity, "-infinity");

      var result = sweeper.sweep(10, 10, null);

      assertThat(result).isInstanceOf(PublicationSweepCommitted.class);
      var committed = (PublicationSweepCommitted) result;
      assertThat(committed.stats().selected()).isZero();
      assertThat(committed.committedDeleted()).isZero();
      assertThat(rowCount(db, incomplete)).isOne();
      assertThat(rowCount(db, plusInfinity)).isOne();
      assertThat(rowCount(db, minusInfinity)).isOne();
    });
  }

  @Test
  @DisplayName("S3: strict JSON 손상은 알려진 제외로 보존한다")
  void preservesUnreadableFiniteCandidate() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      Fixture fixture = fixture(db, PublicationKind.NK_CREATE);
      complete(tx, records, fixture, Instant.parse("2000-01-01T00:00:00Z"));
      db.sql(
              "update publication_idempotency set normalized_input = '{}'::jsonb where user_id = ? and request_key = ?")
          .params(fixture.userId(), fixture.requestKey().value())
          .update();

      var result = (PublicationSweepCommitted) sweeper.sweep(1, 1, null);

      assertThat(result.stats().selected()).isOne();
      assertThat(result.stats().unreadableOrInconsistent()).isOne();
      assertThat(result.committedDeleted()).isZero();
      assertThat(rowCount(db, fixture)).isOne();
    });
  }

  @Test
  @DisplayName("S4: 실제 DELETE 0은 성공 삭제로 집계하지 않고 record를 보존한다")
  void doesNotCountAnActuallySuppressedDelete() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      Fixture fixture = fixture(db, PublicationKind.NK_KICK_ADD);
      complete(tx, records, fixture, Instant.parse("2000-01-01T00:00:00Z"));
      db.sql(
              """
              create function suppress_publication_sweep_delete() returns trigger language plpgsql as
              $$ begin return null; end $$
              """)
          .update();
      db.sql(
              """
              create trigger suppress_publication_sweep_delete before delete on publication_idempotency
              for each row execute function suppress_publication_sweep_delete()
              """)
          .update();

      var result = (PublicationSweepCommitted) sweeper.sweep(1, 1, null);

      assertThat(result.stats().deleteNotApplied()).isOne();
      assertThat(result.committedDeleted()).isZero();
      assertThat(rowCount(db, fixture)).isOne();
    });
  }

  @Test
  @DisplayName("S5: 첫 잠정 삭제 뒤 SQL 작업 실패는 실제 트랜잭션 전체를 rollback한다")
  void rollsBackTheFirstDeleteWhenLaterWorkFails() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-work-rollback",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          DbTimeSource clock = context.getBean(DbTimeSource.class);
          PublicationIdempotencyRepository real =
              context.getBean(PublicationIdempotencyRepository.class);
          Fixture first = fixture(db, PublicationKind.NK_CREATE);
          Fixture second = fixture(db, PublicationKind.NK_KICK_ADD);
          complete(tx, real, first, Instant.parse("2000-01-01T00:00:00Z"));
          complete(tx, real, second, Instant.parse("2000-01-01T00:00:01Z"));
          PublicationIdempotencyRepository faulting =
              spy(new PublicationIdempotencyRepository(db, clock));
          AtomicBoolean afterFirstLock = new AtomicBoolean();
          AtomicReference<String> isolation = new AtomicReference<>();
          AtomicReference<String> xid = new AtomicReference<>();
          willAnswer(
                  invocation -> {
                    isolation.set(
                        db.sql("show transaction_isolation").query(String.class).single());
                    if (afterFirstLock.getAndSet(true)) {
                      assertThat(rowCount(db, first)).isZero();
                      xid.set(
                          db.sql("select pg_current_xact_id()::text").query(String.class).single());
                      db.sql("select 1 / 0").query(Integer.class).single();
                      throw new AssertionError("unreachable");
                    }
                    return invocation.callRealMethod();
                  })
              .given(faulting)
              .lockForSweep(any());
          var sweeper =
              new PublicationIdempotencySweepService(
                  faulting, clock, context.getBean(PlatformTransactionManager.class));

          var result = sweeper.sweep(2, 2, null);

          assertThat(result).isInstanceOf(PublicationSweepFailed.class);
          var failed = (PublicationSweepFailed) result;
          assertThat(failed.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
          assertThat(failed.stage()).isEqualTo(PublicationSweepStage.WORK);
          assertThat(failed.committedDeleted()).isZero();
          assertThat(isolation.get()).isEqualTo("read committed");
          assertThat(xid.get()).isNotBlank();
          assertThat(
                  db.sql("select pg_xact_status(cast(? as xid8))")
                      .param(xid.get())
                      .query(String.class)
                      .single())
              .isEqualTo("aborted");
          assertThat(rowCount(db, first)).isOne();
          assertThat(rowCount(db, second)).isOne();
          var retry =
              new PublicationIdempotencySweepService(
                  new PublicationIdempotencyRepository(db, clock),
                  clock,
                  context.getBean(PlatformTransactionManager.class));
          assertThat(((PublicationSweepCommitted) retry.sweep(2, 2, null)).committedDeleted())
              .isEqualTo(2);
        });
  }

  @Test
  @DisplayName("S5: 물리 commit 전 실패도 미확인으로 반환하며 독립 관측에서 rollback된다")
  void reportsPreCommitFailureAsUnconfirmedWhileTheRowRemains() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-pre-commit-failure",
        "8",
        (context, pool) -> {
          JdbcClient direct = JdbcClient.create(pool);
          TransactionTemplate directTx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          PublicationIdempotencyRepository directRecords =
              context.getBean(PublicationIdempotencyRepository.class);
          Fixture fixture = fixture(direct, PublicationKind.NK_KICK_ADD);
          complete(directTx, directRecords, fixture, Instant.parse("2000-01-01T00:00:00Z"));

          Fixture other = fixture(direct, PublicationKind.NK_CREATE);
          complete(directTx, directRecords, other, Instant.parse("2000-01-01T00:00:01Z"));
          AtomicReference<String> xid = new AtomicReference<>();
          AtomicBoolean abortOnce = new AtomicBoolean(true);
          AtomicInteger observedDeletes = new AtomicInteger();
          DataSource faulting =
              commitFailureBeforeDelegate(pool, xid, abortOnce, observedDeletes, fixture, other);
          JdbcClient faultJdbc = JdbcClient.create(faulting);
          DbTimeSource faultClock = new DbTimeSource(faultJdbc);
          var sweeper =
              new PublicationIdempotencySweepService(
                  new PublicationIdempotencyRepository(faultJdbc, faultClock),
                  faultClock,
                  new DataSourceTransactionManager(faulting));

          var result = (PublicationSweepFailed) sweeper.sweep(2, 2, null);

          assertThat(result.status()).isEqualTo(PublicationSweepStatus.COMMIT_UNCONFIRMED);
          assertThat(result.stage()).isEqualTo(PublicationSweepStage.COMMIT_OR_COMPLETION);
          assertThat(result.committedDeleted()).isZero();
          assertThat(observedDeletes).hasValue(2);
          assertThat(rowCount(direct, fixture)).isOne();
          assertThat(rowCount(direct, other)).isOne();
          assertThat(xid.get()).isNotBlank();
          assertThat(
                  direct
                      .sql("select pg_xact_status(cast(? as xid8))")
                      .param(xid.get())
                      .query(String.class)
                      .single())
              .isEqualTo("aborted");
          var retry = (PublicationSweepCommitted) sweeper.sweep(2, 2, null);
          assertThat(retry.committedDeleted()).isEqualTo(2);
          assertThat(rowCount(direct, fixture)).isZero();
          assertThat(rowCount(direct, other)).isZero();
        });
  }

  @Test
  @DisplayName("S5: 실제 commit 응답 유실은 삭제 성공이 아닌 미확인으로만 반환한다")
  void reportsCommitReplyLossWithoutClaimingACommittedDelete() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-commit-reply-loss",
        "8",
        (context, pool) -> {
          JdbcClient direct = JdbcClient.create(pool);
          TransactionTemplate directTx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          PublicationIdempotencyRepository directRecords =
              context.getBean(PublicationIdempotencyRepository.class);
          Fixture fixture = fixture(direct, PublicationKind.NK_CREATE);
          complete(directTx, directRecords, fixture, Instant.parse("2000-01-01T00:00:00Z"));

          AtomicBoolean loseReply = new AtomicBoolean(true);
          AtomicReference<String> xid = new AtomicReference<>();
          DataSource faulting = commitReplyLoss(pool, loseReply, xid);
          JdbcClient faultJdbc = JdbcClient.create(faulting);
          DbTimeSource faultClock = new DbTimeSource(faultJdbc);
          PublicationIdempotencyRepository faultRecords =
              new PublicationIdempotencyRepository(faultJdbc, faultClock);
          var sweeper =
              new PublicationIdempotencySweepService(
                  faultRecords, faultClock, new DataSourceTransactionManager(faulting));

          var result = sweeper.sweep(1, 1, null);

          assertThat(result).isInstanceOf(PublicationSweepFailed.class);
          var failed = (PublicationSweepFailed) result;
          assertThat(failed.status()).isEqualTo(PublicationSweepStatus.COMMIT_UNCONFIRMED);
          assertThat(failed.stage()).isEqualTo(PublicationSweepStage.COMMIT_OR_COMPLETION);
          assertThat(failed.committedDeleted()).isZero();
          assertThat(rowCount(direct, fixture)).isZero();
          assertThat(xid.get()).isNotBlank();
          assertThat(
                  direct
                      .sql("select pg_xact_status(cast(? as xid8))")
                      .param(xid.get())
                      .query(String.class)
                      .single())
              .isEqualTo("committed");
          assertThat(((PublicationSweepCommitted) sweeper.sweep(1, 1, null)).committedDeleted())
              .isZero();
        });
  }

  @Test
  @DisplayName("S4: 실제 SKIP LOCKED 행은 다음 null-start 순회에서 잠금 해제 뒤 재방문한다")
  void revisitsAnActuallyLockedRowInTheNextCycle() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-skip-locked",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          PublicationIdempotencyRepository records =
              context.getBean(PublicationIdempotencyRepository.class);
          PublicationIdempotencySweepService sweeper =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          Fixture locked = fixture(db, PublicationKind.NK_CREATE);
          Fixture available = fixture(db, PublicationKind.NK_KICK_ADD);
          complete(tx, records, locked, Instant.parse("2000-01-01T00:00:00Z"));
          complete(tx, records, available, Instant.parse("2000-01-01T00:00:01Z"));

          try (Connection holder = lock(pool, locked)) {
            var first = (PublicationSweepCommitted) sweeper.sweep(2, 2, null);
            assertThat(first.stats().unacquiredOrMissing()).isOne();
            assertThat(first.committedDeleted()).isOne();
            assertThat(rowCount(db, locked)).isOne();
            assertThat(rowCount(db, available)).isZero();
          } catch (SQLException failure) {
            throw new IllegalStateException(failure);
          }
          var second = (PublicationSweepCommitted) sweeper.sweep(2, 2, null);
          assertThat(second.committedDeleted()).isOne();
          assertThat(rowCount(db, locked)).isZero();
        });
  }

  @Test
  @DisplayName("S3: delete cap은 미시도 후보를 cursor 너머로 넘기지 않는다")
  void continuesFromLastAttemptedCandidateOnly() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      Fixture first = fixture(db, PublicationKind.NK_CREATE);
      Fixture second = fixture(db, PublicationKind.NK_CREATE);
      Fixture third = fixture(db, PublicationKind.NK_KICK_ADD);
      complete(tx, records, first, Instant.parse("2000-01-01T00:00:00Z"));
      complete(tx, records, second, Instant.parse("2000-01-01T00:00:00Z"));
      complete(tx, records, third, Instant.parse("2000-01-01T00:00:02Z"));

      var one = (PublicationSweepCommitted) sweeper.sweep(3, 1, null);
      assertThat(one.committedDeleted()).isOne();
      assertThat(one.nextCursor()).isNotNull();
      var cursor = one.nextCursor();
      assertThat(cursor.recordExpiresAt()).isEqualTo(Instant.parse("2000-01-01T00:00:00Z"));
      assertThat(cursor.userId()).isEqualTo(first.userId());
      assertThat(cursor.requestKey()).isEqualTo(first.requestKey());
      assertThat(rowCount(db, first)).isZero();
      var remaining =
          tx.execute(status ->
              records.findSweepCandidates(
                  cursor.scanCutoff(),
                  cursor.recordExpiresAt(),
                  cursor.userId(),
                  cursor.requestKey(),
                  3));
      assertThat(remaining)
          .extracting(PublicationSweepCandidate::requestKey)
          .containsExactly(second.requestKey(), third.requestKey());
      assertThat(rowCount(db, second)).isOne();
      assertThat(rowCount(db, third)).isOne();

      var two = (PublicationSweepCommitted) sweeper.sweep(3, 2, one.nextCursor());
      assertThat(two.committedDeleted()).isEqualTo(2);
      assertThat(rowCount(db, first) + rowCount(db, second) + rowCount(db, third)).isZero();
    });
  }

  @Test
  @DisplayName("S6: 가능한 graph 무결성 손상은 제외하고 원 record를 보존한다")
  void preservesFiniteRecordsWithGraphIntegrityDamage() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      List<Fixture> damaged = new ArrayList<>();
      for (int index = 0; index < 5; index++) {
        Fixture fixture = fixture(db, PublicationKind.NK_CREATE);
        complete(tx, records, fixture, Instant.parse("2000-01-01T00:00:00Z"));
        damaged.add(fixture);
      }
      db.sql("delete from choices where game_id = ? and position = 3")
          .param(damaged.get(0).gameId())
          .update();
      long otherUser =
          id(
              db,
              "insert into users(uuid, display_name, status, created_at, updated_at) values (?, 'other', 'ACTIVE', now(), now()) returning id",
              UUID.randomUUID());
      db.sql(
              "update rooms set host_user_id = ? where id = (select room_id from games where id = ?)")
          .params(otherUser, damaged.get(1).gameId())
          .update();
      long otherReward =
          id(
              db,
              "insert into reward_presets(title, description) values ('other', 'other') returning id");
      db.sql(
              "update rooms set selected_reward_preset_id = ? where id = (select room_id from games where id = ?)")
          .params(otherReward, damaged.get(2).gameId())
          .update();
      long otherQuestion =
          id(db, "insert into question_presets(question_text) values ('other') returning id");
      db.sql("update games set question_preset_id = ? where id = ?")
          .params(otherQuestion, damaged.get(3).gameId())
          .update();
      db.sql(
              "update rooms set closes_at = opened_at + interval '23 hours' where id = (select room_id from games where id = ?)")
          .param(damaged.get(4).gameId())
          .update();

      var result = (PublicationSweepCommitted) sweeper.sweep(5, 5, null);

      assertThat(result.stats().unreadableOrInconsistent()).isEqualTo(5);
      assertThat(result.committedDeleted()).isZero();
      for (Fixture fixture : damaged) {
        assertThat(rowCount(db, fixture)).isOne();
      }
    });
  }

  @Test
  @DisplayName("S6: 밀집한 알려진 제외 뒤 유효 tail은 같은 bounded batch에서 진행한다")
  void reachesAValidTailAfterDenseExclusions() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      for (int index = 0; index < 4; index++) {
        Fixture bad = fixture(db, PublicationKind.NK_CREATE);
        complete(tx, records, bad, Instant.parse("2000-01-01T00:00:0" + index + "Z"));
        db.sql(
                "update publication_idempotency set normalized_input = '{}'::jsonb where user_id = ? and request_key = ?")
            .params(bad.userId(), bad.requestKey().value())
            .update();
      }
      Fixture tail = fixture(db, PublicationKind.NK_KICK_ADD);
      complete(tx, records, tail, Instant.parse("2000-01-01T00:00:09Z"));

      var result = (PublicationSweepCommitted) sweeper.sweep(5, 1, null);

      assertThat(result.stats().selected()).isEqualTo(5);
      assertThat(result.stats().unreadableOrInconsistent()).isEqualTo(4);
      assertThat(result.committedDeleted()).isOne();
      assertThat(rowCount(db, tail)).isZero();
    });
  }

  @Test
  @DisplayName("S6: 혼합 cycle은 제외를 지나 두 kind를 지우고 해제 lock을 다음 null-start에서 처리한다")
  void completesTheApprovedMixedCycleWithoutSkippingPrefetchedRows() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-mixed-cycle",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          DbTimeSource clock = context.getBean(DbTimeSource.class);
          PublicationIdempotencyRepository seed =
              context.getBean(PublicationIdempotencyRepository.class);
          Fixture malformed = fixture(db, PublicationKind.NK_CREATE);
          Fixture locked = fixture(db, PublicationKind.NK_CREATE);
          Fixture stale = fixture(db, PublicationKind.NK_KICK_ADD);
          Fixture create = fixture(db, PublicationKind.NK_CREATE);
          Fixture add = fixture(db, PublicationKind.NK_KICK_ADD);
          Fixture future = fixture(db, PublicationKind.NK_CREATE);
          Fixture incomplete = fixture(db, PublicationKind.NK_CREATE);
          Fixture infinity = fixture(db, PublicationKind.NK_KICK_ADD);
          tx.executeWithoutResult(ignored ->
              seed.reserveNkCreate(
                  incomplete.userId(), incomplete.requestKey(), incomplete.input()));
          complete(tx, seed, infinity, Instant.parse("2000-01-01T00:00:00Z"));
          setExpiry(db, infinity, "infinity");
          complete(tx, seed, malformed, Instant.parse("2000-01-01T00:00:00Z"));
          complete(tx, seed, locked, Instant.parse("2000-01-01T00:00:01Z"));
          complete(tx, seed, stale, Instant.parse("2000-01-01T00:00:02Z"));
          complete(tx, seed, create, Instant.parse("2000-01-01T00:00:03Z"));
          complete(tx, seed, add, Instant.parse("2000-01-01T00:00:04Z"));
          complete(tx, seed, future, Instant.parse("2999-01-01T00:00:00Z"));
          db.sql(
                  "update publication_idempotency set normalized_input = '{}'::jsonb where user_id = ? and request_key = ?")
              .params(malformed.userId(), malformed.requestKey().value())
              .update();
          PublicationIdempotencyRepository records =
              spy(new PublicationIdempotencyRepository(db, clock));
          AtomicBoolean staleOnce = new AtomicBoolean();
          willAnswer(
                  invocation -> {
                    Object candidates = invocation.callRealMethod();
                    if (staleOnce.compareAndSet(false, true)) {
                      db.sql(
                              "update publication_idempotency set claim_id = gen_random_uuid(), record_expires_at = '2999-01-01T00:00:00Z' where user_id = ? and request_key = ?")
                          .params(stale.userId(), stale.requestKey().value())
                          .update();
                    }
                    return candidates;
                  })
              .given(records)
              .findSweepCandidates(any(), any(), anyLong(), any(), anyInt());
          var sweeper =
              new PublicationIdempotencySweepService(
                  records, clock, context.getBean(PlatformTransactionManager.class));
          var graphBefore = graph(db);
          PublicationSweepCommitted first;
          try (Connection holder = lock(pool, locked)) {
            first = (PublicationSweepCommitted) sweeper.sweep(5, 1, null);
          } catch (SQLException failure) {
            throw new IllegalStateException(failure);
          }
          assertThat(first.stats().unreadableOrInconsistent()).isOne();
          assertThat(first.stats().unacquiredOrMissing()).isOne();
          assertThat(first.stats().staleGeneration()).isOne();
          assertThat(first.committedDeleted()).isOne();
          assertThat(first.nextCursor()).isNotNull();
          var second = (PublicationSweepCommitted) sweeper.sweep(5, 1, first.nextCursor());
          assertThat(second.committedDeleted()).isOne();
          assertThat(second.nextCursor()).isNull();
          assertThat(rowCount(db, create)).isZero();
          assertThat(rowCount(db, add)).isZero();
          var third = (PublicationSweepCommitted) sweeper.sweep(5, 1, null);
          assertThat(third.committedDeleted()).isOne();
          assertThat(rowCount(db, locked)).isZero();
          var repeated = (PublicationSweepCommitted) sweeper.sweep(5, 1, null);
          assertThat(repeated.committedDeleted()).isZero();
          assertThat(rowCount(db, malformed)).isOne();
          assertThat(rowCount(db, stale)).isOne();
          assertThat(rowCount(db, future)).isOne();
          assertThat(rowCount(db, incomplete)).isOne();
          assertThat(rowCount(db, infinity)).isOne();
          assertThat(
                  db.sql("select count(*) from games where id in (?, ?, ?, ?, ?, ?, ?, ?)")
                      .params(
                          malformed.gameId(),
                          locked.gameId(),
                          stale.gameId(),
                          create.gameId(),
                          add.gameId(),
                          future.gameId(),
                          incomplete.gameId(),
                          infinity.gameId())
                      .query(Long.class)
                      .single())
              .isEqualTo(8);
          assertThat(graph(db)).isEqualTo(graphBefore);
        });
  }

  @Test
  @DisplayName("S7: A가 실제 lock을 보유한 동안 B는 같은 후보를 skip하고 중복 성공 집계하지 않는다")
  void twoSweepersOverlapAtTheActualRowLock() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-two-workers",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          DbTimeSource clock = context.getBean(DbTimeSource.class);
          Fixture fixture = fixture(db, PublicationKind.NK_CREATE);
          complete(
              tx,
              context.getBean(PublicationIdempotencyRepository.class),
              fixture,
              Instant.parse("2000-01-01T00:00:00Z"));
          PublicationIdempotencyRepository aRecords =
              spy(new PublicationIdempotencyRepository(db, clock));
          PublicationIdempotencyRepository bRecords =
              new PublicationIdempotencyRepository(db, clock);
          AtomicInteger aPid = new AtomicInteger();
          AtomicReference<String> aXid = new AtomicReference<>();
          CountDownLatch locked = new CountDownLatch(1);
          CountDownLatch releaseA = new CountDownLatch(1);
          willAnswer(
                  invocation -> {
                    db.sql("select pg_backend_pid(), pg_current_xact_id()::text")
                        .query((row, rowNum) -> {
                          aPid.set(row.getInt(1));
                          aXid.set(row.getString(2));
                          return true;
                        })
                        .single();
                    Object value = invocation.callRealMethod();
                    locked.countDown();
                    try {
                      if (!releaseA.await(20, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test-only A lock release timeout");
                      }
                    } catch (InterruptedException failure) {
                      Thread.currentThread().interrupt();
                      throw new IllegalStateException(failure);
                    }
                    return value;
                  })
              .given(aRecords)
              .lockForSweep(any());
          var a =
              new PublicationIdempotencySweepService(
                  aRecords, clock, context.getBean(PlatformTransactionManager.class));
          var b =
              new PublicationIdempotencySweepService(
                  bRecords, clock, context.getBean(PlatformTransactionManager.class));
          try (ExecutorService aExecutor = Executors.newSingleThreadExecutor()) {
            var aFuture = aExecutor.submit(() -> (PublicationSweepCommitted) a.sweep(1, 1, null));
            Throwable bFailure = null;
            try {
              assertThat(locked.await(20, TimeUnit.SECONDS)).isTrue();
              var bResult = (PublicationSweepCommitted) b.sweep(1, 1, null);
              assertThat(bResult.stats().selected()).isOne();
              assertThat(bResult.stats().unacquiredOrMissing()).isOne();
              assertThat(bResult.committedDeleted()).isZero();
            } catch (InterruptedException failure) {
              Thread.currentThread().interrupt();
              var interrupted = new IllegalStateException(failure);
              bFailure = interrupted;
              throw interrupted;
            } catch (RuntimeException | Error failure) {
              bFailure = failure;
              throw failure;
            } finally {
              releaseA.countDown();
              try {
                assertThat(aFuture.get(20, TimeUnit.SECONDS).committedDeleted()).isOne();
              } catch (Exception | Error failure) {
                if (failure instanceof TimeoutException
                    || failure instanceof InterruptedException) {
                  aFuture.cancel(true);
                  try {
                    db.sql(
                            """
                            select pg_terminate_backend(pid) from pg_stat_activity
                            where pid = :pid and backend_xid::text = :xid
                            """)
                        .param("pid", aPid.get())
                        .param("xid", aXid.get())
                        .query(Boolean.class)
                        .optional();
                  } catch (RuntimeException | Error cancellationFailure) {
                    failure.addSuppressed(cancellationFailure);
                  }
                }
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                if (bFailure != null) {
                  bFailure.addSuppressed(failure);
                } else {
                  throw new AssertionError("A sweep did not finish successfully", failure);
                }
              }
            }
          }
          assertThat(rowCount(db, fixture)).isZero();
          assertThat(((PublicationSweepCommitted) b.sweep(1, 1, null)).committedDeleted()).isZero();
        });
  }

  @Test
  @DisplayName("S8: representative candidate plan은 V8 finite index를 사용하고 isolated 재생성 비용을 기록한다")
  void observesCandidatePlanAndIsolatedIndexBuildCost() throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep-plan",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          Fixture fixture = fixture(db, PublicationKind.NK_CREATE);
          db.sql(
                  "insert into publication_idempotency(user_id, request_key, normalized_input) select :userId, 'incomplete-' || value, '{}'::jsonb from generate_series(1, 20000) value")
              .param("userId", fixture.userId())
              .update();
          long expired =
              db.sql(
                      """
                      with questions as (
                        insert into question_presets(question_text)
                        select 'plan-' || value from generate_series(1, 20000) value returning id
                      ), games_for_plan as (
                        insert into games(room_id, question_preset_id, question_text_snapshot, created_at)
                        select :roomId, id, 'plan', now() from questions returning id
                      ), records_for_plan as (
                        insert into publication_idempotency(user_id, request_key, normalized_input, game_id, record_expires_at)
                        select :userId, 'expired-' || id, '{}'::jsonb, id, now() - interval '1 day'
                        from games_for_plan returning game_id
                      )
                      select count(*) from records_for_plan
                      """)
                  .param("userId", fixture.userId())
                  .param(
                      "roomId",
                      db.sql("select room_id from games where id = ?")
                          .param(fixture.gameId())
                          .query(Long.class)
                          .single())
                  .query(Long.class)
                  .single();
          assertThat(expired).isEqualTo(20_000);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          PublicationIdempotencyRepository records =
              context.getBean(PublicationIdempotencyRepository.class);
          DbTimeSource clock = context.getBean(DbTimeSource.class);
          Fixture locked = fixture(db, PublicationKind.NK_CREATE);
          Fixture available = fixture(db, PublicationKind.NK_KICK_ADD);
          Fixture future = fixture(db, PublicationKind.NK_CREATE);
          complete(tx, records, locked, Instant.parse("2000-01-01T00:00:00Z"));
          complete(tx, records, available, Instant.parse("2000-01-01T00:00:01Z"));
          complete(tx, records, future, Instant.parse("2999-01-01T00:00:00Z"));
          var sweeper =
              new PublicationIdempotencySweepService(
                  records, clock, context.getBean(PlatformTransactionManager.class));
          try (Connection holder = lock(pool, locked)) {
            var batch = (PublicationSweepCommitted) sweeper.sweep(100, 1, null);
            assertThat(batch.stats().selected()).isBetween(2, 100);
            assertThat(batch.stats().inspected()).isLessThanOrEqualTo(batch.stats().selected());
            assertThat(batch.stats().unacquiredOrMissing()).isOne();
            assertThat(batch.committedDeleted()).isOne();
            assertThat(batch.nextCursor()).isNotNull();
          } catch (SQLException failure) {
            throw new IllegalStateException(failure);
          }
          assertThat(rowCount(db, locked)).isOne();
          assertThat(rowCount(db, available)).isZero();
          assertThat(rowCount(db, future)).isOne();
          assertThat(
                  db.sql(
                          "select count(*) from publication_idempotency where request_key like 'incomplete-%'")
                      .query(Long.class)
                      .single())
              .isEqualTo(20_000);
          assertThat(
                  db.sql(
                          "select count(*) from publication_idempotency where request_key like 'expired-%'")
                      .query(Long.class)
                      .single())
              .isEqualTo(20_000);
          db.sql("analyze publication_idempotency").update();
          Instant cutoff = Instant.now();
          Instant afterExpiry = Instant.parse("1970-01-01T00:00:00Z");
          JdbcClient planDb = spy(db);
          new PublicationIdempotencyRepository(planDb, clock)
              .findSweepCandidates(cutoff, afterExpiry, 0L, locked.requestKey(), 100);
          var candidateSql = ArgumentCaptor.forClass(String.class);
          then(planDb).should().sql(candidateSql.capture());
          String plan =
              db.sql("explain (analyze, buffers, format json) " + candidateSql.getValue())
                  .param("cutoff", cutoff.atOffset(ZoneOffset.UTC))
                  .param("afterExpiry", afterExpiry.atOffset(ZoneOffset.UTC))
                  .param("afterUserId", 0L)
                  .param("afterKey", locked.requestKey().value())
                  .param("limit", 100)
                  .query(String.class)
                  .single();
          assertThat(plan).contains("idx_publication_idempotency_expired_complete_finite");
          assertThat(plan).contains("Actual Rows", "Shared");
          long bytes =
              db.sql(
                      "select pg_relation_size('idx_publication_idempotency_expired_complete_finite'::regclass)")
                  .query(Long.class)
                  .single();
          db.sql("drop index idx_publication_idempotency_expired_complete_finite").update();
          long started = System.nanoTime();
          db.sql(
                  """
                  create index idx_publication_idempotency_expired_complete_finite
                  on publication_idempotency (record_expires_at, user_id, request_key)
                  where game_id is not null and record_expires_at is not null and isfinite(record_expires_at)
                  """)
              .update();
          long elapsedNanos = System.nanoTime() - started;
          long rebuiltBytes =
              db.sql(
                      "select pg_relation_size('idx_publication_idempotency_expired_complete_finite'::regclass)")
                  .query(Long.class)
                  .single();
          assertThat(bytes).isPositive();
          assertThat(rebuiltBytes).isPositive();
          System.out.printf(
              "S8 plan=%s indexBytes=%d rebuiltBytes=%d rebuildNanos=%d%n",
              plan, bytes, rebuiltBytes, elapsedNanos);
        });
  }

  @ParameterizedTest(name = "{0}: expiry 대비 {1}µs, deleted={2}")
  @CsvSource({
    "NK_CREATE,-1,0",
    "NK_CREATE,0,1",
    "NK_CREATE,1,1",
    "NK_KICK_ADD,-1,0",
    "NK_KICK_ADD,0,1",
    "NK_KICK_ADD,1,1"
  })
  @DisplayName("P1: DB 시간 seam의 microsecond 미만·동일·초과 경계를 두 kind에 적용한다")
  void appliesMicrosecondExpiryBoundary(PublicationKind kind, long offset, int deleted)
      throws SQLException {
    inSchema((tx, db, records, ignored) -> {
      var f = fixture(db, kind);
      Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
      complete(tx, records, f, expiry);
      var reads = new AtomicInteger();
      var clock =
          fixedDbClock(db, reads, expiry.plusNanos(offset * 1000), expiry.plusNanos(offset * 1000));
      var sweep =
          new PublicationIdempotencySweepService(records, clock, tx.getTransactionManager());
      var result = (PublicationSweepCommitted) sweep.sweep(2, 1, null);
      assertThat(result.stats().selected()).isEqualTo(deleted);
      assertThat(result.committedDeleted()).isEqualTo(deleted);
      assertThat(rowCount(db, f)).isEqualTo(1 - deleted);
      assertThat(reads.get()).isEqualTo(1 + deleted);
    });
  }

  @Test
  @DisplayName("P1: 검증 뒤 별도 DB 시각이 expiry 미만이면 보존하고 다음 null 순회에서 재방문한다")
  void preservesWhenDbTimeMovesBeforeStoredExpiry() throws SQLException {
    inSchema((tx, db, records, ignored) -> {
      var f = fixture(db, PublicationKind.NK_CREATE);
      Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
      complete(tx, records, f, expiry);
      var reads = new AtomicInteger();
      var clock = fixedDbClock(db, reads, expiry, expiry.minusNanos(1000), expiry, expiry);
      var sweep =
          new PublicationIdempotencySweepService(records, clock, tx.getTransactionManager());
      var first = (PublicationSweepCommitted) sweep.sweep(2, 1, null);
      assertThat(first.stats().notExpiredAfterLock()).isOne();
      assertThat(first.committedDeleted()).isZero();
      assertThat(first.nextCursor()).isNull();
      assertThat(rowCount(db, f)).isOne();
      assertThat(sweep.sweep(2, 1, null).committedDeleted()).isOne();
      assertThat(reads.get()).isEqualTo(4);
    });
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("P3: 비활성 회원·CLOSED 방·변경된 snapshot에도 기존 복구 검증 이상의 정책을 추가하지 않는다")
  void doesNotApplyCurrentIntakeOrCallerPolicy(PublicationKind kind) throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      var f = fixture(db, kind);
      complete(tx, records, f, Instant.parse("2000-01-01T00:00:00Z"));
      db.sql("update users set status = 'SUSPENDED' where id = ?").param(f.userId()).update();
      db.sql("update games set question_text_snapshot = 'changed' where id = ?")
          .param(f.gameId())
          .update();
      db.sql("update choices set text_snapshot = 'changed' where game_id = ?")
          .param(f.gameId())
          .update();
      var before = graph(db);
      assertThat(sweeper.sweep(2, 1, null).committedDeleted()).isOne();
      assertThat(graph(db)).isEqualTo(before);
    });
  }

  @Test
  @DisplayName("P2: 비유한 Room 시간과 ADD의 다른 Room 입력은 실제 FK를 유지한 손상으로 보존한다")
  void preservesNonfiniteRoomWindowAndMismatchedAddRoom() throws SQLException {
    inSchema((tx, db, records, sweeper) -> {
      var nonfinite = fixture(db, PublicationKind.NK_CREATE);
      var add = fixture(db, PublicationKind.NK_KICK_ADD);
      var other = fixture(db, PublicationKind.NK_KICK_ADD);
      complete(tx, records, nonfinite, Instant.parse("2000-01-01T00:00:00Z"));
      complete(tx, records, add, Instant.parse("2000-01-01T00:00:00Z"));
      db.sql("update rooms set opened_at = '-infinity' where id = ?")
          .param(nonfinite.roomId())
          .update();
      db.sql("update rooms set host_user_id = ? where id = ?")
          .params(add.userId(), other.roomId())
          .update();
      db.sql("update games set room_id = ? where id = ?")
          .params(other.roomId(), add.gameId())
          .update();
      var result = (PublicationSweepCommitted) sweeper.sweep(3, 2, null);
      assertThat(result.stats().unreadableOrInconsistent()).isEqualTo(2);
      assertThat(result.committedDeleted()).isZero();
      assertThat(rowCount(db, nonfinite)).isOne();
      assertThat(rowCount(db, add)).isOne();
    });
  }

  private static DbTimeSource fixedDbClock(JdbcClient db, AtomicInteger reads, Instant... times) {
    return new DbTimeSource(db) {
      @Override
      public Instant readCurrentTime() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
        assertThat(db.sql("show transaction_isolation").query(String.class).single())
            .isEqualTo("read committed");
        int position = reads.getAndIncrement();
        assertThat(position).isLessThan(times.length);
        return db.sql("select cast(? as timestamptz)")
            .param(times[position].atOffset(ZoneOffset.UTC))
            .query(OffsetDateTime.class)
            .single()
            .toInstant();
      }
    };
  }

  private static List<List<String>> graph(JdbcClient db) {
    return List.of("rooms", "games", "choices").stream()
        .map(table ->
            db.sql("select to_jsonb(t)::text from " + table + " t order by id")
                .query(String.class)
                .list())
        .toList();
  }

  private static void inSchema(Scenario scenario) throws SQLException {
    POSTGRES.inMigratedSchema(
        "sweep",
        "8",
        (context, pool) -> {
          JdbcClient db = JdbcClient.create(pool);
          TransactionTemplate tx =
              new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
          PublicationIdempotencyRepository records =
              context.getBean(PublicationIdempotencyRepository.class);
          PublicationIdempotencySweepService sweeper =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          scenario.run(tx, db, records, sweeper);
        });
  }

  private static PublicationSweepCommitted awaitThenSweep(
      CountDownLatch start, PublicationIdempotencySweepService sweeper) {
    try {
      if (!start.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("test-only sweeper start timeout");
      }
      return (PublicationSweepCommitted) sweeper.sweep(1, 1, null);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }

  private static void complete(
      TransactionTemplate tx,
      PublicationIdempotencyRepository records,
      Fixture fixture,
      Instant expiry) {
    tx.executeWithoutResult(ignored -> {
      PublicationClaim claim =
          (PublicationClaim)
              (fixture.input().kind() == PublicationKind.NK_CREATE
                  ? records.reserveNkCreate(fixture.userId(), fixture.requestKey(), fixture.input())
                  : records.reserveNkKickAdd(
                      fixture.userId(), fixture.requestKey(), fixture.input()));
      records.completeClaim(claim, fixture.gameId(), expiry);
    });
  }

  private static Fixture fixture(JdbcClient db, PublicationKind kind) {
    long userId =
        id(
            db,
            "insert into users(uuid, display_name, status, created_at, updated_at) values (?, 'sweep', 'ACTIVE', now(), now()) returning id",
            UUID.randomUUID());
    long rewardId =
        id(
            db,
            "insert into reward_presets(title, description) values ('sweep', 'fixture') returning id");
    long questionId =
        id(db, "insert into question_presets(question_text) values ('sweep') returning id");
    List<Long> presetChoices = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      presetChoices.add(
          id(
              db,
              "insert into question_preset_choices(question_preset_id, choice_text) values (?, ?) returning id",
              questionId,
              "choice-" + i));
    }
    long roomId =
        id(
            db,
            """
            insert into rooms(host_user_id, selected_reward_preset_id, status, created_at, opened_at, closes_at)
            values (?, ?, 'CLOSED', now(), now() - interval '24 hours', now()) returning id
            """,
            userId,
            rewardId);
    long gameId =
        id(
            db,
            "insert into games(room_id, question_preset_id, question_text_snapshot, created_at) values (?, ?, 'sweep', now()) returning id",
            roomId,
            questionId);
    long correctChoice = 0;
    for (int i = 0; i < 4; i++) {
      long choice =
          id(
              db,
              "insert into choices(game_id, position, text_snapshot) values (?, ?, ?) returning id",
              gameId,
              i,
              "choice-" + i);
      if (i == 0) {
        correctChoice = choice;
      }
    }
    db.sql("update games set correct_choice_id = ? where id = ?")
        .params(correctChoice, gameId)
        .update();
    PublicationInput input =
        kind == PublicationKind.NK_CREATE
            ? new PublicationInput(
                kind, null, rewardId, questionId, presetChoices, presetChoices.getFirst())
            : new PublicationInput(
                kind, roomId, null, questionId, presetChoices, presetChoices.getFirst());
    return new Fixture(
        userId, roomId, gameId, input, new PublicationRequestKey(UUID.randomUUID().toString()));
  }

  private static DataSource commitFailureBeforeDelegate(
      DataSource delegate,
      AtomicReference<String> xid,
      AtomicBoolean abortOnce,
      AtomicInteger observedDeletes,
      Fixture... affected) {
    return (DataSource)
        Proxy.newProxyInstance(
            DataSource.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              try {
                Object value = method.invoke(delegate, args);
                if (!method.getName().equals("getConnection")) {
                  return value;
                }
                Connection connection = (Connection) value;
                return Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (connectionProxy, connectionMethod, connectionArgs) -> {
                      if (connectionMethod.getName().equals("commit")
                          && abortOnce.compareAndSet(true, false)) {
                        xid.set(currentXid(connection));
                        try (var statement =
                            connection.prepareStatement(
                                "select count(*) from publication_idempotency where user_id = ? and request_key = ?")) {
                          for (Fixture fixture : affected) {
                            statement.setLong(1, fixture.userId());
                            statement.setString(2, fixture.requestKey().value());
                            try (var rows = statement.executeQuery()) {
                              assertThat(rows.next()).isTrue();
                              assertThat(rows.getLong(1)).isZero();
                              observedDeletes.incrementAndGet();
                            }
                          }
                        }
                        connection.rollback();
                        throw new SQLException("test-only controlled pre-commit abort");
                      }
                      try {
                        return connectionMethod.invoke(connection, connectionArgs);
                      } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                      }
                    });
              } catch (InvocationTargetException failure) {
                throw failure.getCause();
              }
            });
  }

  private static DataSource commitReplyLoss(
      DataSource delegate, AtomicBoolean loseReply, AtomicReference<String> xid) {
    return (DataSource)
        Proxy.newProxyInstance(
            DataSource.class.getClassLoader(),
            new Class<?>[] {DataSource.class},
            (proxy, method, args) -> {
              try {
                Object value = method.invoke(delegate, args);
                if (!method.getName().equals("getConnection")) {
                  return value;
                }
                Connection connection = (Connection) value;
                return Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class},
                    (connectionProxy, connectionMethod, connectionArgs) -> {
                      try {
                        if (connectionMethod.getName().equals("commit")
                            && loseReply.compareAndSet(true, false)) {
                          xid.set(currentXid(connection));
                          connectionMethod.invoke(connection, connectionArgs);
                          throw new SQLException("test-only commit reply loss");
                        }
                        Object result = connectionMethod.invoke(connection, connectionArgs);
                        return result;
                      } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                      }
                    });
              } catch (InvocationTargetException failure) {
                throw failure.getCause();
              }
            });
  }

  private static String currentXid(Connection connection) {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("select pg_current_xact_id()::text")) {
      result.next();
      return result.getString(1);
    } catch (SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"setup", "query", "missing"})
  @DisplayName("잠금 설정·조회·단언 실패는 연결을 닫고 종료 오류보다 최초 실패를 보존한다")
  void closesUntransferredLockConnectionWithoutMaskingFailure(String failurePoint)
      throws SQLException {
    HikariDataSource pool = mock(HikariDataSource.class);
    Connection connection = mock(Connection.class);
    PreparedStatement statement = mock(PreparedStatement.class);
    ResultSet result = mock(ResultSet.class);
    Fixture fixture = new Fixture(1, 2, 3, null, new PublicationRequestKey("lock-owner"));
    SQLException sqlFailure = new SQLException("test-only lock failure");
    SQLException closeFailure = new SQLException("test-only close failure");
    given(pool.getConnection()).willReturn(connection);
    given(connection.prepareStatement(any(String.class))).willReturn(statement);
    given(statement.executeQuery()).willReturn(result);
    willThrow(closeFailure).given(connection).close();
    if (failurePoint.equals("setup")) {
      willThrow(sqlFailure).given(connection).setAutoCommit(false);
    } else if (failurePoint.equals("query")) {
      given(statement.executeQuery()).willThrow(sqlFailure);
    }

    Throwable failure = catchThrowable(() -> lock(pool, fixture));

    if (failurePoint.equals("missing")) {
      assertThat(failure).isInstanceOf(AssertionError.class);
    } else {
      assertThat(failure).isInstanceOf(IllegalStateException.class).hasCause(sqlFailure);
      failure = failure.getCause();
    }
    assertThat(failure.getSuppressed()).containsExactly(closeFailure);
    then(connection).should().close();
  }

  private static Connection lock(HikariDataSource pool, Fixture fixture) {
    try {
      Connection connection = pool.getConnection();
      try {
        connection.setAutoCommit(false);
        try (var statement =
            connection.prepareStatement(
                "select 1 from publication_idempotency where user_id = ? and request_key = ? for update")) {
          statement.setLong(1, fixture.userId());
          statement.setString(2, fixture.requestKey().value());
          try (var result = statement.executeQuery()) {
            assertThat(result.next()).isTrue();
          }
        }
        return connection;
      } catch (SQLException | RuntimeException | Error failure) {
        try {
          connection.close();
        } catch (SQLException | RuntimeException | Error closeFailure) {
          failure.addSuppressed(closeFailure);
        }
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void setExpiry(JdbcClient db, Fixture fixture, String value) {
    db.sql(
            "update publication_idempotency set record_expires_at = cast(? as timestamptz) where user_id = ? and request_key = ?")
        .params(value, fixture.userId(), fixture.requestKey().value())
        .update();
  }

  private static long rowCount(JdbcClient db, Fixture fixture) {
    return db.sql(
            "select count(*) from publication_idempotency where user_id = ? and request_key = ?")
        .params(fixture.userId(), fixture.requestKey().value())
        .query(Long.class)
        .single();
  }

  private static long id(JdbcClient db, String sql, Object... args) {
    return db.sql(sql).params(args).query(Long.class).single();
  }

  @FunctionalInterface
  private interface Scenario {
    void run(
        TransactionTemplate tx,
        JdbcClient db,
        PublicationIdempotencyRepository records,
        PublicationIdempotencySweepService sweeper);
  }

  private record Fixture(
      long userId,
      long roomId,
      long gameId,
      PublicationInput input,
      PublicationRequestKey requestKey) {}
}

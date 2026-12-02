package org.kirikick.api.publication.phase1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.spy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.domain.PublicationInput;
import org.kirikick.api.publication.domain.PublicationKind;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.repository.model.ExistingReservation;
import org.kirikick.api.publication.repository.model.PublicationClaim;
import org.kirikick.api.publication.repository.model.PublicationSweepCandidate;
import org.kirikick.api.publication.repository.model.PublicationSweepLock;
import org.kirikick.api.publication.service.PublicationIdempotencySweepService;
import org.kirikick.api.publication.service.PublicationResult;
import org.kirikick.api.publication.service.model.PublicationSweepCommitted;
import org.kirikick.api.publication.service.model.PublicationSweepFailed;
import org.kirikick.api.publication.service.model.PublicationSweepResult;
import org.kirikick.api.publication.service.model.PublicationSweepStage;
import org.kirikick.api.publication.service.model.PublicationSweepStatus;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Deliberately expects the post-fix request result. Before the acquisition reconciliation this
 * reproduces the empty-claim/empty-reread invariant failure against a real PG17 transaction.
 */
class PublicationIdempotencySweepOverlapPostgresTest {
  private static final PublicationPhase1Postgres POSTGRES = new PublicationPhase1Postgres();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void close() {
    POSTGRES.close();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("스위퍼 삭제 중 실제 요청은 빈 선점 뒤 잠금 재조회에서 새 세대를 만든다")
  void requestReconcilesTheRealDeleteOverlap(PublicationKind kind) throws Exception {
    POSTGRES.inMigratedSchema(
        "request-overlap-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture =
              PublicationIdempotencySweepRequestRacePostgresTest.fixture(jdbc, kind);
          PublicationResult old =
              PublicationIdempotencySweepRequestRacePostgresTest.publish(
                  context, fixture, fixture.oldInput());
          PublicationIdempotencySweepRequestRacePostgresTest.prepareExpiredFixture(
              jdbc, fixture, old);

          PausingRepository records =
              new PausingRepository(jdbc, context.getBean(DbTimeSource.class));
          PublicationIdempotencySweepService sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            try {
              long userId = fixture.userId();
              String key = fixture.key();
              Future<PublicationSweepResult> sweepResult =
                  workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.sweepLockHeld);
              int sweeperPid = records.sweepPid;
              System.out.printf(
                  "overlap %s sweeper-pid=%d actual-sweep-lock-held%n", kind, sweeperPid);

              Future<PublicationResult> request =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              await(records.emptyClaim);
              int requestPid = records.requestPids().getFirst();
              assertThat(requestPid).isPositive();
              System.out.printf(
                  "overlap %s request-pid=%d insert-do-nothing-empty%n", kind, requestPid);

              records.releaseSweepDelete.countDown();
              await(records.sweepDeleteIssued);
              System.out.printf("overlap %s actual-sweep-delete-uncommitted%n", kind);
              records.releaseAllRereads();
              assertWaitsOn(jdbc, requestPid, sweeperPid);
              records.releaseSweepCommit.countDown();
              assertThat(
                      ((PublicationSweepCommitted) sweepResult.get(8, TimeUnit.SECONDS))
                          .committedDeleted())
                  .isOne();
              System.out.printf("overlap %s actual-sweep-commit%n", kind);

              // This is intentionally the post-fix assertion: current source fails with
              // CLAIM_STATE_INVALID.
              PublicationResult replacement = request.get(8, TimeUnit.SECONDS);
              assertThat(replacement.created()).isTrue();
              assertThat(currentGame(jdbc, userId, key)).isNotEqualTo(old.gameId());
            } finally {
              records.releaseAllRereads();
              records.releaseSweepDelete.countDown();
              records.releaseSweepCommit.countDown();
            }
          } catch (Exception failure) {
            System.out.printf("overlap %s current-request-failure=%s%n", kind, failure);
            throw new AssertionError(
                "overlap command=" + kind + " claimPids=" + records.requestPids(), failure);
          }
        });
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("스위퍼 DELETE 롤백 뒤 요청은 만료된 기존 세대를 현재 정책으로 교체한다")
  void requestReplacesTheExpiredGenerationAfterActualSweepRollback(PublicationKind kind)
      throws Exception {
    POSTGRES.inMigratedSchema(
        "request-overlap-rollback-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture =
              PublicationIdempotencySweepRequestRacePostgresTest.fixture(jdbc, kind);
          PublicationResult old =
              PublicationIdempotencySweepRequestRacePostgresTest.publish(
                  context, fixture, fixture.oldInput());
          PublicationIdempotencySweepRequestRacePostgresTest.prepareExpiredFixture(
              jdbc, fixture, old);
          var rereadGameIds = new ConcurrentLinkedQueue<Long>();
          PausingRepository records =
              new PausingRepository(
                  observeRereadGames(jdbc, rereadGameIds),
                  context.getBean(DbTimeSource.class),
                  true);
          PublicationIdempotencySweepService sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            try {
              Future<PublicationSweepResult> sweepResult =
                  workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.sweepLockHeld);
              Future<PublicationResult> request =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              await(records.emptyClaim);
              records.releaseSweepDelete.countDown();
              await(records.sweepDeleteIssued);
              records.releaseAllRereads();
              assertWaitsOn(jdbc, records.requestPids().getFirst(), records.sweepPid);
              records.releaseSweepCommit.countDown();
              assertThat(sweepResult.get(8, TimeUnit.SECONDS))
                  .isInstanceOfSatisfying(
                      PublicationSweepFailed.class,
                      failed -> {
                        assertThat(failed.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
                        assertThat(failed.stage()).isEqualTo(PublicationSweepStage.WORK);
                      });
              PublicationResult replacement = request.get(8, TimeUnit.SECONDS);
              assertThat(rereadGameIds).containsExactly(old.gameId());
              assertThat(replacement.created()).isTrue();
              assertThat(currentGame(jdbc, fixture.userId(), fixture.key()))
                  .isNotEqualTo(old.gameId());
            } finally {
              records.releaseAllRereads();
              records.releaseSweepDelete.countDown();
              records.releaseSweepCommit.countDown();
            }
          } catch (Exception failure) {
            throw new AssertionError("rollback overlap command=" + kind, failure);
          }
        });
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("같은 키의 두 요청은 스위퍼 삭제 뒤 하나의 새 세대만 만든다")
  void sameKeyRequestsDoNotCreateDuplicateGraphAfterActualSweep(PublicationKind kind)
      throws Exception {
    POSTGRES.inMigratedSchema(
        "request-overlap-multi-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture =
              PublicationIdempotencySweepRequestRacePostgresTest.fixture(jdbc, kind);
          PublicationResult old =
              PublicationIdempotencySweepRequestRacePostgresTest.publish(
                  context, fixture, fixture.oldInput());
          PublicationIdempotencySweepRequestRacePostgresTest.prepareExpiredFixture(
              jdbc, fixture, old);
          long gamesBefore = jdbc.sql("select count(*) from games").query(Long.class).single();
          PausingRepository records =
              new PausingRepository(jdbc, context.getBean(DbTimeSource.class), false, 2);
          PublicationIdempotencySweepService sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          try (ExecutorService workers = Executors.newFixedThreadPool(3)) {
            try {
              Future<PublicationSweepResult> sweepResult =
                  workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.sweepLockHeld);
              Future<PublicationResult> first =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              Future<PublicationResult> second =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              await(records.emptyClaim);
              records.releaseSweepDelete.countDown();
              await(records.sweepDeleteIssued);
              List<Integer> requestPids = records.requestPids();
              assertThat(requestPids).hasSize(2).doesNotHaveDuplicates();
              records.releaseReread(0);
              int firstWaitingPid = awaitOneWaitsOn(jdbc, requestPids, records.sweepPid);
              records.releaseReread(1);
              requestPids.stream()
                  .filter(requestPid -> requestPid != firstWaitingPid)
                  .forEach(requestPid ->
                      assertRereadWaitsBeforeSweepCommit(
                          jdbc, requestPid, records.sweepPid, firstWaitingPid));
              records.releaseSweepCommit.countDown();
              assertThat(((PublicationSweepCommitted) awaitFuture(sweepResult)).committedDeleted())
                  .isOne();
              PublicationResult firstResult = awaitFuture(first);
              PublicationResult secondResult = awaitFuture(second);
              assertThat(firstResult.created()).isNotEqualTo(secondResult.created());
              assertThat(firstResult.gameId()).isEqualTo(secondResult.gameId());
              assertThat(
                      jdbc.sql(
                              "select count(*) from publication_idempotency where user_id=:userId and request_key=:key")
                          .param("userId", fixture.userId())
                          .param("key", fixture.key())
                          .query(Long.class)
                          .single())
                  .isOne();
              assertThat(jdbc.sql("select count(*) from games").query(Long.class).single())
                  .isEqualTo(gamesBefore + 1);
            } finally {
              records.releaseAllRereads();
              records.releaseSweepDelete.countDown();
              records.releaseSweepCommit.countDown();
            }
          }
        });
  }

  @ParameterizedTest(name = "{0}-commit")
  @EnumSource(PublicationKind.class)
  @DisplayName("DELETE 미커밋 뒤 처음 INSERT는 실제 스위퍼에 대기하고 커밋 뒤 새 세대를 만든다")
  void requestWaitsAtItsFirstInsertAfterActualSweepDeleteThenCommits(PublicationKind kind)
      throws Exception {
    runDeleteBeforeInsert(kind, false);
  }

  @ParameterizedTest(name = "{0}-rollback")
  @EnumSource(PublicationKind.class)
  @DisplayName("DELETE 미커밋 뒤 처음 INSERT는 실제 스위퍼에 대기하고 롤백 뒤 만료 세대를 교체한다")
  void requestWaitsAtItsFirstInsertAfterActualSweepDeleteThenRollsBack(PublicationKind kind)
      throws Exception {
    runDeleteBeforeInsert(kind, true);
  }

  private static void runDeleteBeforeInsert(PublicationKind kind, boolean rollback)
      throws Exception {
    POSTGRES.inMigratedSchema(
        "request-delete-first-" + kind + "-" + rollback,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture =
              PublicationIdempotencySweepRequestRacePostgresTest.fixture(jdbc, kind);
          PublicationResult old =
              PublicationIdempotencySweepRequestRacePostgresTest.publish(
                  context, fixture, fixture.oldInput());
          PublicationIdempotencySweepRequestRacePostgresTest.prepareExpiredFixture(
              jdbc, fixture, old);
          long gamesBefore = jdbc.sql("select count(*) from games").query(Long.class).single();
          var rereadGameIds = new ConcurrentLinkedQueue<Long>();
          DeleteFirstRepository records =
              new DeleteFirstRepository(
                  observeRereadGames(jdbc, rereadGameIds),
                  context.getBean(DbTimeSource.class),
                  rollback);
          PublicationIdempotencySweepService sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            try {
              Future<PublicationSweepResult> sweepResult =
                  workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.deleteIssued);
              Future<PublicationResult> request =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              await(records.requestInsertEntered);
              assertInsertWaitsOn(jdbc, records.requestPid, records.sweepPid);
              records.releaseCompletion.countDown();
              PublicationSweepResult sweepOutcome = awaitFuture(sweepResult);
              assertThat(sweepOutcome)
                  .isInstanceOf(
                      rollback ? PublicationSweepFailed.class : PublicationSweepCommitted.class);
              if (rollback) {
                var failed = (PublicationSweepFailed) sweepOutcome;
                assertThat(failed.status()).isEqualTo(PublicationSweepStatus.BATCH_FAILED);
                assertThat(failed.stage()).isEqualTo(PublicationSweepStage.WORK);
              } else {
                assertThat(((PublicationSweepCommitted) sweepOutcome).committedDeleted()).isOne();
              }
              PublicationResult replacement = awaitFuture(request);
              if (rollback) assertThat(rereadGameIds).containsExactly(old.gameId());
              assertThat(replacement.created()).isTrue();
              assertThat(currentGame(jdbc, fixture.userId(), fixture.key()))
                  .isNotEqualTo(old.gameId());
              assertCurrentGenerationExpiryMatchesPolicy(jdbc, fixture.userId(), fixture.key());
              assertThat(
                      jdbc.sql(
                              "select count(*) from publication_idempotency where user_id = :userId and request_key = :key")
                          .param("userId", fixture.userId())
                          .param("key", fixture.key())
                          .query(Long.class)
                          .single())
                  .isOne();
              assertThat(
                      jdbc.sql("select count(*) from games where id = :oldGameId")
                          .param("oldGameId", old.gameId())
                          .query(Long.class)
                          .single())
                  .isOne();
              assertThat(jdbc.sql("select count(*) from games").query(Long.class).single())
                  .isEqualTo(gamesBefore + 1);
            } finally {
              records.releaseCompletion.countDown();
            }
          }
        });
  }

  private static void assertCurrentGenerationExpiryMatchesPolicy(
      JdbcClient jdbc, long userId, String key) {
    // Existing 24h30m retention plus the shared fixture's five-minute grace.
    assertThat(
            jdbc.sql(
                    """
                    select p.record_expires_at = r.opened_at + interval '24 hours 35 minutes'
                    from publication_idempotency p
                    join games g on g.id = p.game_id
                    join rooms r on r.id = g.room_id
                    where p.user_id = :userId
                      and p.request_key = :key
                    """)
                .param("userId", userId)
                .param("key", key)
                .query(Boolean.class)
                .single())
        .isTrue();
  }

  private static void assertInsertWaitsOn(JdbcClient jdbc, int requestPid, int sweeperPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    while (System.nanoTime() < deadline) {
      Boolean waiting =
          jdbc.sql("select :holderPid = any(pg_blocking_pids(:waiterPid))")
              .param("holderPid", sweeperPid)
              .param("waiterPid", requestPid)
              .query(Boolean.class)
              .single();
      if (Boolean.TRUE.equals(waiting)) {
        String details =
            jdbc.sql(
                    "select coalesce(wait_event_type, ''), coalesce(wait_event, ''), query from pg_stat_activity where pid = :pid")
                .param("pid", requestPid)
                .query((row, rowNum) ->
                    row.getString(1) + ":" + row.getString(2) + ":" + row.getString(3))
                .single();
        if (!details.toLowerCase().contains("lock:transactionid")
            || !details.toLowerCase().contains("insert into publication_idempotency")) {
          continue;
        }
        System.out.printf(
            "delete-first request-pid=%d sweeper-pid=%d request-xid=%s sweeper-xid=%s wait=%s%n",
            requestPid, sweeperPid, jdbcXid(jdbc, requestPid), jdbcXid(jdbc, sweeperPid), details);
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("did not observe request first INSERT waiting on sweep DELETE");
  }

  private static String jdbcXid(JdbcClient jdbc, int pid) {
    return jdbc.sql("select coalesce(backend_xid::text, '') from pg_stat_activity where pid = :pid")
        .param("pid", pid)
        .query(String.class)
        .single();
  }

  private static int awaitOneWaitsOn(JdbcClient jdbc, List<Integer> requestPids, int sweeperPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    while (System.nanoTime() < deadline) {
      for (int requestPid : requestPids) {
        Boolean waiting =
            jdbc.sql("select :holderPid = any(pg_blocking_pids(:waiterPid))")
                .param("holderPid", sweeperPid)
                .param("waiterPid", requestPid)
                .query(Boolean.class)
                .single();
        if (Boolean.TRUE.equals(waiting)) {
          return requestPid;
        }
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("did not observe either request PK reread waiting on sweeper");
  }

  private static void assertRereadWaitsBeforeSweepCommit(
      JdbcClient jdbc, int requestPid, int sweeperPid, int earlierRequestPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    while (System.nanoTime() < deadline) {
      Boolean blockedBySweepOrFirstReread =
          jdbc.sql(
                  """
                  select :sweeperPid = any(pg_blocking_pids(:waiterPid))
                     or :earlierRequestPid = any(pg_blocking_pids(:waiterPid))
                  """)
              .param("sweeperPid", sweeperPid)
              .param("earlierRequestPid", earlierRequestPid)
              .param("waiterPid", requestPid)
              .query(Boolean.class)
              .single();
      if (Boolean.TRUE.equals(blockedBySweepOrFirstReread)) {
        String details =
            jdbc.sql(
                    """
                    select coalesce(wait_event_type, ''), coalesce(wait_event, ''), query
                    from pg_stat_activity
                    where pid = :pid
                    """)
                .param("pid", requestPid)
                .query((row, rowNum) ->
                    row.getString(1) + ":" + row.getString(2) + ":" + row.getString(3))
                .single();
        if (!details.toLowerCase().contains("lock:")
            || !details.toLowerCase().contains("for update")) {
          continue;
        }
        System.out.printf(
            "overlap second-reread-pid=%d second-xid=%s sweep-pid=%d sweep-xid=%s first-reread-pid=%d first-xid=%s wait=%s%n",
            requestPid,
            jdbcXid(jdbc, requestPid),
            sweeperPid,
            jdbcXid(jdbc, sweeperPid),
            earlierRequestPid,
            jdbcXid(jdbc, earlierRequestPid),
            details);
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError(
        "did not observe second request raw reread blocked before sweep commit");
  }

  private static void assertWaitsOn(JdbcClient jdbc, int requestPid, int sweeperPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
    while (System.nanoTime() < deadline) {
      Boolean waiting =
          jdbc.sql("select :holderPid = any(pg_blocking_pids(:waiterPid))")
              .param("holderPid", sweeperPid)
              .param("waiterPid", requestPid)
              .query(Boolean.class)
              .single();
      if (Boolean.TRUE.equals(waiting)) {
        String details =
            jdbc.sql(
                    "select coalesce(wait_event_type, ''), coalesce(wait_event, ''), query from pg_stat_activity where pid = :pid")
                .param("pid", requestPid)
                .query((row, rowNum) ->
                    row.getString(1) + ":" + row.getString(2) + ":" + row.getString(3))
                .single();
        if (!details.toLowerCase().contains("lock:")
            || !details.toLowerCase().contains("for update")) {
          continue;
        }
        System.out.printf(
            "overlap request-pid=%d request-xid=%s blocked-by=%d sweep-xid=%s wait=%s%n",
            requestPid, jdbcXid(jdbc, requestPid), sweeperPid, jdbcXid(jdbc, sweeperPid), details);
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("did not observe request PK reread waiting on sweeper");
  }

  private static JdbcClient observeRereadGames(
      JdbcClient jdbc, ConcurrentLinkedQueue<Long> rereadGameIds) {
    JdbcClient observed = spy(jdbc);
    willAnswer(
            sqlCall -> {
              JdbcClient.StatementSpec statement =
                  (JdbcClient.StatementSpec) sqlCall.callRealMethod();
              String sql = sqlCall.getArgument(0);
              if (!sql.contains("raw_expiry")
                  || !sql.contains("for update")
                  || sql.contains("skip locked")) {
                return statement;
              }
              JdbcClient.StatementSpec observedStatement = spy(statement);
              willAnswer(
                      mapping -> {
                        var query = spy((JdbcClient.MappedQuerySpec<?>) mapping.callRealMethod());
                        willAnswer(
                                fetch -> {
                                  Optional<?> result = (Optional<?>) fetch.callRealMethod();
                                  result.ifPresent(value -> {
                                    if (value instanceof ExistingReservation existing
                                        && existing.gameId() != null) {
                                      rereadGameIds.add(existing.gameId());
                                    }
                                  });
                                  return result;
                                })
                            .given(query)
                            .optional();
                        return query;
                      })
                  .given(observedStatement)
                  .query(ArgumentMatchers.<RowMapper<?>>any());
              return observedStatement;
            })
        .given(observed)
        .sql(ArgumentMatchers.any(String.class));
    return observed;
  }

  private static long currentGame(JdbcClient jdbc, long userId, String key) {
    return jdbc.sql(
            "select game_id from publication_idempotency where user_id = :userId and request_key = :key")
        .param("userId", userId)
        .param("key", key)
        .query(Long.class)
        .single();
  }

  private static void await(CountDownLatch latch) {
    await(latch, 8);
  }

  private static void await(CountDownLatch latch, long timeoutSeconds) {
    try {
      if (!latch.await(timeoutSeconds, TimeUnit.SECONDS))
        throw new AssertionError("request never completed INSERT DO NOTHING");
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError(exception);
    }
  }

  private static <T> T awaitFuture(Future<T> future) {
    try {
      return future.get(8, TimeUnit.SECONDS);
    } catch (Exception exception) {
      throw new AssertionError(exception);
    }
  }

  private static final class PausingRepository extends PublicationIdempotencyRepository {
    private final CountDownLatch emptyClaim;
    private final List<CountDownLatch> rereadGates;
    private final AtomicInteger emptyClaimOrdinal = new AtomicInteger();
    private final CountDownLatch sweepLockHeld = new CountDownLatch(1);
    private final CountDownLatch releaseSweepDelete = new CountDownLatch(1);
    private final CountDownLatch sweepDeleteIssued = new CountDownLatch(1);
    private final CountDownLatch releaseSweepCommit = new CountDownLatch(1);
    private final JdbcClient jdbc;
    private final ConcurrentLinkedQueue<Integer> requestPids = new ConcurrentLinkedQueue<>();
    private volatile int sweepPid;

    private final boolean rollbackAfterDelete;

    private PausingRepository(JdbcClient jdbc, DbTimeSource clock) {
      this(jdbc, clock, false, 1);
    }

    private PausingRepository(JdbcClient jdbc, DbTimeSource clock, boolean rollbackAfterDelete) {
      this(jdbc, clock, rollbackAfterDelete, 1);
    }

    private PausingRepository(
        JdbcClient jdbc, DbTimeSource clock, boolean rollbackAfterDelete, int emptyClaims) {
      super(jdbc, clock);
      this.jdbc = jdbc;
      this.rollbackAfterDelete = rollbackAfterDelete;
      this.emptyClaim = new CountDownLatch(emptyClaims);
      this.rereadGates = new ArrayList<>(emptyClaims);
      for (int index = 0; index < emptyClaims; index++) {
        rereadGates.add(new CountDownLatch(1));
      }
    }

    @Override
    public Optional<PublicationClaim> tryClaim(
        long userId, PublicationRequestKey key, PublicationInput input) {
      Optional<PublicationClaim> claim = super.tryClaim(userId, key, input);
      if (claim.isEmpty()) {
        int ordinal = emptyClaimOrdinal.getAndIncrement();
        if (ordinal < rereadGates.size()) {
          int requestPid = jdbcPid();
          requestPids.add(requestPid);
          System.out.printf(
              "overlap repository request-pid=%d claim-empty-before-reread%n", requestPid);
          emptyClaim.countDown();
          await(rereadGates.get(ordinal));
        }
      }
      return claim;
    }

    @Override
    public Optional<PublicationSweepLock> lockForSweep(PublicationSweepCandidate candidate) {
      Optional<PublicationSweepLock> lock = super.lockForSweep(candidate);
      if (lock.isPresent()) {
        sweepPid = jdbcPid();
        sweepLockHeld.countDown();
        await(releaseSweepDelete);
      }
      return lock;
    }

    @Override
    public int deleteForSweep(PublicationSweepCandidate candidate) {
      int deleted = super.deleteForSweep(candidate);
      assertThat(deleted).isOne();
      sweepDeleteIssued.countDown();
      // Two consecutive lock observations can each take seven seconds.
      await(releaseSweepCommit, 20);
      if (rollbackAfterDelete) throw new IllegalStateException("test-only sweep rollback");
      return deleted;
    }

    private void releaseReread(int ordinal) {
      rereadGates.get(ordinal).countDown();
    }

    private void releaseAllRereads() {
      rereadGates.forEach(CountDownLatch::countDown);
    }

    private List<Integer> requestPids() {
      return new ArrayList<>(requestPids);
    }

    private int jdbcPid() {
      // The repository's JDBC connection is transaction-bound; this query records the real request
      // backend.
      return jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
    }
  }

  private static final class DeleteFirstRepository extends PublicationIdempotencyRepository {
    private final JdbcClient jdbc;
    private final boolean rollbackAfterDelete;
    private final CountDownLatch deleteIssued = new CountDownLatch(1);
    private final CountDownLatch releaseCompletion = new CountDownLatch(1);
    private final CountDownLatch requestInsertEntered = new CountDownLatch(1);
    private volatile int requestPid;
    private volatile int sweepPid;

    private DeleteFirstRepository(
        JdbcClient jdbc, DbTimeSource clock, boolean rollbackAfterDelete) {
      super(jdbc, clock);
      this.jdbc = jdbc;
      this.rollbackAfterDelete = rollbackAfterDelete;
    }

    @Override
    public Optional<PublicationClaim> tryClaim(
        long userId, PublicationRequestKey key, PublicationInput input) {
      requestPid = jdbcPid();
      requestInsertEntered.countDown();
      return super.tryClaim(userId, key, input);
    }

    @Override
    public Optional<PublicationSweepLock> lockForSweep(PublicationSweepCandidate candidate) {
      Optional<PublicationSweepLock> lock = super.lockForSweep(candidate);
      if (lock.isPresent()) {
        sweepPid = jdbcPid();
      }
      return lock;
    }

    @Override
    public int deleteForSweep(PublicationSweepCandidate candidate) {
      int deleted = super.deleteForSweep(candidate);
      assertThat(deleted).isOne();
      deleteIssued.countDown();
      await(releaseCompletion);
      if (rollbackAfterDelete) throw new IllegalStateException("test-only sweep rollback");
      return deleted;
    }

    private int jdbcPid() {
      return jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
    }
  }
}

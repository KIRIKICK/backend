package org.kirikick.api.publication.phase1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.kirikick.api.publication.controller.model.PublicationHttpErrorCodes.INTERNAL_ERROR;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.kirikick.api.common.exception.DomainException;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.controller.PublicationExceptionHandler;
import org.kirikick.api.publication.domain.PublicationInput;
import org.kirikick.api.publication.domain.PublicationKind;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.domain.exception.PublicationErrorCode;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.repository.model.PublicationClaim;
import org.kirikick.api.publication.repository.model.PublicationSweepCandidate;
import org.kirikick.api.publication.repository.model.PublicationSweepLock;
import org.kirikick.api.publication.service.PublicationIdempotencySweepService;
import org.kirikick.api.publication.service.model.PublicationSweepCommitted;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** PG17 acceptance: both finite retries cross an actual committed sweeper DELETE. */
class PublicationIdempotencySweepExhaustionPostgresTest {
  private static final PublicationPhase1Postgres POSTGRES = new PublicationPhase1Postgres();

  @BeforeAll
  static void start() {
    POSTGRES.start();
  }

  @AfterAll
  static void stop() {
    POSTGRES.close();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("두 실제 스위퍼 삭제 소실 창 뒤 요청은 claim-state로 롤백한다")
  void exhaustsAfterTwoActualSweeperDeleteWindows(PublicationKind kind) throws Exception {
    POSTGRES.inMigratedSchema(
        "sweep-exhaustion-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          var fixture = PublicationIdempotencySweepRequestRacePostgresTest.fixture(jdbc, kind);
          var old =
              PublicationIdempotencySweepRequestRacePostgresTest.publish(
                  context, fixture, fixture.oldInput());
          PublicationIdempotencySweepRequestRacePostgresTest.prepareExpiredFixture(
              jdbc, fixture, old);
          RowSnapshot oldRow = snapshot(jdbc, fixture);
          GraphSnapshot graphBefore = graph(jdbc);
          ExhaustingRepository records =
              new ExhaustingRepository(jdbc, context.getBean(DbTimeSource.class));
          PublicationIdempotencySweepService sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));

          try (ExecutorService workers = Executors.newFixedThreadPool(3)) {
            try {
              Future<?> firstSweep = workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.sweepOneLocked, "first sweep lock");
              Future<?> request =
                  workers.submit(() ->
                      PublicationIdempotencySweepRequestRacePostgresTest.publish(
                          context, records, fixture, fixture.newInput()));
              await(records.firstClaimEmpty, "first actual empty INSERT");
              records.releaseDeleteOne.countDown();
              await(records.deleteOneIssued, "first actual DELETE");
              records.releaseRereadOne.countDown();
              assertBlockedBy(jdbc, records.requestPid, records.sweepOnePid, "first raw reread");
              records.releaseCommitOne.countDown();
              assertCommittedDelete(awaitFuture(firstSweep));

              await(records.secondAttemptEntered, "second claim attempt gate");
              seedInterloper(jdbc, fixture, oldRow);
              Future<?> secondSweep = workers.submit(() -> sweep.sweep(1, 1, null));
              await(records.sweepTwoLocked, "second sweep lock");
              records.releaseSecondClaim.countDown();
              await(records.secondClaimEmpty, "second actual empty INSERT");
              records.releaseDeleteTwo.countDown();
              await(records.deleteTwoIssued, "second actual DELETE");
              records.releaseRereadTwo.countDown();
              assertBlockedBy(jdbc, records.requestPid, records.sweepTwoPid, "second raw reread");
              records.releaseCommitTwo.countDown();
              assertCommittedDelete(awaitFuture(secondSweep));

              Throwable failure = awaitFailure(request);
              assertThat(failure)
                  .isInstanceOf(DomainException.class)
                  .extracting(error -> ((DomainException) error).getErrorCode())
                  .isEqualTo(PublicationErrorCode.PUBLICATION_CLAIM_STATE_INVALID);
              var response =
                  new PublicationExceptionHandler().domainException((DomainException) failure);
              assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
              assertThat(response.getHeaders().getFirst("Retry-After")).isNull();
              assertThat(response.getBody()).isNotNull();
              assertThat(response.getBody().code()).isEqualTo(INTERNAL_ERROR);
              assertThat(records.firstXid).isNotBlank().isEqualTo(records.secondXid);
              assertThat(
                      jdbc.sql("select pg_xact_status(cast(:xid as xid8))")
                          .param("xid", records.firstXid)
                          .query(String.class)
                          .single())
                  .isEqualTo("aborted");
              assertThat(records.claimCalls).isEqualTo(2);
              assertThat(recordCount(jdbc, fixture)).isZero();
              assertThat(graph(jdbc)).isEqualTo(graphBefore);
            } finally {
              records.releaseAll();
            }
          }
        });
  }

  private static RowSnapshot snapshot(
      JdbcClient jdbc, PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture) {
    return jdbc.sql(
            """
            select normalized_input::text, game_id, record_expires_at
            from publication_idempotency
            where user_id = :userId and request_key = :key
            """)
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .query((row, ignored) ->
            new RowSnapshot(
                row.getString(1), row.getLong(2), row.getObject(3, OffsetDateTime.class)))
        .single();
  }

  private static void seedInterloper(
      JdbcClient jdbc,
      PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture,
      RowSnapshot row) {
    jdbc.sql(
            """
            insert into publication_idempotency
              (user_id, request_key, normalized_input, claim_id, game_id, record_expires_at)
            values (:userId, :key, cast(:input as jsonb), :claimId, :gameId, :expiresAt)
            """)
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .param("input", row.input())
        .param("claimId", UUID.randomUUID())
        .param("gameId", row.gameId())
        .param("expiresAt", row.expiresAt())
        .update();
  }

  private static long recordCount(
      JdbcClient jdbc, PublicationIdempotencySweepRequestRacePostgresTest.Fixture fixture) {
    return jdbc.sql(
            "select count(*) from publication_idempotency where user_id = :userId and request_key = :key")
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .query(Long.class)
        .single();
  }

  private static void assertBlockedBy(
      JdbcClient jdbc, int requestPid, int sweeperPid, String stage) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (System.nanoTime() < deadline) {
      Boolean blocked =
          jdbc.sql("select :holder = any(pg_blocking_pids(:waiter))")
              .param("holder", sweeperPid)
              .param("waiter", requestPid)
              .query(Boolean.class)
              .single();
      if (Boolean.TRUE.equals(blocked)) {
        String details =
            jdbc.sql(
                    "select coalesce(wait_event_type, ''), coalesce(wait_event, ''), query "
                        + "from pg_stat_activity where pid = :pid")
                .param("pid", requestPid)
                .query((row, ignored) ->
                    row.getString(1) + ':' + row.getString(2) + ':' + row.getString(3))
                .single();
        System.out.printf(
            "exhaustion %s request-pid=%d blocked-by=%d wait=%s%n",
            stage, requestPid, sweeperPid, details);
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("did not observe " + stage + " blocked by sweeper");
  }

  private static void await(CountDownLatch latch, String stage) {
    try {
      if (!latch.await(8, TimeUnit.SECONDS)) throw new AssertionError("timed out: " + stage);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError(exception);
    }
  }

  private static Object awaitFuture(Future<?> future) {
    try {
      return future.get(8, TimeUnit.SECONDS);
    } catch (Exception exception) {
      throw new AssertionError(exception);
    }
  }

  private static void assertCommittedDelete(Object result) {
    assertThat(result).isInstanceOf(PublicationSweepCommitted.class);
    assertThat(((PublicationSweepCommitted) result).committedDeleted()).isOne();
  }

  private static Throwable awaitFailure(Future<?> future) {
    try {
      future.get(8, TimeUnit.SECONDS);
      throw new AssertionError("request unexpectedly completed");
    } catch (ExecutionException exception) {
      return exception.getCause();
    } catch (Exception exception) {
      throw new AssertionError(exception);
    }
  }

  private static GraphSnapshot graph(JdbcClient jdbc) {
    return new GraphSnapshot(
        snapshotText(
            jdbc, "select coalesce(jsonb_agg(to_jsonb(t) order by t.id)::text, '[]') from rooms t"),
        snapshotText(
            jdbc, "select coalesce(jsonb_agg(to_jsonb(t) order by t.id)::text, '[]') from games t"),
        snapshotText(
            jdbc,
            "select coalesce(jsonb_agg(to_jsonb(t) order by t.id)::text, '[]') from choices t"));
  }

  private static String snapshotText(JdbcClient jdbc, String sql) {
    return jdbc.sql(sql).query(String.class).single();
  }

  private record RowSnapshot(String input, long gameId, OffsetDateTime expiresAt) {}

  private record GraphSnapshot(String rooms, String games, String choices) {}

  private static final class ExhaustingRepository extends PublicationIdempotencyRepository {
    private final JdbcClient jdbc;
    private final CountDownLatch firstClaimEmpty = new CountDownLatch(1);
    private final CountDownLatch secondAttemptEntered = new CountDownLatch(1);
    private final CountDownLatch secondClaimEmpty = new CountDownLatch(1);
    private final CountDownLatch releaseSecondClaim = new CountDownLatch(1);
    private final CountDownLatch releaseRereadOne = new CountDownLatch(1);
    private final CountDownLatch releaseRereadTwo = new CountDownLatch(1);
    private final CountDownLatch sweepOneLocked = new CountDownLatch(1);
    private final CountDownLatch sweepTwoLocked = new CountDownLatch(1);
    private final CountDownLatch releaseDeleteOne = new CountDownLatch(1);
    private final CountDownLatch releaseDeleteTwo = new CountDownLatch(1);
    private final CountDownLatch deleteOneIssued = new CountDownLatch(1);
    private final CountDownLatch deleteTwoIssued = new CountDownLatch(1);
    private final CountDownLatch releaseCommitOne = new CountDownLatch(1);
    private final CountDownLatch releaseCommitTwo = new CountDownLatch(1);
    private volatile int claimCalls;
    private volatile int requestPid;
    private volatile int sweepOnePid;
    private volatile int sweepTwoPid;
    private volatile String firstXid;
    private volatile String secondXid;

    private ExhaustingRepository(JdbcClient jdbc, DbTimeSource clock) {
      super(jdbc, clock);
      this.jdbc = jdbc;
    }

    @Override
    public Optional<PublicationClaim> tryClaim(
        long userId, PublicationRequestKey key, PublicationInput input) {
      int attempt = ++claimCalls;
      if (attempt == 2) {
        secondAttemptEntered.countDown();
        await(releaseSecondClaim, "second actual INSERT gate");
      }
      String xid = jdbc.sql("select pg_current_xact_id()::text").query(String.class).single();
      if (attempt == 1) firstXid = xid;
      else secondXid = xid;
      Optional<PublicationClaim> claim = super.tryClaim(userId, key, input);
      if (claim.isEmpty()) {
        requestPid = jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
        if (attempt == 1) {
          firstClaimEmpty.countDown();
          await(releaseRereadOne, "first raw reread");
        } else {
          secondClaimEmpty.countDown();
          await(releaseRereadTwo, "second raw reread");
        }
      }
      return claim;
    }

    @Override
    public Optional<PublicationSweepLock> lockForSweep(PublicationSweepCandidate candidate) {
      Optional<PublicationSweepLock> lock = super.lockForSweep(candidate);
      if (lock.isPresent()) {
        if (sweepOneLocked.getCount() != 0) {
          sweepOnePid = pid();
          sweepOneLocked.countDown();
          await(releaseDeleteOne, "first DELETE");
        } else {
          sweepTwoPid = pid();
          sweepTwoLocked.countDown();
          await(releaseDeleteTwo, "second DELETE");
        }
      }
      return lock;
    }

    @Override
    public int deleteForSweep(PublicationSweepCandidate candidate) {
      int deleted = super.deleteForSweep(candidate);
      if (deleteOneIssued.getCount() != 0) {
        deleteOneIssued.countDown();
        await(releaseCommitOne, "first COMMIT");
      } else {
        deleteTwoIssued.countDown();
        await(releaseCommitTwo, "second COMMIT");
      }
      return deleted;
    }

    private int pid() {
      return jdbc.sql("select pg_backend_pid()").query(Integer.class).single();
    }

    private void releaseAll() {
      for (CountDownLatch latch :
          new CountDownLatch[] {
            releaseSecondClaim,
            releaseRereadOne,
            releaseRereadTwo,
            releaseDeleteOne,
            releaseDeleteTwo,
            releaseCommitOne,
            releaseCommitTwo
          }) latch.countDown();
    }
  }
}

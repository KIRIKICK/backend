package org.kirikick.api.publication.phase1;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManagerFactory;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.kirikick.api.common.exception.DomainException;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.config.PublicationProperties;
import org.kirikick.api.game.repository.ChoiceRepository;
import org.kirikick.api.game.repository.GameRepository;
import org.kirikick.api.publication.domain.PublicationInput;
import org.kirikick.api.publication.domain.PublicationKind;
import org.kirikick.api.publication.domain.PublicationRequestKey;
import org.kirikick.api.publication.domain.exception.PublicationErrorCode;
import org.kirikick.api.publication.infra.PublicationCommitObserver;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.repository.model.PublicationSweepCandidate;
import org.kirikick.api.publication.repository.model.PublicationSweepLock;
import org.kirikick.api.publication.service.AddKickToRoomService;
import org.kirikick.api.publication.service.OpenRoomService;
import org.kirikick.api.publication.service.PublicationIdempotencySweepService;
import org.kirikick.api.publication.service.PublicationResult;
import org.kirikick.api.publication.service.model.PublicationSweepCommitted;
import org.kirikick.api.question.repository.QuestionPresetChoiceRepository;
import org.kirikick.api.question.repository.QuestionPresetRepository;
import org.kirikick.api.reward.repository.RewardPresetRepository;
import org.kirikick.api.room.repository.RoomRepository;
import org.kirikick.api.user.repository.UserRepository;
import org.springframework.context.ApplicationContext;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** R3 P6: request resolvers, not test SQL, replace each expired generation. */
class PublicationIdempotencySweepRequestRacePostgresTest {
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
  @DisplayName("P6: 스위퍼 삭제 커밋 뒤 요청은 새 세대를 정상 생성한다")
  void sweeperFirstDeletesThenTheRealRequestCreatesTheNewGeneration(PublicationKind kind)
      throws Exception {
    POSTGRES.inMigratedSchema(
        "sweep-first-request-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          Fixture fixture = fixture(jdbc, kind);
          PublicationResult old = publish(context, fixture, fixture.oldInput());
          prepareExpiredFixture(jdbc, fixture, old);
          Graph graphBefore = graph(jdbc);
          String oldRoomBefore = roomSnapshot(jdbc, old.roomId());
          String newRoomBefore =
              kind == PublicationKind.NK_KICK_ADD ? roomSnapshot(jdbc, fixture.newRoomId()) : null;
          var sweep =
              new PublicationIdempotencySweepService(
                  context.getBean(PublicationIdempotencyRepository.class),
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
            CountDownLatch requestReady = new CountDownLatch(1);
            CountDownLatch releaseRequest = new CountDownLatch(1);
            Future<PublicationResult> request =
                workers.submit(() -> {
                  requestReady.countDown();
                  awaitLatch(releaseRequest);
                  return publish(context, fixture, fixture.newInput());
                });
            awaitLatch(requestReady);
            var outcome = sweep.sweep(1, 1, null);
            assertThat(outcome).isInstanceOf(PublicationSweepCommitted.class);
            var result = (PublicationSweepCommitted) outcome;
            assertThat(result.committedDeleted()).isOne();
            assertThat(recordCount(jdbc, fixture)).isZero();
            assertThat(graph(jdbc)).isEqualTo(graphBefore);
            assertThat(roomSnapshot(jdbc, old.roomId())).isEqualTo(oldRoomBefore);
            if (kind == PublicationKind.NK_KICK_ADD) {
              assertThat(roomSnapshot(jdbc, fixture.newRoomId())).isEqualTo(newRoomBefore);
            }
            releaseRequest.countDown();
            PublicationResult replacement = await(request);
            assertThat(replacement.created()).isTrue();
            assertThat(currentGame(jdbc, fixture)).isNotEqualTo(old.gameId());
            assertThat(recordCount(jdbc, fixture)).isOne();
            if (kind == PublicationKind.NK_CREATE) {
              assertThat(roomSnapshot(jdbc, old.roomId())).startsWith("CLOSED:");
            } else {
              assertThat(roomSnapshot(jdbc, old.roomId())).isEqualTo(oldRoomBefore);
              assertThat(roomSnapshot(jdbc, fixture.newRoomId())).isEqualTo(newRoomBefore);
            }
            workers.shutdown();
          }
        });
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(PublicationKind.class)
  @DisplayName("P6: 요청이 후보 발견 뒤 세대를 교체하면 스위퍼는 새 claim/game/expiry를 삭제하지 않는다")
  void requestFirstMakesThePrefetchedCandidateStale(PublicationKind kind) throws Exception {
    POSTGRES.inMigratedSchema(
        "request-first-sweep-" + kind,
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          Fixture fixture = fixture(jdbc, kind);
          PublicationResult old = publish(context, fixture, fixture.oldInput());
          prepareExpiredFixture(jdbc, fixture, old);
          String roomBefore = roomSnapshot(jdbc, old.roomId());
          String newRoomBefore =
              kind == PublicationKind.NK_KICK_ADD ? roomSnapshot(jdbc, fixture.newRoomId()) : null;
          var replacementGeneration = new String[1];
          var replacementGraph = new Graph[1];
          var records =
              new CoordinatingRepository(
                  context.getBean(JdbcClient.class), context.getBean(DbTimeSource.class));
          var sweep =
              new PublicationIdempotencySweepService(
                  records,
                  context.getBean(DbTimeSource.class),
                  context.getBean(PlatformTransactionManager.class));
          records.beforeLock =
              () -> {
                PublicationResult replacement = publish(context, fixture, fixture.newInput());
                assertThat(replacement.created()).isTrue();
                replacementGeneration[0] = generation(jdbc, fixture);
                replacementGraph[0] = graph(jdbc);
              };
          {
            var outcome = sweep.sweep(1, 1, null);
            assertThat(outcome).isInstanceOf(PublicationSweepCommitted.class);
            var result = (PublicationSweepCommitted) outcome;
            assertThat(result.stats().staleGeneration()).isOne();
            assertThat(result.committedDeleted()).isZero();
            assertThat(currentGame(jdbc, fixture)).isNotEqualTo(old.gameId());
            assertThat(recordCount(jdbc, fixture)).isOne();
            assertThat(generation(jdbc, fixture)).isEqualTo(replacementGeneration[0]);
            assertThat(graph(jdbc)).isEqualTo(replacementGraph[0]);
            Integer deletedAgain =
                new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                    .execute(status -> records.deleteForSweep(records.lastCandidate));
            assertThat(deletedAgain).isZero();
            assertThat(generation(jdbc, fixture)).isEqualTo(replacementGeneration[0]);
            assertThat(graph(jdbc)).isEqualTo(replacementGraph[0]);
            if (kind == PublicationKind.NK_CREATE) {
              assertThat(roomSnapshot(jdbc, old.roomId())).startsWith("CLOSED:");
            } else {
              assertThat(roomSnapshot(jdbc, old.roomId())).isEqualTo(roomBefore);
              assertThat(roomSnapshot(jdbc, fixture.newRoomId())).isEqualTo(newRoomBefore);
            }
          }
        });
  }

  @Test
  @DisplayName("P6: 기존 CLOSED 방 대상으로 추가 출제는 요청 소유 rollback이며 스위퍼 판정이 아니다")
  void closedKickTargetStillRollsBackInTheRequestPath() throws Exception {
    POSTGRES.inMigratedSchema(
        "closed-kick-target",
        "8",
        (context, pool) -> {
          JdbcClient jdbc = context.getBean(JdbcClient.class);
          Fixture fixture = fixture(jdbc, PublicationKind.NK_KICK_ADD);
          PublicationResult old = publish(context, fixture, fixture.oldInput());
          prepareExpiredFixture(jdbc, fixture, old);
          String beforeGeneration = generation(jdbc, fixture);
          Graph beforeGraph = graph(jdbc);
          assertThatThrownBy(() -> publish(context, fixture, fixture.oldInput()))
              .isInstanceOfSatisfying(
                  DomainException.class,
                  error ->
                      assertThat(error.getErrorCode())
                          .isEqualTo(PublicationErrorCode.ROOM_INTAKE_CLOSED));
          assertThat(recordCount(jdbc, fixture)).isOne();
          assertThat(generation(jdbc, fixture)).isEqualTo(beforeGeneration);
          assertThat(graph(jdbc)).isEqualTo(beforeGraph);
        });
  }

  static PublicationResult publish(
      ApplicationContext context, Fixture fixture, PublicationInput input) {
    return publish(
        context, context.getBean(PublicationIdempotencyRepository.class), fixture, input);
  }

  static PublicationResult publish(
      ApplicationContext context,
      PublicationIdempotencyRepository records,
      Fixture fixture,
      PublicationInput input) {
    PublicationRequestKey key = new PublicationRequestKey(fixture.key());
    return input.kind() == PublicationKind.NK_CREATE
        ? open(context, records).publish(fixture.userUuid(), key, input)
        : add(context, records).add(fixture.userUuid(), key, input);
  }

  private static void expire(JdbcClient jdbc, Fixture fixture, PublicationResult result) {
    jdbc.sql(
            "update publication_idempotency set record_expires_at = now() - interval '1 microsecond' where user_id = :userId and request_key = :key")
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .update();
  }

  private static long currentGame(JdbcClient jdbc, Fixture fixture) {
    return jdbc.sql(
            "select game_id from publication_idempotency where user_id = :userId and request_key = :key")
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .query(Long.class)
        .single();
  }

  private static Graph graph(JdbcClient jdbc) {
    return new Graph(rows(jdbc, "rooms"), rows(jdbc, "games"), rows(jdbc, "choices"));
  }

  private static List<String> rows(JdbcClient jdbc, String table) {
    return jdbc.sql("select to_jsonb(t)::text from " + table + " t order by id")
        .query(String.class)
        .list();
  }

  private static String roomSnapshot(JdbcClient jdbc, long roomId) {
    return jdbc.sql(
            "select status || ':' || result_state || ':' || opened_at::text || ':' || closes_at::text from rooms where id = :roomId")
        .param("roomId", roomId)
        .query(String.class)
        .single();
  }

  private static String generation(JdbcClient jdbc, Fixture fixture) {
    return jdbc.sql(
            "select claim_id::text || ':' || game_id || ':' || record_expires_at::text from publication_idempotency where user_id = :userId and request_key = :key")
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .query(String.class)
        .single();
  }

  private static long recordCount(JdbcClient jdbc, Fixture fixture) {
    return jdbc.sql(
            "select count(*) from publication_idempotency where user_id = :userId and request_key = :key")
        .param("userId", fixture.userId())
        .param("key", fixture.key())
        .query(Long.class)
        .single();
  }

  private static PublicationResult await(Future<PublicationResult> request) {
    try {
      return request.get(5, TimeUnit.SECONDS);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError(exception);
    } catch (java.util.concurrent.ExecutionException exception) {
      if (exception.getCause() instanceof DomainException domain) {
        throw new AssertionError("request failed " + domain.getErrorCode(), domain);
      }
      throw new AssertionError(exception);
    } catch (java.util.concurrent.TimeoutException exception) {
      throw new AssertionError(exception);
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("request actor did not reach latch");
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new AssertionError(exception);
    }
  }

  private static OpenRoomService open(
      ApplicationContext context, PublicationIdempotencyRepository records) {
    EntityManagerFactory factory = context.getBean(EntityManagerFactory.class);
    QuestionPresetChoiceRepository choices =
        new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
            .getRepository(QuestionPresetChoiceRepository.class);
    return new OpenRoomService(
        context.getBean(PlatformTransactionManager.class),
        records,
        context.getBean(UserRepository.class),
        context.getBean(RoomRepository.class),
        context.getBean(GameRepository.class),
        context.getBean(ChoiceRepository.class),
        context.getBean(QuestionPresetRepository.class),
        choices,
        context.getBean(RewardPresetRepository.class),
        SharedEntityManagerCreator.createSharedEntityManager(factory),
        context.getBean(DbTimeSource.class),
        new PublicationProperties(Duration.ofMinutes(5)),
        new PublicationCommitObserver());
  }

  private static AddKickToRoomService add(
      ApplicationContext context, PublicationIdempotencyRepository records) {
    EntityManagerFactory factory = context.getBean(EntityManagerFactory.class);
    QuestionPresetChoiceRepository choices =
        new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
            .getRepository(QuestionPresetChoiceRepository.class);
    return new AddKickToRoomService(
        context.getBean(PlatformTransactionManager.class),
        records,
        context.getBean(UserRepository.class),
        context.getBean(RoomRepository.class),
        context.getBean(GameRepository.class),
        context.getBean(ChoiceRepository.class),
        context.getBean(QuestionPresetRepository.class),
        choices,
        SharedEntityManagerCreator.createSharedEntityManager(factory),
        context.getBean(DbTimeSource.class),
        new PublicationProperties(Duration.ofMinutes(5)),
        new PublicationCommitObserver());
  }

  static Fixture fixture(JdbcClient jdbc, PublicationKind kind) {
    UUID userUuid = UUID.randomUUID();
    long userId =
        jdbc.sql(
                "insert into users(uuid, display_name, status, created_at, updated_at) values (:uuid, 'host', 'ACTIVE', now(), now()) returning id")
            .param("uuid", userUuid)
            .query(Long.class)
            .single();
    long firstReward =
        jdbc.sql("insert into reward_presets(title, description) values ('r1', 'r1') returning id")
            .query(Long.class)
            .single();
    long secondReward =
        jdbc.sql("insert into reward_presets(title, description) values ('r2', 'r2') returning id")
            .query(Long.class)
            .single();
    long firstQuestion = question(jdbc, "q1");
    long secondQuestion = question(jdbc, "q2");
    List<Long> firstChoices = choices(jdbc, firstQuestion);
    List<Long> secondChoices = choices(jdbc, secondQuestion);
    long oldRoomId =
        kind == PublicationKind.NK_KICK_ADD ? room(jdbc, userId, firstReward, "OPEN") : 0;
    long newRoomId =
        kind == PublicationKind.NK_KICK_ADD ? room(jdbc, userId, firstReward, "CLOSED") : 0;
    PublicationInput oldInput =
        kind == PublicationKind.NK_CREATE
            ? new PublicationInput(
                kind, null, firstReward, firstQuestion, firstChoices, firstChoices.get(1))
            : new PublicationInput(
                kind, oldRoomId, null, firstQuestion, firstChoices, firstChoices.get(1));
    PublicationInput newInput =
        kind == PublicationKind.NK_CREATE
            ? new PublicationInput(
                kind, null, secondReward, secondQuestion, secondChoices, secondChoices.get(1))
            : new PublicationInput(
                kind, newRoomId, null, secondQuestion, secondChoices, secondChoices.get(1));
    return new Fixture(
        userUuid, userId, oldRoomId, newRoomId, "race-" + UUID.randomUUID(), oldInput, newInput);
  }

  private static long room(JdbcClient jdbc, long userId, long rewardId, String status) {
    return jdbc.sql(
            """
            insert into rooms(host_user_id, selected_reward_preset_id, status, result_state, opened_at, closes_at, created_at)
            values (:userId, :rewardId, :status, 'NOT_READY', now() - interval '1 hour', now() + interval '23 hours', now())
            returning id
            """)
        .param("userId", userId)
        .param("rewardId", rewardId)
        .param("status", status)
        .query(Long.class)
        .single();
  }

  static void prepareExpiredFixture(JdbcClient jdbc, Fixture fixture, PublicationResult old) {
    expire(jdbc, fixture, old);
    if (fixture.oldInput().kind() == PublicationKind.NK_CREATE) {
      jdbc.sql(
              """
              update rooms set opened_at = now() - interval '24 hours' - interval '1 microsecond',
              closes_at = now() - interval '1 microsecond' where id = :roomId
              """)
          .param("roomId", old.roomId())
          .update();
      return;
    }
    jdbc.sql(
            """
            update rooms set status = 'CLOSED', opened_at = now() - interval '24 hours' - interval '1 microsecond',
            closes_at = now() - interval '1 microsecond' where id = :roomId
            """)
        .param("roomId", old.roomId())
        .update();
    jdbc.sql(
            """
            update rooms set status = 'OPEN', opened_at = now() - interval '1 hour',
            closes_at = now() + interval '23 hours' where id = :roomId
            """)
        .param("roomId", fixture.newRoomId())
        .update();
  }

  private static long question(JdbcClient jdbc, String text) {
    return jdbc.sql("insert into question_presets(question_text) values (:text) returning id")
        .param("text", text)
        .query(Long.class)
        .single();
  }

  private static List<Long> choices(JdbcClient jdbc, long questionId) {
    return jdbc.sql(
            "insert into question_preset_choices(question_preset_id, choice_text) select :questionId, 'choice-' || generate_series(1, 4) returning id")
        .param("questionId", questionId)
        .query(Long.class)
        .list();
  }

  private static final class CoordinatingRepository extends PublicationIdempotencyRepository {
    private Runnable beforeLock = () -> {};
    private Runnable afterLock = () -> {};
    private PublicationSweepCandidate lastCandidate;

    private CoordinatingRepository(JdbcClient jdbc, DbTimeSource clock) {
      super(jdbc, clock);
    }

    @Override
    public Optional<PublicationSweepLock> lockForSweep(PublicationSweepCandidate candidate) {
      lastCandidate = candidate;
      beforeLock.run();
      Optional<PublicationSweepLock> locked = super.lockForSweep(candidate);
      afterLock.run();
      return locked;
    }
  }

  private record Graph(List<String> rooms, List<String> games, List<String> choices) {}

  record Fixture(
      UUID userUuid,
      long userId,
      long roomId,
      long newRoomId,
      String key,
      PublicationInput oldInput,
      PublicationInput newInput) {}
}

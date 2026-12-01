package org.kirikick.api.publication.phase1;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class PublicationSchemaMigrationTest {

  private static final PublicationPhase1Postgres POSTGRES = new PublicationPhase1Postgres();

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.close();
  }

  @Test
  @DisplayName("P1-01: 빈 스키마 설치와 V2 업그레이드에서 체크섬·매핑을 검증한다")
  void p101MigratesFreshAndUpgradesV2WithoutChangingItsHistoryOrRows() throws SQLException {
    String fresh = POSTGRES.newSchema();
    String upgrade = POSTGRES.newSchema();
    try (var freshPool = POSTGRES.openSchema(fresh);
        var upgradePool = POSTGRES.openSchema(upgrade)) {
      try {
        var freshFlyway = PublicationPhase1Postgres.flyway(freshPool, fresh, "5");
        var v2 = PublicationPhase1Postgres.flyway(upgradePool, upgrade, "2");
        var v4 = PublicationPhase1Postgres.flyway(upgradePool, upgrade, "4");
        var upgradedFlyway = PublicationPhase1Postgres.flyway(upgradePool, upgrade, "5");
        var freshJdbc = JdbcClient.create(freshPool);
        var upgradeJdbc = JdbcClient.create(upgradePool);
        assertThat(v2.migrate().migrationsExecuted).isEqualTo(2);
        var before = history(upgradeJdbc);
        assertThat(before).extracting(row -> row.get("version")).containsExactly("1", "2");
        long legacyUser =
            upgradeJdbc
                .sql(
                    """
                    insert into users (uuid, display_name, status, created_at, updated_at)
                    values (gen_random_uuid(), 'p1b legacy user', 'ACTIVE', now(), now()) returning id
                    """)
                .query(Long.class)
                .single();
        assertThat(freshFlyway.migrate().migrationsExecuted).isEqualTo(5);
        assertThat(v4.migrate().migrationsExecuted).isEqualTo(2);
        upgradeJdbc
            .sql(
                """
                insert into publication_idempotency (user_id, request_key, normalized_input)
                values (?, 'legacy-key', '{}'::jsonb)
                """)
            .param(legacyUser)
            .update();
        assertThat(upgradedFlyway.migrate().migrationsExecuted).isOne();
        assertThat(
                upgradeJdbc
                    .sql(
                        """
                        select claim_id is not null from publication_idempotency
                        where user_id = ? and request_key = 'legacy-key'
                        """)
                    .param(legacyUser)
                    .query(Boolean.class)
                    .single())
            .isTrue();
        freshFlyway.validate();
        upgradedFlyway.validate();
        var freshHistory = history(freshJdbc);
        var upgradedHistory = history(upgradeJdbc);
        assertThat(freshHistory)
            .extracting(row -> row.get("version"))
            .containsExactly("1", "2", "3", "4", "5");
        assertThat(upgradedHistory).isEqualTo(freshHistory);
        assertThat(upgradedHistory.subList(0, 2)).isEqualTo(before);
        for (var jdbc : List.of(freshJdbc, upgradeJdbc)) {
          var tables =
              jdbc.sql(
                      """
                      select tablename from pg_tables where schemaname = current_schema()
                      """)
                  .query(String.class)
                  .list();
          assertThat(tables)
              .containsExactlyInAnyOrder(
                  "flyway_schema_history",
                  "users",
                  "oauth_identities",
                  "signup_applications",
                  "reward_presets",
                  "question_presets",
                  "question_preset_choices",
                  "rooms",
                  "games",
                  "choices",
                  "publication_idempotency");
          assertThat(
                  jdbc.sql(
                          """
                          select (select count(*) from reward_presets) + (select count(*) from question_presets)
                            + (select count(*) from question_preset_choices)
                          """)
                      .query(Long.class)
                      .single())
              .isZero();
          System.out.printf("P1-01 tables=%s no operational seed%n", tables);
        }
        assertThat(
                upgradeJdbc
                    .sql("select display_name from users where id = :id")
                    .param("id", legacyUser)
                    .query(String.class)
                    .single())
            .isEqualTo("p1b legacy user");
        System.out.printf(
            "P1-01 V1/V2 before=%s fresh=%s upgrade=%s%n", before, freshHistory, upgradedHistory);
        for (var pool : List.of(freshPool, upgradePool)) {
          PublicationPhase1Postgres.jpa(pool)
              .run(context -> {
                assertThat(context).hasNotFailed();
                var factory = context.getBean(EntityManagerFactory.class);
                assertThat(factory.getProperties())
                    .containsEntry("hibernate.hbm2ddl.auto", "validate");
                System.out.printf(
                    "P1-01 Hibernate validate schema=%s entities=%s%n",
                    pool.getPoolName(),
                    factory.getMetamodel().getEntities().stream()
                        .map(entity -> entity.getName())
                        .sorted()
                        .toList());
              });
        }
      } finally {
        PublicationPhase1Postgres.assertConnectionsReturned(freshPool, "P1-01 fresh");
        PublicationPhase1Postgres.assertConnectionsReturned(upgradePool, "P1-01 upgrade");
      }
    }
  }

  private static List<Map<String, Object>> history(JdbcClient jdbc) {
    return jdbc.sql(
            """
            select version, script, checksum from flyway_schema_history
            where type = 'SQL' and success order by installed_rank
            """)
        .query()
        .listOfRows();
  }

  @Test
  @DisplayName("V8: V5~V7 이력과 기존 데이터를 보존하면서 유한 만료 기록용 부분 인덱스를 추가한다")
  void migratesV5ThroughV8WithoutChangingExistingRows() throws SQLException {
    String schema = POSTGRES.newSchema();
    try (var pool = POSTGRES.openSchema(schema)) {
      JdbcClient jdbc = JdbcClient.create(pool);
      assertThat(PublicationPhase1Postgres.flyway(pool, schema, "5").migrate().migrationsExecuted)
          .isEqualTo(5);
      long userId =
          jdbc.sql(
                  """
                  insert into users (uuid, display_name, status, created_at, updated_at)
                  values (gen_random_uuid(), 'v7 legacy user', 'ACTIVE', now(), now()) returning id
                  """)
              .query(Long.class)
              .single();
      jdbc.sql(
              """
              insert into publication_idempotency (user_id, request_key, normalized_input)
              values (:userId, 'v7-legacy-key', '{}'::jsonb)
              """)
          .param("userId", userId)
          .update();
      long finiteGame = insertCompletedLegacyGame(jdbc, userId, "finite");
      long nonfiniteGame = insertCompletedLegacyGame(jdbc, userId, "nonfinite");
      jdbc.sql(
              """
              insert into publication_idempotency (user_id, request_key, normalized_input, game_id, record_expires_at)
              values (:userId, 'v7-finite-key', '{}'::jsonb, :gameId, '2000-01-01T00:00:00Z'::timestamptz),
                     (:userId, 'v7-nonfinite-key', '{}'::jsonb, :nonfiniteGame, 'infinity'::timestamptz)
              """)
          .param("userId", userId)
          .param("gameId", finiteGame)
          .param("nonfiniteGame", nonfiniteGame)
          .update();
      List<Map<String, Object>> v5History = history(jdbc);
      Map<String, List<String>> v5Snapshot = domainSnapshot(jdbc);
      assertThat(PublicationPhase1Postgres.flyway(pool, schema, "6").migrate().migrationsExecuted)
          .isOne();
      List<Map<String, Object>> v6History = history(jdbc);
      Map<String, List<String>> afterV6 = domainSnapshot(jdbc);
      v5Snapshot.forEach((table, rows) -> assertThat(afterV6.get(table)).containsAll(rows));
      long questionCount =
          jdbc.sql("select count(*) from question_presets").query(Long.class).single();
      long rewardCount = jdbc.sql("select count(*) from reward_presets").query(Long.class).single();
      MvpPresetSeedMigrationPostgresTest.assertCatalog(jdbc, 2);
      Map<String, List<String>> v6Snapshot = domainSnapshot(jdbc);
      assertThat(PublicationPhase1Postgres.flyway(pool, schema, "7").migrate().migrationsExecuted)
          .isOne();
      List<Map<String, Object>> v7History = history(jdbc);
      jdbc.sql(
              """
              insert into room_memberships(room_id, user_id, status, created_at, updated_at)
              select room_id, :userId, 'ACTIVE', now(), now() from games where id = :gameId
              """)
          .param("userId", userId)
          .param("gameId", finiteGame)
          .update();
      List<Map<String, Object>> v7Memberships =
          jdbc.sql("select * from room_memberships order by id").query().listOfRows();
      assertThat(v7Memberships).hasSize(1);

      assertThat(PublicationPhase1Postgres.flyway(pool, schema, "8").migrate().migrationsExecuted)
          .isOne();
      PublicationPhase1Postgres.flyway(pool, schema, "8").validate();
      assertThat(history(jdbc).subList(0, 5)).isEqualTo(v5History);
      assertThat(history(jdbc).subList(0, 6)).isEqualTo(v6History);
      assertThat(history(jdbc).subList(0, 7)).isEqualTo(v7History);
      assertThat(domainSnapshot(jdbc)).isEqualTo(v6Snapshot);
      assertThat(jdbc.sql("select * from room_memberships order by id").query().listOfRows())
          .isEqualTo(v7Memberships);
      assertThat(
              jdbc.sql(
                      "select count(*) from publication_idempotency where user_id = :userId and request_key = 'v7-legacy-key'")
                  .param("userId", userId)
                  .query(Long.class)
                  .single())
          .isOne();
      assertThat(jdbc.sql("select count(*) from question_presets").query(Long.class).single())
          .isEqualTo(questionCount);
      assertThat(jdbc.sql("select count(*) from reward_presets").query(Long.class).single())
          .isEqualTo(rewardCount);
      assertThat(history(jdbc))
          .extracting(row -> row.get("version"))
          .containsExactly("1", "2", "3", "4", "5", "6", "7", "8");
      Map<String, Object> index =
          jdbc.sql(
                  """
                  select pg_get_indexdef(i.indexrelid, 1, true) as first_key,
                         pg_get_indexdef(i.indexrelid, 2, true) as second_key,
                         pg_get_indexdef(i.indexrelid, 3, true) as third_key,
                         pg_get_expr(i.indpred, i.indrelid) as predicate
                  from pg_index i join pg_class c on c.oid = i.indexrelid
                  where c.relname = 'idx_publication_idempotency_expired_complete_finite'
                  and c.relnamespace = current_schema()::regnamespace
                  """)
              .query()
              .singleRow();
      assertThat(index)
          .containsEntry("first_key", "record_expires_at")
          .containsEntry("second_key", "user_id")
          .containsEntry("third_key", "request_key");
      assertThat((String) index.get("predicate"))
          .isEqualTo(
              "((game_id IS NOT NULL) AND (record_expires_at IS NOT NULL) AND isfinite(record_expires_at))");
    }
  }

  @Test
  @DisplayName("V8: 빈 스키마는 V1부터 V8까지의 history와 finite index를 설치한다")
  void migratesFreshSchemaThroughV8() throws SQLException {
    String schema = POSTGRES.newSchema();
    try (var pool = POSTGRES.openSchema(schema)) {
      JdbcClient jdbc = JdbcClient.create(pool);
      var flyway = PublicationPhase1Postgres.flyway(pool, schema, "8");
      assertThat(flyway.migrate().migrationsExecuted).isEqualTo(8);
      flyway.validate();
      assertThat(history(jdbc))
          .extracting(row -> row.get("version"))
          .containsExactly("1", "2", "3", "4", "5", "6", "7", "8");
      assertThat(
              jdbc.sql(
                      "select count(*) from pg_class where relnamespace = current_schema()::regnamespace and relname = 'idx_publication_idempotency_expired_complete_finite'")
                  .query(Long.class)
                  .single())
          .isOne();
    }
  }

  private static Map<String, List<String>> domainSnapshot(JdbcClient jdbc) {
    Map<String, List<String>> snapshot = new LinkedHashMap<>();
    for (String table :
        List.of(
            "users",
            "question_presets",
            "question_preset_choices",
            "reward_presets",
            "rooms",
            "games",
            "choices",
            "publication_idempotency")) {
      snapshot.put(
          table,
          jdbc.sql("select to_jsonb(t)::text from " + table + " t order by to_jsonb(t)::text")
              .query(String.class)
              .list());
    }
    return snapshot;
  }

  private static long insertCompletedLegacyGame(JdbcClient jdbc, long userId, String suffix) {
    long rewardId =
        jdbc.sql("insert into reward_presets(title, description) values (?, ?) returning id")
            .params("legacy reward " + suffix, "legacy description " + suffix)
            .query(Long.class)
            .single();
    long questionId =
        jdbc.sql("insert into question_presets(question_text) values (?) returning id")
            .param("legacy question " + suffix)
            .query(Long.class)
            .single();
    for (int position = 0; position < 4; position++) {
      jdbc.sql("insert into question_preset_choices(question_preset_id, choice_text) values (?, ?)")
          .params(questionId, "legacy preset choice " + suffix + position)
          .update();
    }
    long roomId =
        jdbc.sql(
                """
                insert into rooms(host_user_id, selected_reward_preset_id, status, created_at, opened_at, closes_at)
                values (?, ?, 'CLOSED', now(), now() - interval '24 hours', now()) returning id
                """)
            .params(userId, rewardId)
            .query(Long.class)
            .single();
    long gameId =
        jdbc.sql(
                """
                insert into games(room_id, question_preset_id, question_text_snapshot, created_at)
                values (?, ?, ?, now()) returning id
                """)
            .params(roomId, questionId, "legacy question " + suffix)
            .query(Long.class)
            .single();
    long correctChoice = 0;
    for (int position = 0; position < 4; position++) {
      long choiceId =
          jdbc.sql(
                  "insert into choices(game_id, position, text_snapshot) values (?, ?, ?) returning id")
              .params(gameId, position, "legacy choice " + suffix + position)
              .query(Long.class)
              .single();
      if (position == 0) correctChoice = choiceId;
    }
    jdbc.sql("update games set correct_choice_id = ? where id = ?")
        .params(correctChoice, gameId)
        .update();
    return gameId;
  }
}

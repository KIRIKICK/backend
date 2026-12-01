package org.kirikick.api.roommembership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.kirikick.api.reward.domain.RewardPreset;
import org.kirikick.api.room.domain.Room;
import org.kirikick.api.roommembership.domain.RoomMembership;
import org.kirikick.api.user.domain.User;
import org.kirikick.testsupport.postgres.PostgresTestDatabase;

class RoomMembershipMigrationPostgresTest {

  private final String schema = "membership_" + UUID.randomUUID().toString().replace("-", "");
  private final String url = PostgresTestDatabase.container().getJdbcUrl();
  private final String username = PostgresTestDatabase.container().getUsername();
  private final String password = PostgresTestDatabase.container().getPassword();

  @AfterEach
  void dropOnlyThisSchema() throws SQLException {
    try (var connection = connect();
        var statement = connection.createStatement()) {
      statement.execute("drop schema if exists " + schema + " cascade");
    }
  }

  @Test
  @DisplayName("V6에서 V7로 올려 기존 방·회원과 엔티티 매핑을 보존한다")
  void upgradesV6AndValidatesMappings() throws SQLException {
    migrate("6");
    seed();
    assertThat(flyway("7").migrate().migrationsExecuted).isOne();
    assertThat(flyway("7").migrate().migrationsExecuted).isZero();
    try (var connection = connect();
        var statement = connection.createStatement()) {
      var users = statement.executeQuery("select count(*) from users");
      users.next();
      assertThat(users.getInt(1)).isEqualTo(2);
      var rooms = statement.executeQuery("select count(*) from rooms");
      rooms.next();
      assertThat(rooms.getInt(1)).isOne();
    }
    var registry =
        new StandardServiceRegistryBuilder()
            .applySettings(
                Map.of(
                    "hibernate.connection.url", url,
                    "hibernate.connection.username", username,
                    "hibernate.connection.password", password,
                    "hibernate.default_schema", schema,
                    "hibernate.hbm2ddl.auto", "validate",
                    "hibernate.physical_naming_strategy",
                        CamelCaseToUnderscoresNamingStrategy.class.getName()))
            .build();
    try (var factory =
        new MetadataSources(registry)
            .addAnnotatedClass(RoomMembership.class)
            .addAnnotatedClass(Room.class)
            .addAnnotatedClass(User.class)
            .addAnnotatedClass(RewardPreset.class)
            .buildMetadata()
            .buildSessionFactory()) {
      assertThat(factory.isOpen()).isTrue();
    } finally {
      StandardServiceRegistryBuilder.destroy(registry);
    }
  }

  @Test
  @DisplayName("V7은 잘못된 참조·상태와 연결 대상 삭제를 DB에서 거절한다")
  void enforcesReferencesAndStatus() throws SQLException {
    migrate("7");
    seed();
    assertSqlState(() -> insert(Long.MAX_VALUE, 2L, "ACTIVE"), "23503");
    assertSqlState(() -> insert(1L, Long.MAX_VALUE, "ACTIVE"), "23503");
    assertSqlState(() -> insert(1L, 2L, "UNKNOWN"), "23514");
    insert(1L, 2L, "ACTIVE");
    assertSqlState(() -> execute("delete from users where id=2"), "23503");
    assertSqlState(() -> execute("delete from rooms where id=1"), "23503");
  }

  @Test
  @DisplayName("동시에 같은 방·회원 연결을 저장해도 한 건만 남는다")
  void allowsOnlyOneConcurrentInsert() throws Exception {
    migrate("7");
    seed();
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> raceInsert(ready, start));
      var second = executor.submit(() -> raceInsert(ready, start));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder("INSERTED", "23505");
    } finally {
      start.countDown();
    }
    try (var connection = connect();
        var statement = connection.createStatement();
        var result = statement.executeQuery("select count(*) from room_memberships")) {
      result.next();
      assertThat(result.getInt(1)).isOne();
    }
  }

  private String raceInsert(CountDownLatch ready, CountDownLatch start) throws Exception {
    try (var connection = connect();
        var statement =
            connection.prepareStatement(
                "insert into room_memberships(room_id,user_id,status,created_at,updated_at) values(1,2,'ACTIVE',now(),now())")) {
      ready.countDown();
      if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
      try {
        statement.executeUpdate();
        return "INSERTED";
      } catch (SQLException exception) {
        return exception.getSQLState();
      }
    }
  }

  private void migrate(String target) {
    flyway(target).migrate();
  }

  private Flyway flyway(String target) {
    return Flyway.configure()
        .dataSource(url, username, password)
        .schemas(schema)
        .defaultSchema(schema)
        .createSchemas(true)
        .cleanDisabled(true)
        .locations("classpath:db/migration")
        .target(target)
        .load();
  }

  private Connection connect() throws SQLException {
    Connection connection = DriverManager.getConnection(url, username, password);
    connection.setSchema(schema);
    return connection;
  }

  private void seed() throws SQLException {
    execute(
        "insert into users(id,uuid,display_name,status,created_at,updated_at) values"
            + "(1,gen_random_uuid(),'host','ACTIVE',now(),now()),"
            + "(2,gen_random_uuid(),'guest','ACTIVE',now(),now())");
    execute(
        "insert into rooms(id,host_user_id,selected_reward_preset_id,status,result_state,created_at) "
            + "select 1,1,min(id),'OPEN','NOT_READY',now() from reward_presets");
  }

  private void insert(long roomId, long userId, String status) throws SQLException {
    try (var connection = connect();
        var statement =
            connection.prepareStatement(
                "insert into room_memberships(room_id,user_id,status,created_at,updated_at) values(?,?,?,now(),now())")) {
      statement.setLong(1, roomId);
      statement.setLong(2, userId);
      statement.setString(3, status);
      statement.executeUpdate();
    }
  }

  private void execute(String sql) throws SQLException {
    try (var connection = connect();
        var statement = connection.createStatement()) {
      statement.executeUpdate(sql);
    }
  }

  private void assertSqlState(SqlAction action, String state) {
    assertThatThrownBy(action::run)
        .isInstanceOfSatisfying(
            SQLException.class, exception -> assertThat(exception.getSQLState()).isEqualTo(state));
  }

  private interface SqlAction {
    void run() throws SQLException;
  }
}

package org.kirikick.api.publication.repository;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.kirikick.api.common.infra.DbTimeSource;
import org.springframework.jdbc.core.simple.JdbcClient;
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
}

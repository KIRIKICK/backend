package org.kirikick.api.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.kirikick.api.ApiApplication;

class ProductArtifactIsolationTest {

  @Test
  @DisplayName("제품 main은 승인된 출제 매핑만 포함하고 스파이크와 시험 Q 타입은 제외한다")
  void mainClassesContainOnlyApprovedPublicationTypes() throws Exception {
    Path mainClasses = mainClasses();
    Path api = Path.of("org/kirikick/api");
    List<Path> publicationPackages =
        List.of("game", "publication", "question", "reward", "room", "roommembership").stream()
            .map(api::resolve)
            .toList();
    List<Path> approved =
        List.of(
                "game/domain/Choice.class",
                "game/domain/Game.class",
                "game/domain/QChoice.class",
                "game/domain/QGame.class",
                "game/domain/exception/GameErrorCode.class",
                "game/repository/ChoiceRepository.class",
                "game/repository/GameRepository.class",
                "publication/controller/PublicationController.class",
                "publication/controller/PublicationExceptionHandler.class",
                "publication/controller/PublicationExceptionHandler$1.class",
                "publication/controller/dto/NkCreateRequest.class",
                "publication/controller/dto/NkKickAddRequest.class",
                "publication/controller/dto/NkCreateResponse.class",
                "publication/controller/model/PublicationHttpErrorCodes.class",
                "publication/domain/PublicationIdempotencyRecord.class",
                "publication/domain/PublicationInput.class",
                "publication/domain/PublicationKind.class",
                "publication/domain/PublicationRequestKey.class",
                "publication/domain/exception/PublicationErrorCode.class",
                "publication/infra/PublicationCommitObserver.class",
                "publication/infra/PublicationDataSource.class",
                "publication/infra/exception/PublicationCommitOutcomeUnknownException.class",
                "publication/infra/model/PostgresBackendError.class",
                "publication/infra/model/PublicationCommitScope.class",
                "publication/infra/model/PublicationCommitSnapshot.class",
                "publication/repository/PublicationIdempotencyRepository.class",
                "publication/repository/PublicationIdempotencyRepository$1.class",
                "publication/repository/PublicationInputJsonConverter.class",
                "publication/repository/model/ExistingReservation.class",
                "publication/repository/model/LockedReservation.class",
                "publication/repository/model/PublicationClaim.class",
                "publication/repository/model/PublicationReplay.class",
                "publication/repository/model/PublicationReservation.class",
                "publication/repository/model/PublicationSweepCandidate.class",
                "publication/repository/model/PublicationSweepLock.class",
                "publication/service/AddKickToRoomService.class",
                "publication/service/OpenRoomService.class",
                "publication/service/PublicationResult.class",
                "publication/service/PublicationIdempotencySweepService.class",
                "publication/service/model/PublicationSweepCursor.class",
                "publication/service/model/PublicationSweepStatus.class",
                "publication/service/model/PublicationSweepStage.class",
                "publication/service/model/PublicationSweepResult.class",
                "publication/service/model/PublicationSweepCommitted.class",
                "publication/service/model/PublicationSweepStats.class",
                "publication/service/model/PublicationSweepFailed.class",
                "publication/service/model/PublicationSweepProgress.class",
                "publication/service/exception/AddKickOutcomeUnknownException.class",
                "publication/service/exception/InvalidPublicationSweepLimitsException.class",
                "publication/service/exception/PublicationSweepTransactionAlreadyActiveException.class",
                "publication/service/exception/UnexpectedPublicationSweepDeleteCountException.class",
                "publication/service/model/PublicationWindow.class",
                "question/domain/QQuestionPreset.class",
                "question/domain/QQuestionPresetChoice.class",
                "question/domain/QuestionPreset.class",
                "question/domain/QuestionPresetChoice.class",
                "question/repository/QuestionPresetChoiceRepository.class",
                "question/repository/QuestionPresetRepository.class",
                "reward/domain/QRewardPreset.class",
                "reward/domain/RewardPreset.class",
                "reward/repository/RewardPresetRepository.class",
                "room/domain/QRoom.class",
                "room/domain/Room.class",
                "room/domain/RoomResultState.class",
                "room/domain/RoomStatus.class",
                "room/domain/exception/RoomErrorCode.class",
                "room/repository/RoomRepository.class",
                "room/repository/projection/PublicationState.class",
                "room/repository/projection/RoomState.class",
                "roommembership/domain/RoomMembership.class",
                "roommembership/domain/QRoomMembership.class",
                "roommembership/domain/RoomMembershipStatus.class",
                "roommembership/repository/RoomMembershipRepository.class")
            .stream()
            .map(api::resolve)
            .toList();
    try (var files = Files.walk(mainClasses)) {
      var classes = files.filter(Files::isRegularFile).map(mainClasses::relativize).toList();
      assertThat(classes)
          .noneMatch(path ->
              path.startsWith(api.resolve("spike"))
                  || path.startsWith(Path.of("org/kirikick/spike")));
      assertThat(
              classes.stream()
                  .filter(path -> publicationPackages.stream().anyMatch(path::startsWith)))
          .containsExactlyInAnyOrderElementsOf(approved);
    }
  }

  @Test
  @DisplayName("기본 Flyway 위치에는 제품 V1~V7만 있고 스파이크 마이그레이션은 없다")
  void defaultMigrationLocationContainsOnlyProductMigrations() throws Exception {
    var locations = ApiApplication.class.getClassLoader().getResources("db/migration");
    assertThat(locations.hasMoreElements()).isTrue();
    while (locations.hasMoreElements()) {
      try (var files = Files.list(Path.of(locations.nextElement().toURI()))) {
        assertThat(files.map(path -> path.getFileName().toString()))
            .containsExactlyInAnyOrder(
                "V1__create_users_and_oauth_identities.sql",
                "V2__create_signup_applications.sql",
                "V3__create_question_room_game_core.sql",
                "V4__create_publication_idempotency.sql",
                "V5__add_publication_claim_identity.sql",
                "V6__seed_mvp_presets.sql",
                "V7__create_room_memberships.sql");
                "V7__index_publication_idempotency_sweep_candidates.sql");
      }
    }
  }

  private Path mainClasses() throws URISyntaxException {
    return Path.of(
        ApiApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
  }
}

package org.kirikick.api.publication.service;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.kirikick.api.common.exception.DomainException;
import org.kirikick.api.common.infra.DbTimeSource;
import org.kirikick.api.publication.domain.exception.PublicationErrorCode;
import org.kirikick.api.publication.repository.PublicationIdempotencyRepository;
import org.kirikick.api.publication.service.exception.InvalidPublicationSweepLimitsException;
import org.kirikick.api.publication.service.exception.PublicationSweepTransactionAlreadyActiveException;
import org.kirikick.api.publication.service.exception.UnexpectedPublicationSweepDeleteCountException;
import org.kirikick.api.publication.service.model.PublicationSweepCursor;
import org.kirikick.api.publication.service.model.PublicationSweepFailed;
import org.kirikick.api.publication.service.model.PublicationSweepProgress;
import org.kirikick.api.publication.service.model.PublicationSweepResult;
import org.kirikick.api.publication.service.model.PublicationSweepStage;
import org.kirikick.api.publication.service.model.PublicationSweepStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
@Slf4j
public class PublicationIdempotencySweepService {
  private final PublicationIdempotencyRepository records;
  private final DbTimeSource clock;
  private final PlatformTransactionManager transactions;

  public PublicationSweepResult sweep(
      int candidateLimit, int deleteLimit, @Nullable PublicationSweepCursor cursor) {
    if (candidateLimit <= 0 || deleteLimit <= 0 || deleteLimit > candidateLimit) {
      throw new InvalidPublicationSweepLimitsException();
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new PublicationSweepTransactionAlreadyActiveException();
    }
    var template = new TransactionTemplate(transactions);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    var callbackCompleted = new AtomicBoolean();
    PublicationSweepProgress progress;
    try {
      progress =
          Objects.requireNonNull(
              template.execute(status -> {
                var work = sweepInTransaction(candidateLimit, deleteLimit, cursor);
                callbackCompleted.set(true);
                return work;
              }),
              "Missing sweep progress");
    } catch (RuntimeException failure) {
      var result =
          callbackCompleted.get()
              ? new PublicationSweepFailed(
                  PublicationSweepStatus.COMMIT_UNCONFIRMED,
                  PublicationSweepStage.COMMIT_OR_COMPLETION,
                  candidateLimit,
                  deleteLimit)
              : new PublicationSweepFailed(
                  PublicationSweepStatus.BATCH_FAILED,
                  PublicationSweepStage.WORK,
                  candidateLimit,
                  deleteLimit);
      log.warn(
          "publication_sweep status={} stage={} candidateLimit={} deleteLimit={}",
          result.status(),
          result.stage(),
          candidateLimit,
          deleteLimit);
      return result;
    }
    var result = progress.toCommitted(candidateLimit, deleteLimit);
    log.info(
        "publication_sweep status={} candidateLimit={} deleteLimit={} stats={} committedDeleted={}",
        result.status(),
        result.candidateLimit(),
        result.deleteLimit(),
        result.stats(),
        result.committedDeleted());
    return result;
  }

  private PublicationSweepProgress sweepInTransaction(
      int candidateLimit, int deleteLimit, @Nullable PublicationSweepCursor cursor) {
    Instant cutoff = cursor == null ? clock.readCurrentTime() : cursor.scanCutoff();
    var candidates =
        records.findSweepCandidates(
            cutoff,
            cursor == null ? null : cursor.recordExpiresAt(),
            cursor == null ? 0 : cursor.userId(),
            cursor == null ? null : cursor.requestKey(),
            candidateLimit);
    var progress = new PublicationSweepProgress(candidates.size());
    for (var candidate : candidates) {
      if (progress.getDeleted() == deleteLimit) {
        break;
      }
      progress.recordInspection(
          new PublicationSweepCursor(
              cutoff, candidate.recordExpiresAt(), candidate.userId(), candidate.requestKey()));
      var locked = records.lockForSweep(candidate);
      if (locked.isEmpty()) {
        progress.recordUnacquiredOrMissing();
        continue;
      }
      progress.recordAcquisition();
      if (!locked.get().sameGeneration()) {
        progress.recordStaleGeneration();
        continue;
      }
      Instant storedExpiry;
      try {
        storedExpiry = records.requireCompletedRecordExpiresAt(locked.get().row());
      } catch (DomainException failure) {
        if (failure.getErrorCode() != PublicationErrorCode.UNREADABLE_PUBLICATION_RECORD) {
          throw failure;
        }
        progress.recordUnreadableOrInconsistent();
        continue;
      }
      if (clock.readCurrentTime().isBefore(storedExpiry)) {
        progress.recordNotExpiredAfterLock();
        continue;
      }
      int affectedRows = records.deleteForSweep(candidate);
      if (affectedRows == 1) {
        progress.recordDeletion();
      } else if (affectedRows == 0) {
        progress.recordDeleteNotApplied();
      } else {
        throw new UnexpectedPublicationSweepDeleteCountException();
      }
    }
    return progress;
  }
}

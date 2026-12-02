package org.kirikick.api.publication.service.model;

public record PublicationSweepStats(
    int selected,
    int inspected,
    int acquired,
    int unacquiredOrMissing,
    int staleGeneration,
    int unreadableOrInconsistent,
    int notExpiredAfterLock,
    int deleteNotApplied) {}

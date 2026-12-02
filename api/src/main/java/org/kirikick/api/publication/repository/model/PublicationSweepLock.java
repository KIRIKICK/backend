package org.kirikick.api.publication.repository.model;

public record PublicationSweepLock(ExistingReservation row, boolean sameGeneration) {}

package org.kirikick.api.roommembership.repository;

import java.util.Optional;
import org.kirikick.api.roommembership.domain.RoomMembership;
import org.kirikick.api.roommembership.domain.RoomMembershipStatus;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RoomMembershipRepository extends JpaRepository<RoomMembership, Long> {

  Optional<RoomMembership> findByRoomIdAndUserId(Long roomId, Long userId);

  boolean existsByRoomIdAndUserIdAndStatus(Long roomId, Long userId, RoomMembershipStatus status);
}

package org.kirikick.api.roommembership.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.kirikick.api.common.entity.BaseTimeEntity;
import org.kirikick.api.room.domain.Room;
import org.kirikick.api.user.domain.User;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(
    name = "room_memberships",
    uniqueConstraints =
        @UniqueConstraint(
            name = "uk_room_memberships_room_user",
            columnNames = {"room_id", "user_id"}))
public class RoomMembership extends BaseTimeEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(
      name = "room_id",
      nullable = false,
      updatable = false,
      foreignKey = @ForeignKey(name = "fk_room_memberships_room"))
  private Room room;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(
      name = "user_id",
      nullable = false,
      updatable = false,
      foreignKey = @ForeignKey(name = "fk_room_memberships_user"))
  private User user;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private RoomMembershipStatus status;

  public static RoomMembership join(Room room, User user) {
    RoomMembership membership = new RoomMembership();
    membership.room = Objects.requireNonNull(room);
    membership.user = Objects.requireNonNull(user);
    membership.status = RoomMembershipStatus.ACTIVE;
    return membership;
  }

  public void leave() {
    if (status == RoomMembershipStatus.ACTIVE) {
      status = RoomMembershipStatus.LEFT;
    }
  }

  public void kick() {
    if (status == RoomMembershipStatus.ACTIVE) {
      status = RoomMembershipStatus.KICKED;
    }
  }
}

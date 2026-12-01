package org.kirikick.api.roommembership.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.kirikick.api.room.domain.Room;
import org.kirikick.api.user.domain.User;

class RoomMembershipTest {

  @Test
  @DisplayName("새 참여 연결은 원본 방·회원 참조와 현재 참여 상태를 갖는다")
  void joinsUsingRoomAndUserReferences() {
    Room room = mock(Room.class);
    User user = mock(User.class);
    RoomMembership membership = RoomMembership.join(room, user);

    assertThat(membership.getRoom()).isSameAs(room);
    assertThat(membership.getUser()).isSameAs(user);
    assertThat(membership.getStatus()).isEqualTo(RoomMembershipStatus.ACTIVE);
  }

  @Test
  @DisplayName("방 또는 회원 참조가 없으면 참여 연결을 만들지 못한다")
  void rejectsMissingReferences() {
    assertThatNullPointerException().isThrownBy(() -> RoomMembership.join(null, mock(User.class)));
    assertThatNullPointerException().isThrownBy(() -> RoomMembership.join(mock(Room.class), null));
  }

  @Test
  @DisplayName("이탈한 연결은 반복 호출로 복구되거나 강퇴로 덮어써지지 않는다")
  void preservesTheFirstDepartureState() {
    RoomMembership membership = RoomMembership.join(mock(Room.class), mock(User.class));
    membership.leave();
    membership.leave();
    membership.kick();

    assertThat(membership.getStatus()).isEqualTo(RoomMembershipStatus.LEFT);
  }

  @Test
  @DisplayName("강퇴된 연결은 반복 호출이나 나가기 호출로 복구되지 않는다")
  void preservesTheKickedState() {
    RoomMembership membership = RoomMembership.join(mock(Room.class), mock(User.class));
    membership.kick();
    membership.kick();
    membership.leave();

    assertThat(membership.getStatus()).isEqualTo(RoomMembershipStatus.KICKED);
  }
}

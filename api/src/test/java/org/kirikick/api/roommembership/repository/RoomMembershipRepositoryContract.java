package org.kirikick.api.roommembership.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.kirikick.api.reward.domain.RewardPreset;
import org.kirikick.api.room.domain.Room;
import org.kirikick.api.roommembership.domain.RoomMembership;
import org.kirikick.api.roommembership.domain.RoomMembershipStatus;
import org.kirikick.api.user.domain.User;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

@Transactional
abstract class RoomMembershipRepositoryContract {

  @Autowired private EntityManager entityManager;
  @Autowired private RoomMembershipRepository memberships;

  private Room room;
  private User member;

  @BeforeEach
  void prepareFixture() {
    User host = User.create("host", null);
    member = User.create("member", null);
    entityManager.persist(host);
    entityManager.persist(member);
    entityManager
        .createNativeQuery(
            "insert into reward_presets(id, title, description) values (87002, 'fixture', 'fixture')")
        .executeUpdate();
    room = Room.prepare(host, entityManager.getReference(RewardPreset.class, 87002L));
    entityManager.persist(room);
  }

  @Test
  @DisplayName("방·회원 연결과 현재 참여 상태를 저장하고 다시 조회한다")
  void persistsAndFindsTheMembership() {
    memberships.saveAndFlush(RoomMembership.join(room, member));
    entityManager.clear();

    RoomMembership reloaded =
        memberships.findByRoomIdAndUserId(room.getId(), member.getId()).orElseThrow();
    assertThat(reloaded.getRoom().getId()).isEqualTo(room.getId());
    assertThat(reloaded.getUser().getId()).isEqualTo(member.getId());
    assertThat(reloaded.getStatus()).isEqualTo(RoomMembershipStatus.ACTIVE);
    assertThat(reloaded.getCreatedAt()).isNotNull();
    assertThat(reloaded.getUpdatedAt()).isNotNull();
    assertThat(
            memberships.existsByRoomIdAndUserIdAndStatus(
                room.getId(), member.getId(), RoomMembershipStatus.ACTIVE))
        .isTrue();
    assertThat(memberships.findByRoomIdAndUserId(room.getId(), -1L)).isEmpty();
  }

  @Test
  @DisplayName("이탈한 연결은 보존하지만 현재 참여 여부에서는 제외한다")
  void excludesALeftMemberFromActiveMembership() {
    RoomMembership membership = memberships.saveAndFlush(RoomMembership.join(room, member));
    membership.leave();
    memberships.flush();
    entityManager.clear();

    assertThat(
            memberships.existsByRoomIdAndUserIdAndStatus(
                room.getId(), member.getId(), RoomMembershipStatus.ACTIVE))
        .isFalse();
    assertThat(memberships.findByRoomIdAndUserId(room.getId(), member.getId()))
        .hasValueSatisfying(
            stored -> assertThat(stored.getStatus()).isEqualTo(RoomMembershipStatus.LEFT));
  }

  @Test
  @DisplayName("강퇴된 연결은 현재 참여 여부에서 제외한다")
  void excludesAKickedMemberFromActiveMembership() {
    RoomMembership membership = memberships.saveAndFlush(RoomMembership.join(room, member));
    membership.kick();
    memberships.flush();
    entityManager.clear();

    assertThat(
            memberships.existsByRoomIdAndUserIdAndStatus(
                room.getId(), member.getId(), RoomMembershipStatus.ACTIVE))
        .isFalse();
    assertThat(memberships.findByRoomIdAndUserId(room.getId(), member.getId()))
        .hasValueSatisfying(
            stored -> assertThat(stored.getStatus()).isEqualTo(RoomMembershipStatus.KICKED));
  }

  @Test
  @DisplayName("같은 방·회원 연결의 중복 저장은 DB 유일 제약으로 거절한다")
  void rejectsDuplicateMemberships() {
    memberships.saveAndFlush(RoomMembership.join(room, member));

    assertThatThrownBy(() -> memberships.saveAndFlush(RoomMembership.join(room, member)))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}

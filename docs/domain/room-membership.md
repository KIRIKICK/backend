# 방–회원 참여 매핑 저장 계약 (#82)

홈 조회 #73과 내 방 목록 #74가 사용자의 현재 소속 방을 확인하기 위한 저장 기반이다.
기준은 #76이 병합된 main `846cafb`다. 이름·사진 등 사용자 정보의 스냅샷은 저장하지 않는다.

## 모델과 스키마

`room_memberships`는 내부 ID, 방 FK, 회원 FK, 참여 상태와 생성·수정 시각을 저장한다.
`(room_id, user_id)`는 유일하며 참조 대상은 지연 로딩한다. FK 대상의 삭제는 RESTRICT다.
`(user_id, status, room_id)` 인덱스는 현재 소속 방 조회에 사용한다.

- ACTIVE: 현재 참여 연결. 조회 권한 판단에 사용하는 상태다.
- LEFT: 이탈한 연결. 현재 소속 방 조회에서 제외한다.
- KICKED: 강퇴된 연결. 현재 소속 방 조회에서 제외한다.

이는 회원 계정의 ACTIVE·WITHDRAWN·SUSPENDED·BANNED 상태와 별개다.
회원 인증·계정 활성 여부는 기존 인증 체인이 판정하고, 이 매핑은 개별 방의 소속 여부를 표현한다.

새 연결은 ACTIVE다. ACTIVE에서 이탈·강퇴할 수 있고, 반복 호출은 기존 비활성 상태를 바꾸지 않는다.
이 저장 모델은 비활성 연결을 자동 복구하거나 삭제하지 않는다. 재입장 허용·차단 해제 정책과 그 API는
별도 입장·운영 유스케이스의 책임이며 이번 구현으로 영구 차단 정책을 확정하지 않는다.

방장 권한은 기존 `rooms.host_user_id`로 판단한다. 방장용 참여 행을 반드시 생성하거나 기존 방장을
일괄 backfill하지 않는다. 방장 자신을 GUEST로 중복 노출하지 않는 처리는 조회 유스케이스에서 담당한다.

## 범위

- 포함: 엔티티, Repository, V7 제품 마이그레이션, 저장·전이·유일성·FK 검증.
- 후속: #73/#74가 실제 ACTIVE 연결을 이용하는 조회 및 초대/입장 유스케이스의 연결 생성.
- 제외: 입장·나가기·강퇴 HTTP API, 초대·재입장·차단 해제 정책, 회원 스냅샷, 운영 DB 적용.

V1~V6는 수정하지 않는다. V7은 기존 회원·방·프리셋 데이터를 변경하지 않고 새 테이블만 만든다.
새 엔티티는 `roommembership.domain`에 두어 버전을 고정한 출제 fixture의 엔티티·저장소 범위와 분리했다.
전체 제품 저장소를 등록하는 HTTP·타임존 테스트는 엔티티 스캔에도 RoomMembership을 포함한다.
최신 제품 스키마로 실행하는 HTTP 테스트의 마이그레이션 이력은 V1~V7을 검증한다.

## 검증

JDK 21·Gradle 8.14.8에서 제품·전체 테스트 소스를 컴파일했다.

- 도메인 4건, H2 저장소 4건, 제품 산출물 격리 2건, 아키텍처 5건: 15건 통과.
- 엔티티·저장소 등록 호환성 회귀 검사 4건은 실제 HTTP·타임존 테스트의 EntityScan 선언을 사용한다.
  수정 전에는 모두 `Not a managed type: RoomMembership`로 실패하여 Windows 전체 빌드의
  컨텍스트 초기화 오류를 재현했고 수정 후 4건 모두 통과했다. 위 검사와 합계 19건이다.
  H2는 이 등록 경계만 검증하며 PostgreSQL 실행을 대체하지 않는다.
- Spotless 검사 통과. SpotBugs 및 XML 검사: 입력 158개, 경고·분석 오류·누락 클래스 0건.
- PostgreSQL Repository 계약과 V6→V7 업그레이드·Hibernate validate·FK/CHECK·동시 중복 INSERT
  테스트를 작성했다. Docker가 없는 작업 환경에서는 실행하지 못했다.
- H2 검증은 PostgreSQL 계약 검증이나 전체 build를 대체하지 않는다.

Docker가 실행 중인 backend 루트에서 다음을 실행한다.

```powershell
.\gradlew.bat spotlessCheck :api:test --tests "org.kirikick.api.roommembership.*" --no-daemon
.\gradlew.bat build :api:spotbugsMain --no-daemon
```

입장 API가 이 모델을 저장하는 연결과 조회 API의 실제 연동 전에는 #73/#74를 완료 처리하지 않는다.

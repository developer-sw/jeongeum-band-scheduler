# REST API 설계

> **V14 검토 후보** users/{id}/withdraw의 선택 reason은 MEMBER_REQUEST 또는 ADMIN_DECISION, teams/{id}/disband는 ADMIN_DECISION만 받는다. 일반 예약 취소는 사유를 받지 않는다. 탈퇴자 loginId는 null, 표시명과 명단명은 탈퇴 회원이다. 종료 명단·역할 변경은 거절한다. 보호된 브라우저 요청의 X-Jeongeum-Actor가 현재 회원과 다르면 SESSION_CHANGED로 거절한다. 기존 세션과 CSRF 검사를 그대로 적용한다. [탈퇴 개인정보 처리](WITHDRAWAL_PRIVACY.md)에 적용 조건과 제한을 정리했다. 아래 과거 기록과 충돌하면 이 후보의 설명을 우선한다. 운영 반영 전이다.

> V14에서 과거 탈퇴자의 명단 개명·계정 역할 변경은 409 MEMBER_ALREADY_WITHDRAWN으로 거절한다. 회원 및 명단의 역할은 MEMBER로 표시한다. 초대 목록에 recipientWithdrawn(boolean)을 추가한다. 팀 응답의 members[].withdrawn이 true이면 이름은 ‘탈퇴 회원’, userId는 null, 역할은 MEMBER다. 과거 소속이 활성으로 남은 예외도 팀장으로 지정할 수 없다. 수신자가 탈퇴했으면 ‘탈퇴 회원’, 그 외 사용·회수·만료 건은 ‘종료된 초대’로 표시한다. 일반 초대 자동 정리 설정과 관계없이 활성 전체 관리자의 탈퇴 확정은 같은 거래에서 자격과 귀속 정보를 정리하고 200 WITHDRAWN을 반환한다. 마지막 활성 전체 관리자는 409 LAST_GLOBAL_ADMIN으로 보호한다. 소유를 입증하지 못한 Push 등록은 409 PUSH_PROOF_REQUIRED다. X-Jeongeum-Actor는 선택 헤더이며 이미 계정을 확인한 새 화면은 me·csrf 준비에도 이를 보낸다. 현재 회원이 없거나 다르면 401 SESSION_CHANGED다. 본래 CSRF·권한 검사는 따로 유지한다. 응답 형식과 구 클라이언트의 과거 사유 재시도는 혼용하지 않는다.

갱신일: 2026-10-13 / 기준 시간대: `Asia/Seoul` / 기본 경로: `/api/v1`

2026-11-04 후속 계약: 하루 22블록과 선택 날짜의 간단한 예약 요약을 구현하고 로컬 격리 검증을 완료했다. 새 V13의 실제 DB 적용·새 운영 배포는 미실행이며 [전일 시간·달력 요약](FULL_DAY_BOOKING_CALENDAR.md)의 상태를 따른다. API 경로·JSON 구조·31일 범위·권한·개인별/팀별 일반 60분 일일 120분 한도는 유지한다.

이 문서는 업무 기능의 설계 계약이다. 인증·초대에 가입 전 명단·계정 연결과 회원·팀·팀장·곡 관리를 추가했다. 인증 계약·검증은 [AUTHENTICATION](AUTHENTICATION.md), 명단·팀 DTO·검증은 [MEMBER_TEAM_MANAGEMENT](MEMBER_TEAM_MANAGEMENT.md), 예약 기본의 실제 DTO·재시도·검증은 [RESERVATION_FOUNDATION](RESERVATION_FOUNDATION.md), 반복 배정·날짜 개방은 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md), 구현한 단건 예약 PATCH는 [RESERVATION_CHANGES](RESERVATION_CHANGES.md)를 따른다. 교환 요청·후보·승인은 [RESERVATION_EXCHANGES](RESERVATION_EXCHANGES.md), 관리자 악기 고장 등록·복구·이력은 [INSTRUMENT_FAULTS](INSTRUMENT_FAULTS.md)를 따른다. 공지·사이트 내 알림함의 구현 계약은 [NOTICES_NOTIFICATIONS](NOTICES_NOTIFICATIONS.md)를 따른다. batch·Push API와 OpenAPI 산출물은 후속 단계의 설계 계약이며 현재 제공하는 API와 구분한다. 사용자 정책은 [PROJECT_CONTEXT](PROJECT_CONTEXT.md)와 [RESERVATION_RULES](RESERVATION_RULES.md), 저장 모델은 [ERD](ERD.md)를 따른다.

Health는 실제 DB 상태에 따라 `200`/`503`과 `data.status=UP`/`DOWN`을 반환한다. CSRF는 `data.headerName=X-CSRF-TOKEN`, `data.token`을 반환한다. 두 응답은 공통 `meta`와 `Cache-Control: no-store`를 사용한다. 초기 보안 계층의 CSRF 누락·위조는 `403 CSRF_INVALID`, 미인증 보호 API 접근은 `401 AUTHENTICATION_REQUIRED`다.

## 1. 공통 계약

- JSON 요청·응답을 사용한다. 날짜는 `YYYY-MM-DD`, 시각은 offset이 있는 ISO 8601 문자열이다.
- 외부 식별자는 불투명한 문자열로 취급한다. DB bigint ID는 JSON 문자열로 전달하는 안이며, 예제의 이름형 ID는 실제 값이 아닌 자리표시자다.
- 날짜·한도·개방 범위는 서버의 서울 날짜로 계산한다. timestamp의 UTC 날짜를 예약일로 사용하지 않는다.
- 블록 코드는 B01~B22다. 기존 B01~B10의 시각·의미는 보존하고 B11~B22는 00:00~12:00의 60분 블록이다. 00:00~18:00은 총 18개 60분, 18:00~24:00은 기존 4개 90분이다. 시작·종료·기간을 클라이언트 입력으로 받지 않는다. 정확한 시간 매핑과 시간순은 [예약 규칙](RESERVATION_RULES.md#2-운영-시간과-고정-블록)을 따른다.
- 악기 코드는 `VOCAL`, `KEYBOARD`, `ELECTRIC_GUITAR`, `BASS`, `DRUMS`, `ACOUSTIC_GUITAR`를 제안한다. 표시명은 각각 보컬·건반·일렉기타·베이스·드럼·통기타다.
- 인증은 서버 세션 쿠키다. 프론트와 API는 같은 origin의 `/api` 경로로 연결한다.
- 로그인은 마지막 접속 후 90일 동안 유지하고 인증 요청 때 서버 세션·쿠키 만료를 연장한다. `SESSION`은 영속 HttpOnly 쿠키이며 로그아웃·비활성·탈퇴와 만료 시 접근을 해제한다. 요청·응답 JSON 형식이나 별도 갱신 API는 추가하지 않는다. 자세한 계약은 [AUTHENTICATION](AUTHENTICATION.md)을 따른다.
- 상태 변경 요청은 CSRF token을 요구한다. 공개 가입·로그인에도 Spring Security 설정과 일치하는 CSRF 흐름을 적용한다.
- 실행자·개인 주체·알림함 소유자·구독 소유자는 인증 정보에서 결정한다. 요청의 임의 `userId`를 신뢰하지 않는다.
- 예약 변경·취소에는 예약의 `expectedVersion`, 교환 승인·거절·악기 배분에는 요청의 `expectedVersion`을 사용한다. 교환 항목에는 원본 예약 버전도 따로 저장한다. 서버가 잠금 후 현재 값과 비교한다.
- 상태 변경의 기술 권고안은 `Idempotency-Key`다. 이번 예약 생성·취소는 16~128자 공백 없는 출력 가능한 ASCII 헤더를 필수로 사용한다. 실행자·경로·정규화한 본문 fingerprint를 검증하여 재시도는 새 작업 없이 기존 예약 ID의 현재 상태를 반환한다. 현재 조회·조작 권한은 재검증하고 다른 본문·경로로 같은 키를 재사용하면 거절한다. 실패는 키를 성공 처리하지 않으며 이번 단계에서는 시간 경과에 따른 키 삭제·재사용을 허용하지 않는다. 이것이 업무 충돌 검사를 대체하지 않는다.
- 목록은 cursor pagination을 제안한다. 프론트의 편의용 `allowedActions`도 서버 권한 검증을 대체하지 않는다.

일반 성공은 `200`, 생성은 `201`, 본문이 필요 없는 삭제·해제는 `204`다.

```json
{
  "data": {},
  "meta": {
    "serverTime": "2026-10-30T14:10:00+09:00",
    "timeZone": "Asia/Seoul"
  }
}
```

기존 초대 목록은 `data.items`, `meta.nextCursor`를 사용한다. 이번 명단·회원·팀·곡 목록은 약 45명 규모에 맞춰 `data` 배열 전체를 반환하며 임의 개수로 자르지 않는다. 다른 후속 목록은 cursor 계약을 제안한다. version·곡 순서·숫자 ID에 소수가 전달되면 정수로 변환하지 않고 `400 INVALID_INPUT`으로 거절한다. 오류 계약은 다음을 제안한다.

```json
{
  "error": {
    "code": "RESERVATION_CONFLICT",
    "message": "선택한 시간에 예약이 있습니다.",
    "requestId": "request-identifier",
    "fieldErrors": [],
    "conflicts": [
      {"date": "2026-10-30", "blockCode": "B03", "instrumentCodes": ["DRUMS"]}
    ]
  }
}
```

권한이 없는 상대 회원의 정보나 민감한 운영 로그를 오류 응답에 포함하지 않는다.

| HTTP | 대표 code | 의미 |
|---|---|---|
| 400 | INVALID_INPUT, INVALID_BLOCK, INVALID_EXCHANGE_SHAPE | 입력이나 허용된 블록·교환 구조 오류 |
| 401 | AUTHENTICATION_REQUIRED, INVALID_CREDENTIALS | 미인증 또는 로그인 실패 |
| 403 | FORBIDDEN, MEMBERSHIP_REQUIRED, INACTIVE_USER, CSRF_INVALID | 현재 권한·소속·회원 상태 불충족 또는 CSRF 검증 실패 |
| 404 | RESOURCE_NOT_FOUND | 없거나 해당 사용자가 접근할 수 없는 대상 |
| 409 | RESERVATION_CONFLICT, PERSONAL_OVERLAP | 예약·악기·개인 동시간 충돌 |
| 409 | DAILY_LIMIT_EXCEEDED, ASSET_FAULTY | 최종 한도 초과, 신규 개인 배치의 고장 악기 |
| 409 | VERSION_CONFLICT, RESERVATION_STARTED, RESERVATION_FINISHED | 다른 변경 또는 처리 가능 시점 초과 |
| 409 | EXCHANGE_EXPIRED, EXCHANGE_INVALIDATED, ASSIGNMENT_CONFLICT | 교환 만료·무효화, 고정 배정 충돌 |
| 409 | DATE_NOT_OPEN, IDEMPOTENCY_KEY_REUSED, LOGIN_ID_TAKEN, INVITATION_ALREADY_USED | 현재 예약 범위 밖, 재시도 키 오용, 로그인 ID 중복, 사용한 초대 해지·재발급 거부 |
| 410 | INVITATION_UNAVAILABLE | 사용·해지·만료된 초대 |
| 429 | TOO_MANY_REQUESTS | 인증·초대 등 보안 목적 요청 제한 |
| 409 | ROSTER_ALREADY_LINKED, ACCOUNT_ALREADY_LINKED | 명단 또는 계정이 이미 연결됨 |
| 409 | MEMBERSHIP_ALREADY_EXISTS, INVITATION_ALREADY_EXISTS | 같은 팀의 활성 소속 또는 같은 명단의 미해지 초대 중복 |
| 409 | LAST_GLOBAL_ADMIN | 마지막 활성 전체 관리자 강등 거절 |

보안 목적 요청 제한은 하루 예약 한도를 새로 추가하는 정책이 아니다.

## 2. 인증과 초대

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /auth/csrf | 공개 | 현재 세션의 CSRF header 이름과 token 제공 |
| POST /auth/login | 공개 + CSRF | 로그인 ID·비밀번호, 실패는 일관된 오류 |
| POST /auth/logout | 활성 회원 + CSRF | 현재 세션 무효화, 해당 기기 Push 연결 정리는 기술 제안 |
| GET /auth/me | 활성 회원 | 본인 프로필·전역 역할·활성 팀 소속·팀장 정보 |
| POST /auth/invitations/inspect | 공개 + CSRF | 본문의 초대 token 유효성 확인, 다른 회원 정보 제외 |
| POST /auth/register | 공개 + CSRF | 초대 token·로그인 ID·비밀번호·표시 이름, 사용 처리와 회원 생성 원자화 |
| POST /invitations | 전체 관리자 | 명단 고유 ID에 개인 초대 연결, 만료 시각·관리용 이름 기록 |
| GET /invitations | 전체 관리자 | 사용·만료·해지 상태, 원문 token을 다시 노출하지 않음 |
| DELETE /invitations/{id} | 전체 관리자 | 아직 사용하지 않은 초대 해지 |

가입 입력은 기술 제안이다. 승인된 인증 기능 구현에서는 loginId·password·displayName을 사용한다. 초대·입력 설정과 실제 검증 결과는 [AUTHENTICATION](AUTHENTICATION.md)에 기록한다. 필수 이메일, SMTP, SNS 로그인, 별도 가입 승인 단계는 확정 범위에 임의로 추가하지 않는다. 초대 원문은 발급 때 한 번만 전달하고 서버에는 hash를 저장한다. token을 URL query나 접근 로그에 남기지 않는 본문 전달을 사용한다.

이번 명단 연결 확장에서 초대 요청은 `rosterEntryId`를 사용한다. 이름만 받는 기존 요청은 새 명단을 한 항목 생성하는 호환 경로이며 기존 명단의 이름으로 검색·합치지 않는다. 재발급은 기존 초대의 명단 ID를 유지하고 다른 명단으로 변경하는 요청을 거절한다. 이미 계정이 연결된 명단에는 가입용 초대를 만들 수 없다. 공개 초대 확인은 만료 시각만 반환하며 명단 이름·팀 소속·역할은 노출하지 않는다.

재발급은 생성 요청의 선택적 `replacesInvitationId`로 기존 미사용 초대를 지정해 해지와 새 발급을 원자화한다. 대상 이름 일치만으로 다른 초대를 해지하지 않는다. 회원·초대 ID는 문자열로 전달한다. 가입은 `201` 회원 응답이며 자동 로그인하지 않는다. `GET /auth/me`의 `teamMemberships`는 팀 기능 구현 전에는 빈 목록이다. 공개 초대 확인은 본문의 `token`만 받고 유효한 초대의 `expiresAt`만 반환한다.

비밀번호 hash나 세션 secret을 응답하지 않는다. 최초 전체 관리자 계정은 공개 회원가입 API에서 역할을 지정해 만들지 않고 별도의 안전한 운영 초기 절차로 만든다.

## 3. 회원·팀·곡

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /roster | 전체 관리자 | 명단·연결 계정 정보, `signupGlobalRole`·`leaderTeams: [{id,name,kind}]` |
| POST /roster | 전체 관리자 | 이름으로 새 명단 생성; 이름 중복으로 기존 사람을 자동 판정하지 않음 |
| PATCH /roster/{id} | 전체 관리자 | 명단 이름 변경, version 검사 |
| PATCH /roster/{id}/signup-role | 전체 관리자 + CSRF | 미가입 명단의 `{globalRole,version}` 지정·해제, `MEMBER/GLOBAL_ADMIN`; 연결된 명단 거절 |
| POST /roster/{id}/link-account | 전체 관리자 | 기존 활성 계정 명시적 연결, 양쪽 일대일 제약, 남은 초대 해지 |
| GET /users | 전체 관리자 | 운영 회원 목록 |
| PATCH /users/{id}/role | 전체 관리자 | 전역 역할 변경·version·감사 기록, 마지막 활성 관리자 강등 거절 |
| POST /users/{id}/withdraw | 전체 관리자 + CSRF | `Idempotency-Key`·`expectedVersion`·선택 사유, 미래·진행 중 개인 예약만 취소, 존속 팀 예약 유지·모든 기기/세션 종료 |
| GET /teams | 활성 회원 | 팀 목록, 공개 필드는 최소화하는 제안 |
| POST /teams | 전체 관리자 | REGULAR/ADDITIONAL 팀 생성 |
| GET /teams/{id} | 활성 회원 | 팀 정보·곡 목록·권한별 명단 필드 |
| PATCH /teams/{id} | 전체 관리자 | 팀 이름 등 기본 정보 변경; 기존 팀 종류 전환은 범위 밖 |
| POST /teams/{id}/members | 전체 관리자 | `rosterEntryId`로 가입 전·가입 후 명단 추가, 복수 소속 허용, 같은 팀의 활성 소속 중복 거절 |
| DELETE /teams/{id}/members/{rosterEntryId} | 전체 관리자 | 명단의 소속 제거, 팀장 제거 시 후임 자동 지정 없음 |
| PUT /teams/{id}/leader | 전체 관리자 | 활성 소속 명단 중 팀장 지정, null로 지정 해제, 자동 전역 권한 부여 금지 |
| POST /teams/{id}/disband | 전체 관리자 + CSRF | `Idempotency-Key`·`expectedVersion`·선택 사유, 남은 팀 예약·반복 배정·관련 교환과 예정 알림 종료·과거 이력 보존 |
| GET /teams/{id}/songs | 활성 회원 | 팀별 곡 목록; 비소속 회원 조회 범위는 기술 제안 |
| POST /teams/{id}/songs | 전체 관리자 또는 해당 팀장 | 곡명 필수, 아티스트 선택, 표시 순서 |
| PATCH /teams/{id}/songs/{songId} | 전체 관리자 또는 해당 팀장 | 곡 내용·표시 순서 변경 |
| DELETE /teams/{id}/songs/{songId}?version=N | 전체 관리자 또는 해당 팀장 | 해당 팀의 곡 항목 삭제, version 검사 |

명단·소속·곡·역할·초대·가입 변경은 `directory_mutation_guard`를 먼저 잠그고 현재 실행자 권한·대상 명단·팀을 다시 검사한다. 팀장 지정은 연결된 활성 계정에 자기 팀 권한만 부여한다. 삭제 대상 곡이 요청 경로의 팀에 속하는지도 검증한다. 팀 상세 명단은 전체 관리자 또는 해당 팀의 활성 계정만 조회하며 다른 회원에게는 `members=[]`, `canViewMembers=false`를 반환하는 읽기 기술안을 적용한다.

명단·회원·팀·곡 GET 목록은 약 45명 규모에 맞춰 `ApiResponse`의 `data` 배열로 반환하고 임의 개수로 잘라 누락하지 않는다. 기존 초대 목록만 cursor 계약을 유지한다. 2026-10-14 탈퇴·팀 해체 정리 구현 단계의 두 POST 계약은 [MEMBER_TEAM_LIFECYCLE](MEMBER_TEAM_LIFECYCLE.md)을 따른다. V11·격리 검증과 실제 개발 DB 적용 상태는 구분한다.

2026-10-16 확정: 초대 가입은 그 명단 ID의 최신 `signupGlobalRole`만 초기 권한으로 적용한다. 공개 가입의 역할·다른 명단 ID로 권한을 바꿀 수 없다. 기본값은 `MEMBER`이며 계정 생성·명단 연결·초대 소비는 원자적이다. 수동 계정 연결은 기존 전역 권한을 보존한다. `leaderTeams`는 활성 팀/소속의 팀장이고 미가입자는 포함하되 비활성·탈퇴 계정은 제외한다. 명단 변경 응답에도 두 필드를 제공한다.

탈퇴와 팀 해체의 본문은 `{ expectedVersion, reason? }`이며 둘 다 사유를 생략할 수 있다. 사유를 보낼 때 탈퇴는 `MEMBER_REQUEST` 또는 `ADMIN_DECISION`, 팀 해체는 `ADMIN_DECISION`만 허용한다. 성공 `200`의 `data`는 문자열 `operationId`·`targetId`, 종료 `status`, 증가한 `version`과 `canceledReservations`·`invalidatedExchanges`·`endedAssignments`·`deactivatedSubscriptions`·`revokedSessions` 건수를 반환한다. 동일 실행자/키/요청은 원래 결과를 재확인하며 다른 요청으로 키를 재사용하면 `IDEMPOTENCY_KEY_REUSED`다. 현재 관리자 권한은 재확인에도 필요하다. 마지막 활성 전체 관리자 탈퇴는 기존 운영 보호와 같은 `LAST_GLOBAL_ADMIN`으로 거절한다. 예약 취소부터 최종 처리 기록까지 한 트랜잭션이며 후반 실패·timeout은 전체 rollback한다.

탈퇴 후에도 과거 예약의 주체·최초 예약자 이력을 보존한다. 탈퇴자가 만들었던 존속 팀 예약을 함께 취소하거나 새 예약자로 덮어쓰지 않는다. 본인 서비스 탈퇴 버튼은 확정된 관리 범위에 임의로 추가하지 않는다.

## 4. 일정과 악기 상태

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /schedule?from={date}&to={date} | 활성 회원 | 블록별 점유·고장·개방 상태·예약 가능 행동 |
| GET /instruments | 활성 회원 | 여섯 악기의 코드·현재 고장 정보 |
| GET /instrument-faults | 전체 관리자 | instrumentCode·beforeId·limit(기본 20, 최대 50)으로 고장·복구 이력 조회 |
| POST /instrument-faults | 전체 관리자 | 악기 고장 등록, 기존 예약 유지 |
| POST /instrument-faults/{id}/resolve | 전체 관리자 | 고장 해제와 실행자 기록 |

일정 응답은 최소한 다음을 제공한다.

- `today`, `bookableThrough`(서울 오늘+30일, 오늘 포함 31일), `serverTime`, `timeZone`
- 날짜별 `openingStatus`: 고정 배정 반영 전에는 빈 시간으로 공개하지 않는다.
- 블록별 `blockCode`, 정해진 `startsAt`·`endsAt`, `phase`, 남은 사용 가능 시간
- 팀 독점이면 팀명과 예약 상태; 개인 공유이면 악기별 점유 상태
- 악기별 고장 정보와 신규 개인 선택 가능 여부
- 본인·팀장·전체 관리자 등 현재 권한에 따른 행동 표시

V13을 반영한 일정의 `days[].blocks`는 실제 시작 시각순 22개다. 최대 포함 31일 조회의 응답 슬롯은 682개이며 코드 문자열 순으로 정렬하지 않는다. 화면에서 `이용 가능 악기 n/6` 문구를 제거해도 기존 `availableInstrumentCodes`·예약/고장·조작 가능 필드와 서버 검증은 유지한다.

PC/모바일 달력 요약은 같은 일정 응답에서 선택 날짜의 `reservations.status=CONFIRMED`만 시간순으로 추출한다. 팀명 또는 개인 악기만 보여주며 같은 시간의 개인 공유는 한 행으로 묶는다. 현재 회원의 모든 팀 소속 ID로 본인 팀만 강조하고 다른 개인의 이름·로그인 ID·연락처·예약 ID를 추가 반환/표시하지 않는다. 새 요약 API나 별도 기기별 요청을 추가하지 않는다. 준비 중·비어 있음·조회 실패 캐시를 구분하며 요약의 클릭/선택 자체로 예약을 생성하지 않는다.

조회 응답을 받은 뒤에도 실제 mutation은 현재 상태를 다시 검사한다. 예약하지 않은 미래 날짜를 조회할 수 있더라도 개방 범위 밖의 생성은 거절한다. 무인증 공개 일정은 현재 설계에 포함하지 않는다. 개인 이름 등 공개 범위는 정책 확정사항과 구분한다.

일정 조회는 오늘~오늘+30일 안의 최대 31일 구간을 제공한다. `from/to`를 생략하면 이 전체 범위를 반환한다. 예약 생성·변경과 교환 후보/참여 예약의 날짜 검증도 같은 서울 기준 마지막 날짜를 사용하며, 오늘+31일은 개방 범위 밖이다. 과거 이력은 예약 목록의 별도 날짜 구간으로 조회한다. 일정 응답 필드는 바꾸지 않고 프론트는 `today/bookableThrough`를 기준으로 선택 범위와 안내를 표시한다. 반복 배정 단계에서는 `OPEN`과 V5의 고정 반영 완료 표식을 함께 확인한다. 반영 중·실패한 날짜는 `PREPARING`이며 일반 예약을 생성할 수 없다. 상세 계약은 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md)와 [예약 기간 확장](BOOKING_WINDOW_EXPANSION.md)을 따른다.

고장 등록은 여섯 점유 행에 가짜 예약을 생성하는 동작이 아니다. 팀 예약은 고장 안내와 함께 허용한다. 고장 등록과 신규 예약의 경합은 동일 악기 잠금으로 선후를 결정한다.

고장 등록 본문은 `instrumentCode/expectedAssetVersion/description`, 복구 본문은 `expectedVersion/expectedAssetVersion/resolutionNote?`다. 사유는 1~1000자, 선택 복구 메모는 최대 1000자로 정규화하며 실행자는 인증 계정에서 결정한다. 두 쓰기는 `Idempotency-Key`, 현재 관리자 권한과 버전을 확인한다. 등록은 201, 복구는 200이며 같은 키·본문의 성공 재확인도 현재 권한을 검사한다. 이력은 `{serverTime, incidents, nextBeforeId}`이고 각 이력의 `assetVersion`은 조회 시점 현재 악기 버전이다. `INSTRUMENT_ALREADY_FAULTY`·`INSTRUMENT_FAULT_RESOLVED`·`VERSION_CONFLICT`는 409, 처리 지연은 민감 진단 없이 503 `INSTRUMENT_FAULT_TEMPORARILY_UNAVAILABLE`다. 이전 FAULTY 상태의 LEGACY 이력은 최초 등록자·시각을 새로 꾸미지 않는다. 상세 필드·잠금·실행한 검증은 [INSTRUMENT_FAULTS](INSTRUMENT_FAULTS.md)를 따른다.

## 5. 예약 생성과 조회

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| POST /reservations | 활성 회원 | 본인 개인 또는 활성 소속 팀의 예약 한 건 생성 |
| POST /reservations/batches | 활성 회원 | 연속 60분 두 건의 원자적 생성 제안 |
| GET /reservations?scope=mine | 활성 회원 | 본인·소속 팀의 예약과 이력 |
| GET /reservations/{id} | 본인·해당 팀원·전체 관리자 | 현재 권한별 상세·후속 예약 안내 |
| PATCH /reservations/{id} | 예약자·해당 팀장·전체 관리자 | 시작 전 동일 주체의 날짜·블록·개인 악기 변경 |
| POST /reservations/{id}/cancel | 예약자·해당 팀장·전체 관리자 | 시작 전·진행 중 예약 전체 취소 |

### 현재 구현: 내 공연조 일정 조회

`/my-schedule`은 기존 `GET /api/v1/reservations?scope=mine&from=YYYY-MM-DD&to=YYYY-MM-DD`를 재사용한다. 기간은 양 끝을 포함하며 한 요청 최대 31일이다. 서버는 현재 활성 회원의 개인 예약과 현재 소속 팀 예약·이력을 반환한다. 소속 팀의 예약은 생성자가 다른 팀원이어도 반환하며 전체 관리자라는 이유로 `mine` 범위에 미소속 팀을 추가하지 않는다.

프론트는 `/api/v1/schedule`의 `today/bookableThrough/days[].openingStatus`와 현재 소속을 기준으로 `TEAM + CONFIRMED + OPEN 날짜`만 일정에 남긴다. 날짜·`startsAt` 오름차순으로 정렬하고 팀별 필터를 제공한다. 직접 고정 회차는 실제 예약의 `originKind=FIXED`로 구분하며 관리자 패턴 API에서 미개방 미래 회차를 합성하지 않는다. `CANCELED/REPLACED`와 개인 예약은 기존 `/reservations`의 날짜별 예약·이력에서 확인한다.

표시 데이터는 기존 예약 DTO의 `date/startsAt/endsAt/teamId/teamName/purpose/status/originKind`를 사용한다. `purpose=REGULAR/ADDITIONAL`은 정규조·추가조이며 `status=CONFIRMED`인 예약의 예정·진행 중·종료 구분은 시작/종료 시각과 서버 기준 Clock으로 계산한다. 정상 종료를 취소 상태로 바꾸지 않는다. 일정 선택은 `/reservations?date=YYYY-MM-DD`로 연결하고 해당 화면의 서버 조회와 권한 검사를 따른다. 이 기능을 위한 신규 API·DB 모델은 없다.

개인 생성 예시:

```json
{
  "subjectType": "PERSONAL",
  "date": "2026-10-30",
  "blockCode": "B03",
  "instrumentCodes": ["DRUMS"]
}
```

팀 생성 예시:

```json
{
  "subjectType": "TEAM",
  "teamId": "team-id",
  "date": "2026-10-30",
  "blockCode": "B07"
}
```

팀 요청에서 악기를 받아 독점 범위를 줄이지 않는다. 서버가 여섯 자원을 모두 점유한다. 개인 생성은 90분이라도 악기 한 종류만 허용한다. 교환으로 생긴 2악기 예외를 일반 생성으로 만들 수 없다.

생성 응답은 예약 ID·버전·주체·최초 예약자·블록·효력 시작·종료·악기·한도 소비·고장 경고를 제공한다. 진행 중 예약의 효력 시작은 확정 당시 서버 시각이다. 자유 시작 시각 입력은 받지 않는다.

다른 개인 예약의 전체 상세나 다른 팀의 내부 명단을 일반 상세 API에서 조회하는 것은 기본안에 포함하지 않는다. 일정과 교환에는 상대 예약을 고르는 데 필요한 ID·버전·시간·주체 종류·악기 등 최소 필드를 별도 조회 계약으로 제공한다. 이 읽기 범위는 개인정보를 최소화하는 기술 제안이다.

두 시간 선택 UI는 두 개의 독립 예약을 만든다. batch 권고안은 같은 날짜·인접 60분 블록 두 건을 한 요청에서 전부 성공 또는 전부 실패하도록 처리한다. 개인은 각 항목에 한 악기를 선택할 수 있고 두 항목의 악기는 달라도 된다. 이 기술 계약을 120분 예약 한 건으로 저장하지 않는다. 90분 여러 건은 일반 단건 API를 사용한다.

### 5.1 변경 계약: 구현

`PATCH /api/v1/reservations/{id}`는 활성 예약자·해당 팀의 현재 예약 작성자/팀장·전체 관리자의 권한을 검사한다. `Idempotency-Key`와 CSRF 헤더가 필요하며 성공 응답은 200이다. 구현·검증 기록은 [RESERVATION_CHANGES](RESERVATION_CHANGES.md)를 따른다.

```json
{
  "expectedVersion": 3,
  "date": "2026-10-31",
  "blockCode": "B08",
  "instrumentCodes": ["DRUMS"]
}
```

- 주체와 최초 예약자는 요청으로 바꿀 수 없다.
- 잠금 후 원본의 시작 전 여부, 새 날짜의 개방 상태, 최종 한도, 제3자·개인·악기 점유, 고장을 재검증한다. 원본 시작 시각부터는 `RESERVATION_STARTED`다. 목적지는 종료 전의 진행 중 블록도 허용하며 이용 시작은 `max(서버 현재 시각, 블록 시작)`이다. 남은 시간이 짧아도 60분 블록은 60분 사용량을 소비한다.
- 원본은 `REPLACED`로 보존하고 후속 예약을 생성한다. 새 ID를 반환하며 V6의 `reservation_lineage`로 연결한다. 주체·purpose·최초 작성자는 유지하고 실행자는 `CHANGE` operation에 별도로 기록한다.
- 기존 2악기 개인 90분은 90분으로 이동·악기 변경할 때 최대 두 종류 조건을 유지할 수 있다. 일반 한 악기 예약을 PATCH로 두 악기 예약으로 확대하지 않는다.
- 2악기 개인 90분에서 단일 60분으로 변경하려면 한 종류를 선택한다.
- 상세의 `dualAssetException`은 교환에서 유래한 90분 예외 자격이다. 예외 예약을 다른 90분으로 옮길 때 한 종류를 선택해도 이 자격을 유지하며 최대 두 종류를 다시 선택할 수 있다. 60분으로 이동하면 자격을 해제하고 이후 일반 한 악기 제한을 적용한다. 화면은 현재 선택 수를 예외 자격으로 추정하지 않는다.
- 날짜·블록·악기 집합이 완전히 같은 입력은 no-op이다. 원본 ID·version·면제·고장 보존 예외를 유지하고 재시도 성공 기록만 저장한다. `replacedReservationIds`는 빈 배열이며 `reservations`에 원본을 반환한다.
- 개인은 `instrumentCodes`를 보내고 팀은 생략한다. 중복·미등록 악기와 주체·작성자 등 계약 외 필드는 거절한다. 같은 키·정규화된 같은 본문은 같은 결과를 반환하며 다른 본문은 `IDEMPOTENCY_KEY_REUSED`다. 재시도에서도 현재 계정·팀·편집 권한을 확인한다.
- 실제 변경은 하나의 `CHANGE` operation을 남긴다. 관련 대기 교환의 무효화와 `CHANGED`·`EXCHANGE_INVALIDATED` 알림함 기록을 같은 트랜잭션에서 처리한다. no-op은 새 사건이 아니며 변경 후속 예약의 별도 `CREATED` 알림을 중복 생성하지 않는다. Web Push는 후속 구현이다.

변경 성공 응답(교환은 같은 구조를 사용할 설계):

```json
{
  "data": {
    "replacedReservationIds": ["old-reservation-id"],
    "reservations": [{"id": "successor-id", "status": "CONFIRMED", "version": 0}]
  }
}
```

예약 요약·상세의 `canChange`는 현재 권한·활성 팀·CONFIRMED·원본 시작 전 여부를 반영하며 제출 시 서버가 재검증한다. 상세의 `successorIds`는 직접 연결된 후속 ID 목록이다. 프론트는 원본 이력에서 후속 예약으로 이동한다. 실패 시 원본·점유·한도·계보·회차 상태를 모두 유지한다. 단건 고정 회차의 실제 변경은 `CHANGED_EXCEPTION`과 현재 후속 링크로 남고 원래 주차 키·다음 주 반복 패턴을 유지한다.

### 5.2 취소 계약

일반 예약 취소 본문에는 `expectedVersion`만 보내고 자유 입력 사유는 보내지 않는다. `CANCELED` 상태·점유 해제·시작 전 한도 복구·교환 무효화·예정 알림 종료를 한 트랜잭션으로 처리한다. 시작 후 60분은 한도를 복구하지 않는다.

종료된 예약은 `RESERVATION_FINISHED`로 거절한다. 동일한 완료 취소 재시도는 멱등 성공으로 제안하며 한도를 다시 복구하지 않는다. 두 악기 90분도 예약 전체가 취소되므로 두 악기를 모두 해제한다.

## 6. 교환 요청과 승인

2026-10-12 교환 API 로컬 구현·격리 검증을 완료했으며 이후 사용자 승인으로 실제 개발 DB V7 적용·최신 서버 기동·데이터 보존을 확인했다. 실제 DTO·재시도·후보 조회·검증 기록은 [RESERVATION_EXCHANGES](RESERVATION_EXCHANGES.md)를 따른다. 기존 일반 개인 상세 조회 권한을 확대하지 않고 별도 후보 응답에 필요한 배치 정보와 불투명 묶음 식별만 제공한다.

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /exchange-candidates?from=&to= | 현재 활성 회원 | 열린 예약 가능 기간 내 시작 전 확정 후보; 최소 배치 정보·bundleKey, 개인 로그인 ID/이름/메모/취소 이력 제외 |
| POST /exchange-requests | 본인 측 모든 예약에 변경 권한 보유 | 양측 예약 ID·버전, 필요한 악기 배분을 기록 |
| GET /exchange-requests | 관련 활성 회원 또는 전체 관리자 | 본인·소속 팀 관련 요청과 상태 |
| GET /exchange-requests/{id} | 관련 활성 회원 또는 전체 관리자 | 원본·예상 결과·현재 승인 가능 여부 |
| PATCH /exchange-requests/{id}/instrument-allocation | 해당 개인 예약자 | 자신의 2악기 90분을 분배할 순서 기록 |
| POST /exchange-requests/{id}/approve | 상대 예약자·상대 팀장·전체 관리자 | 권한과 최종 결과 재검증 후 원자적 적용 |
| POST /exchange-requests/{id}/reject | 상대 예약자·상대 팀장·전체 관리자 | 원래 예약 유지, 요청 REJECTED |
| POST /exchange-requests/{id}/cancel | 활성 요청자 또는 전체 관리자 | 원래 예약 유지, 요청 CANCELED |

일반 팀원은 다른 팀원의 예약을 교환 요청·승인할 수 없다. 상대 개인 예약에는 팀장 권한을 적용하지 않는다. 관리자 승인도 주체나 최초 예약자를 바꾸지 않는다.

허용 구조는 `1↔1`, `2↔1`, `1↔2`이며 두 건 묶음은 연속 60분, 한 건 상대는 90분이어야 한다. `2↔2`, 임의 세 건 이상, 같은 예약을 양측에 넣는 구조는 확정 범위에 포함하지 않는다.

요청 예시:

```json
{
  "offered": [
    {"reservationId": "a-60-first", "expectedVersion": 1},
    {"reservationId": "a-60-second", "expectedVersion": 1}
  ],
  "requested": [{"reservationId": "b-90", "expectedVersion": 2}]
}
```

두 건은 같은 날짜·인접 블록·동일 주체·동일 최초 예약자여야 한다. 요청 생성 시에도 현재 구조와 시작 전 여부를 검사한다. 자원과 한도는 기존 그대로 유지하며 새로운 배치를 확보하지 않는다.

### 6.1 악기 배분과 결과

| 원본 개인 예약 | 받는 블록 | 결과 |
|---|---|---|
| 같은 악기 60분 두 건 | 90분 한 건 | 원래 악기 한 종류 |
| 서로 다른 악기 60분 두 건 | 90분 한 건 | 두 종류를 90분 전체에 점유 |
| 한 악기 90분 한 건 | 60분 두 건 | 두 블록에 같은 악기 |
| 두 악기 90분 한 건 | 60분 두 건 | 각 블록에 한 종류, 예약자 선택 순서 |
| 두 악기 90분 한 건 | 60분 한 건 | 악기 유지와 60분 한 종류 조건을 동시에 충족하지 못하므로 직접 교환 불가 |

팀은 어느 길이로 교환해도 각 결과 예약에서 방 전체를 독점한다. 교환에서 필요한 개인 순서는 해당 예약자가 선택해 요청에 저장하는 기술안이다. 전체 관리자가 대신 승인해도 저장된 선택을 적용하며 승인자로 주체·예약자를 바꾸지 않는다. 필요한 선택이 없으면 원본을 유지하고 `INVALID_EXCHANGE_SHAPE` 또는 배분 입력 오류를 반환한다.

### 6.2 승인과 실패

- 승인·거절·악기 배분은 교환 요청의 `expectedVersion`을 검증한다. 화면을 연 뒤 배분·상태가 바뀌었으면 최신 미리보기를 다시 확인한다.
- 양측 전체 원본과 현재 회원·팀·악기·날짜·예약을 공통 순서로 잠근다.
- 가장 이른 블록 시작 시각 이상이면 `EXPIRED`, 관련 원본이 이미 변경·취소됐으면 `INVALIDATED`다.
- 현재 승인 권한이 없으면 403이다. 다른 적법한 승인자가 남아 있는 요청을 역할 변경 한 건만으로 무조건 무효화하지 않는다.
- 교환 당사자의 원래 점유만 제외한 최종 제3자 충돌을 검사한다.
- 옮기는 모든 개인 악기의 현재 고장을 검사한다. 팀은 고장 경고와 함께 허용한다.
- 해제와 후속 예약을 함께 반영한 주체·서울 날짜별 최종 60분 한도를 검사한다.
- 전부 성공할 때 원본 REPLACED, 후속 예약·점유·한도, `COMPLETED`, 이력·알림을 한 트랜잭션으로 commit한다.
- 실패 시 양측 원본 예약·점유·한도는 그대로다. 한도·고장·제3자 충돌 같은 재검증 실패는 요청을 PENDING으로 유지하는 기술안이다. 만료·원본 변경은 EXPIRED/INVALIDATED로 구분한다.
- 성공한 원본을 참조하는 다른 대기 교환은 무효화한다. 생성 시각만 보고 오래된 요청을 승인하지 않는다.
- Push 실패는 이미 성공한 교환을 rollback하지 않는다.

## 7. 반복 고정 배정

이번 구현의 요청·응답·재시도·개방 작업자 계약은 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md)를 따른다. 생성·수정·종료에 `Idempotency-Key`를 사용하며 preview는 동일한 미리보기 입력만 검사한다. `weekday`는 월요일 1~일요일 7, `endDate`는 포함 날짜다. 조회는 기본 오늘~오늘+30일, 최대 31일의 회차 구간을 사용한다. 예약 목록과 반복 배정 목록의 한 요청 최대 31일 제한은 그대로 유지하므로 32개 날짜의 요청은 거절한다.

기본 예약과 반복 배정은 재시도 키를 기능별로 저장한다. 동일 실행자의 키에 대해 반복 배정 내부의 다른 경로·본문 재사용은 거절하며, 기본 예약 키와 교차 비교하지 않는다. UI는 각 mutation마다 새 키를 발급한다.

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /recurring-assignments | 전체 관리자 | 시리즈·주차별 회차·단건 예외 조회 |
| POST /recurring-assignments/preview | 전체 관리자 | 신규/수정안, 적용 시작일, 충돌 목록을 계산 |
| POST /recurring-assignments | 전체 관리자 | 팀·요일·블록·적용 시작일로 신규 배정 |
| PATCH /recurring-assignments/{id} | 전체 관리자 | expectedVersion과 적용 시작일로 패턴 변경 |
| POST /recurring-assignments/{id}/end | 전체 관리자 | 종료일 이후 새 회차 생성 중단, 개별 예외와 과거 이력 보존 |

preview는 자원 확보가 아니다. 실제 적용 시 잠금과 충돌 검사를 반복한다. 미래 패턴끼리의 요일·시간 충돌과 이미 개방된 날짜의 실제 예약 충돌을 검사한다. 충돌이면 `ASSIGNMENT_CONFLICT`와 목록을 반환하고 패턴·기존 예약·예외를 모두 유지한다.

회차는 안정적인 `assignmentId + weekStartDate`로 식별한다. 변경·교환으로 실제 날짜가 다른 주차로 이동해도 원래 회차와 후속 예약 계보를 유지한다. 단건 예외를 새 패턴이나 새 날짜의 다른 예약으로 오인해 원래 위치에 재생성하지 않는다.

적용 시작일 경계 주차와 일반 종료 시 기존 미래 회차 정리는 `RESERVATION_RULES`의 기술 기준을 따른다. 종료 API만으로 개별 변경·교환 예외를 조용히 취소하지 않는다. 관리자가 필요하면 해당 예약 취소를 명시적으로 처리한다. 팀 해체는 별도 정책에 따라 모든 미래·진행 중 팀 예약을 취소한다.

## 8. 공지·알림함·Push

| Method / 경로 | 권한 | 계약 |
|---|---|---|
| GET /notices, GET /notices/{id} | 활성 회원 | 전체 공지, 중요 고정 표시 |
| POST /notices | 전체 관리자 | 제목·본문·중요 여부, 처음 중요 작성 시 활성 회원 알림함 기록 |
| PATCH /notices/{id} | 전체 관리자 | expectedVersion·제목·본문·고정 여부 변경; 재알림 없음 |
| DELETE /notices/{id} | 전체 관리자 | expectedVersion 본문, soft delete·이력/재시도 보존 |
| GET /notifications | 활성 회원 | 본인의 알림함, beforeId·unreadOnly·limit·읽지 않은 건수 |
| PATCH /notifications/{id}/read | 해당 수신자 | 멱등 읽음 처리 |
| POST /notifications/read-all | 활성 회원 | 본인 목록을 기준 시각까지 읽음 처리 |
| GET /push/public-key | 활성 회원 | VAPID 공개 키, 비밀키 제외 |
| GET /push-subscriptions | 활성 회원 | 본인 기기 목록, endpoint 원문을 최소화 |
| POST /push-subscriptions | 활성 회원 | 현재 브라우저의 구독 등록·갱신 |
| DELETE /push-subscriptions/{id} | 해당 소유자 | 해당 기기 구독 해제 |

공지·알림함의 V9 구현 계약: 공지 입력은 `{title, body, pinned}`, 수정은 `expectedVersion`을 추가하고 삭제도 JSON `{expectedVersion}`을 보낸다. 제목 1~120자·본문 1~10000자의 trim한 일반 텍스트이며 공지 쓰기는 `Idempotency-Key`를 요구한다. 현재 활성 전체 관리자·버전을 잠금 후 다시 검사한다. 동일 실행자·경로·정규화 본문·키는 같은 공지를 재확인하고 다른 재사용은 409 `IDEMPOTENCY_KEY_REUSED`다. 삭제는 기존 항목을 보존하며 성공 재확인은 `deleted=true` 응답을 반환할 수 있다.

공지 목록은 중요 고정·작성 시각·ID 내림차순이며 opaque `cursor`와 `limit`을 받는다. `{serverTime, notices, nextCursor}`와 공지 `{id, title, body, pinned, authorUserId, createdAt, updatedAt, version, deleted}`를 반환한다. 공개 조회는 삭제된 항목을 제외하며 삭제된 상세는 404다. 일반 공지·수정·중요 전환·재고정은 알림함 재알림을 만들지 않는다.

본인 알림 목록은 `{serverTime, notifications, unreadCount, nextBeforeId}`를 반환하고 항목은 `{id, eventType, title, body, targetPath, createdAt, readAt}`다. 다른 수신자의 ID를 지정한 읽음 처리는 404이며 반복 읽음은 기존 시각을 보존한다. 전체 읽음은 `{through: ISOInstant}`의 서버 시각 이하 기준까지 처리해 `{through, readCount, unreadCount}`를 반환한다. 미래 기준 시각을 거절하며 microsecond보다 세밀한 소수점은 아래 방향으로 절삭해 PostgreSQL 반올림으로 다음 알림까지 읽지 않는다. 프론트는 서버 기준 시각의 소수점 정밀도를 보존한다. 내부 이동 대상에서 기존 예약·교환·공지 API의 현재 권한을 다시 검사하며 알림 수신으로 새 편집/승인 권한을 부여하지 않는다.

위 Push 경로는 2026-10-14 요청된 V10 구현 범위다. 실제 계약·실행 결과·아직 확인하지 않은 단말 수신은 [WEB_PUSH_REMINDERS](WEB_PUSH_REMINDERS.md)에 기록한다. V9 사이트 내 알림함의 기존 실행 기록은 [NOTICES_NOTIFICATIONS](NOTICES_NOTIFICATIONS.md)를 따른다.

Push 공개 키는 `{enabled:boolean,publicKey:string|null,confirmationEnabled:boolean}`, 본인 구독 목록은 `{subscriptions:[...]}`다. 구독 항목은 `{id,deviceName,active,currentDevice,bindingVersion,createdAt,updatedAt}`이며 ID·bindingVersion은 문자열이다. endpoint·p256dh·auth·세션 식별자는 응답에 포함하지 않는다. 등록은 `{endpoint,keys:{p256dh,auth},deviceName}`를 받아 항목을 반환하고 해제는 멱등 204다. 서버가 사용자·현재 세션을 정한다. 새 확인 기능이 꺼진 경우 기존의 키 일치 이전은 binding version 변경과 이전 발송 작업 종료를 함께 수행한다. 기능을 켜면 발신기가 일시적으로 준비되지 않아도 타인 소유의 활성·비활성 주소를 이전하지 않는다. 2026-10-14 사용자 확정에 따라 로그아웃은 해당 세션 기기만 중단한다.

**V14 후보의 기기 연결 확인**은 인증된 활성 회원만 사용할 수 있다. 새 주소는 폐기 이력이 없을 때 종전처럼 201, 이력이 있으면 409 PUSH_PROOF_REQUIRED다. 귀속이 남은 탈퇴자의 주소도 같은 409다. 오류만 보고 확인 알림을 보내지 않는다. 서버의 확인 설정과 발신기가 모두 준비된 경우에만 confirmationEnabled가 참이다.

아래는 `/api/v1/push-subscriptions/proof/` 하위 POST다. CSRF와 현재 세션을 확인하며 응답은 no-store다. flow는 화면이 시도별로 만든 무작위 UUID이고 device는 기존 등록 본문이다. 클라이언트가 소유자를 지정할 수 없다.

| 경로 | 입력 | 성공 조건과 결과 |
| --- | --- | --- |
| eligible | flow, device | 200 AVAILABLE. 폐기 이력으로 보류된 미등록 주소만 허용한다. 저장이나 발송은 없다. |
| start | flow, device, accept=true | 사용자가 요청한 확인 1건을 발송한다. 202 WAITING은 제공자가 접수한 상태다. |
| received | flow, device, receipt | 동일 화면이 전용 채널로 받은 일회성 값을 제출한다. 200으로 예정 subscriptionId와 bindingVersion 문자열을 받는다. 아직 활성 연결은 없다. |
| confirm | flow, device, planned, accept=true | 명시적으로 확정하고 브라우저에 저장한 예정 ID를 planned로 보낸다. 서버가 현재 자격·수신·구독을 다시 검사한 뒤 한 번만 201과 새 구독을 반환한다. |
| cancel | flow | 200 CLOSED. 본인 세션의 진행 중인 건만 닫는다. |
| recover | flow, device, planned | 확정 결과가 불명확할 때 현재 본인 세션·주소·키·ID가 모두 맞는 활성 연결의 ID와 세대만 200으로 돌려준다. 추가하거나 이전하지 않는다. |

요청부터 확정까지 총 120초다. 보류는 409 PUSH_PROOF_REQUIRED, 재요청 제한은 429 PROOF_WAIT, 전송 실패는 503 PROOF_UNAVAILABLE다. 확인값은 보호된 received 요청 본문에서만 제출한다. 값이나 주소를 화면·URL·응답·오류·로그에 넣지 않는다. [알림 설정과 제한](WEB_PUSH_REMINDERS.md)을 따른다.

구독 본문은 브라우저 PushSubscription의 endpoint와 keys를 받는다. 사용자 ID는 서버가 정하고 HTTPS 발송 대상·길이·키 형태를 검증한다. 임의 내부 URL로 서버가 발송하지 않도록 한다.

동일 기기 재등록, 다른 계정으로 전환, 만료 구독 정리, 제한된 재시도를 정의한다. 실제 OS 알림 허용은 사용자 선택이다. Push가 미지원·거절·실패해도 알림함과 예약 기능을 사용할 수 있다.

사건별 알림 수신자와 1시간 전 재설정은 [NOTIFICATIONS](NOTIFICATIONS.md)를 따른다. 일반 공지 전체 Push나 모든 예약의 전체 관리자 수신을 임의로 추가하지 않는다.

## 9. 구현 계약 검증

- 같은 요청의 재시도에서 중복 예약·이중 한도 복구·중복 업무 알림이 없는지 확인한다.
- 직접 API 호출로 임의 시각, 미소속 팀, 다른 개인 주체, 90분 일반 두 악기 생성이 불가능해야 한다.
- 일반 팀원에게 팀 전체 편집 권한을 주거나 상대 팀장이 다른 팀·개인을 승인하게 해서는 안 된다.
- 교환 승인과 취소·변경·탈퇴·해체·고장·만료가 경합할 때 현재 상태를 재검증한다.
- 변경·교환 rollback은 예약·점유·한도·회차·알림 작업을 함께 보존한다.
- schema 예시는 합성 데이터다. 실제 회원 정보나 비밀번호·token을 문서와 fixture에 넣지 않는다.
- 향후 OpenAPI와 구현 응답을 이 문서에 맞추고, 계약 변경 시 관련 ERD·UX·테스트 문서를 함께 갱신한다.

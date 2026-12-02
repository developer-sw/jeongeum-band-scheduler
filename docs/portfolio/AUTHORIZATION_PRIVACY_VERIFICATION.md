# 권한과 개인정보 접근 범위 검증

2026-12-02 · 기준 main `01173f7377992524e86ba367809491b34e4e272f` · Testcontainers PostgreSQL과 합성 계정

회원마다 다른 화면을 보여 주는 것과 서버가 실제 요청을 거절하는 것은 별개의 검증 대상이다. 이번 검토는 HTTP 응답, 요청 후 DB 상태, PostgreSQL 열 권한을 기준으로 했다. 운영 DB·접속 로그·실제 회원 자료는 사용하지 않았다.

## 권한표

경로의 공통 접두사는 `/api/v1`이다. 아래 회원과 팀장은 활성 계정이다. 팀장은 팀별 멤버십의 역할이다. 전체 관리자라도 개인 수신함이나 기기 목록의 소유자가 바뀌지는 않는다. 테스트 이름은 [Backend 통합 테스트 디렉터리](../../backend/src/test/java/kr/jeongeum/scheduler)에 있는 클래스 또는 메서드를 가리킨다.

| API / 행위 | 일반 회원 | 해당 팀장 | 전체 관리자 | 검증 근거 |
| --- | --- | --- | --- | --- |
| `auth/me`, `users`, `roster` | 본인 프로필·소속 조회. 전체 회원·사전 명단은 403 | 회원과 동일 | 전체 회원·명단 조회 및 관리 | DirectoryIntegrationTest.directoryReadsHideOtherTeamMembersAndRequireActiveAccountAndAdminForRosterAndAccounts |
| `invitations`, `auth/invitations/inspect`, `auth/register`, `roster/{id}/signup-role` | 발급·사전 지정 거부. 유효한 초대 보유자는 가입 전 만료 시각 확인 및 가입 가능 | 회원과 동일 | 발급·회수·미가입 명단의 예정 역할 지정 | AuthenticationIntegrationTest, RosterSignupRoleIntegrationTest. 초대가 가리키는 명단의 가입 시점 역할 사용, 동명이인·중복 소비·사전 지정 취소 검사 |
| `users/{id}/role`, `users/{id}/withdraw` | 거부 | 거부 | 현재 활성 관리자만 변경. 마지막 활성 관리자 보호 | DirectoryIntegrationTest.globalRoleChangesAreAuditedImmediateAndLastActiveAdministratorCannotBeDemoted, LifecycleIntegrationTest |
| `teams`, `teams/{id}`, 멤버·팀장 지정 | 활성 팀 기본 정보·곡 조회. 소속 팀 상세 명단 조회. 타 팀 상세는 명단 빈 배열 | 소속 팀 명단 조회. 멤버십·팀장 지정은 거부 | 팀 편성·팀장 변경·해체 및 명단 조회 | DirectoryIntegrationTest, LifecycleIntegrationTest |
| `teams/{teamId}/songs` | 활성 팀 곡 조회 | 본인이 팀장인 팀에 추가·수정·삭제 | 팀별 관리. 다른 팀 경로와 곡의 조합은 거부 | DirectoryIntegrationTest.teamScopedLeaderCanManageOnlyOwnSongsAndGlobalAdminStillCannotMisrouteSongId |
| `schedule`, `reservations` 및 상세 | 시간표 요약, 본인 개인·현재 소속 팀 상세. 개인 예약은 본인, 팀 예약 생성은 현재 팀원 | 소속 범위 동일 | 상세 관리 가능. 일반 팀 예약 생성은 현재 소속 조건 | ReservationIntegrationTest.scheduleUsesCanonicalBlocksOnWeekdaysAndWeekendsAndHidesOtherPersonalIdentity, onlyCurrentTeamMembersCanCreateAndTeamCreationAlwaysClaimsAllSixInstruments |
| 예약 변경·취소 | 개인은 소유자, 팀은 현재 소속인 원작성자 | 해당 팀 예약 변경·취소 | 대리 변경·취소 가능. 대상 상태·시간 제약 적용 | ReservationViews.requireRead / cancelAuthority, ReservationChangeIntegrationTest, ReservationIntegrationTest |
| `exchange-candidates`, `exchange-requests` | 내 측 변경 권한으로 요청. 상대 측 개인 소유자 또는 팀 예약 작성자 등 현재 승인 권한 필요 | 해당 팀 측 승인 가능 | 대리 승인 가능. 두 악기의 분할 순서는 개인 소유자만 지정 | ExchangeIntegrationTest.teamReadMembershipDoesNotGrantRequestOrApprovalAuthorityAndPersonalCounterpartIgnoresLeaderRole, dualNinetySplitsOnlyAfterPersonalOwnerStoresExplicitInstrumentOrderAndAdministratorCannotChooseIt |
| `recurring-assignments` 목록·미리보기·변경·종료 | 관리 API 거부. 생성된 회차는 시간표 정책 적용 | 동일 | 현재 관리자 + 쓰기 CSRF 필요 | RecurringAssignmentIntegrationTest.onlyCurrentGlobalAdministratorCanManageAssignmentsAndCsrfRemainsRequired |
| `notices` | 게시된 공지 조회 | 조회 | 작성·수정·삭제 | NoticeNotificationIntegrationTest.activeMembersReadButMembersAndTeamLeadersCannotManageAnyNotice |
| `notifications`, 개별·전체 읽음 | 자기 수신함만. 타 수신자 항목은 404 | 동일 | 동일 | NoticeNotificationIntegrationTest.crossOwnerReadReturns404AndInactiveAccountCannotReadItsOldInbox, readAllUsesInclusiveServerCutoffLeavesNewerUnreadAndIsOwnerOnlyAndIdempotent |
| `push-subscriptions` | 자기 기기 목록·등록·해제. 등록은 유효한 본인 세션에 귀속 | 동일 | 동일 | PushIntegrationTest.anotherDeviceIsVisibleButNotCurrentAndOnlyOwnedSubscriptionsCanBeDeleted, registrationRejectsExpiredMissingOrDifferentAccountSessionsInsideItsGuard |

**권한 변경과 경합.** 세션에 저장하는 회원 정보는 ID다. `CurrentMemberFilter`가 요청 시 현재 상태와 역할을 읽고, 명단·팀 곡·예약 등 권한에 민감한 변경 경로에서는 서비스가 디렉터리 잠금을 획득한 뒤 실행자·대상·소속을 다시 확인한다. 관리자 강등 중 명단 생성, 팀장 해제 중 곡 수정, 교환 승인 대기 중 팀장 변경, 탈퇴와 로그인 세션 발행의 순서를 DB 잠금으로 제어하는 기존 테스트가 있다. 늦은 요청의 응답과 명단·곡·예약·세션 등 최종 상태를 함께 검사한다. 이미 전달된 화면은 다음 요청·세션 전환까지 남을 수 있다. [회원·팀 정책](../MEMBER_TEAM_MANAGEMENT.md) · [예약 정책](../RESERVATION_RULES.md) · [탈퇴·해체 정책](../MEMBER_TEAM_LIFECYCLE.md)

**재전송.** 예약 변경의 `retryRechecksCurrentLeaderMembershipAdministratorRoleAndActiveActor`, 교환의 `completedApprovalReplayStillRequiresCurrentTeamAuthorityAfterLeaderRemoval`, 공지의 `currentRoleAndActiveStatusAreRecheckedOnSuccessfulReplay`가 성공 응답을 받았던 키도 권한 회수 후에는 재사용할 수 없음을 검사한다. 인증 없는 보호 API는 401이다. 리소스 종류에 따라 권한 거부는 403, 타인 소유 항목의 존재 비공개는 404다.

## 코드에서 확인한 문제와 변경

| 경로 | 기준 main | 변경 및 관측 방법 |
| --- | --- | --- |
| 회원 조회·권한 잠금·계정 생성 결과 | 일반 `Member`에 BCrypt 해시 필드가 있고 회원 조회와 `RETURNING *`가 해시까지 반환. 관리자 목록도 `u.*` 사용 | 일반 모델과 SELECT/RETURNING 열에서 해시 제외. 합성 DB에서 해시 SELECT 권한 없는 역할로 기존 와일드카드는 SQLSTATE 42501, 일반 회원 조회·잠금·관리자 단건·목록 4개 호출은 성공해야 함 |
| 로그인 | 비밀번호 비교 이후 잠근 회원 객체의 해시·활성 상태 재검사 | 최초 조회는 계정 ID와 해시만 읽고, 잠금 뒤 같은 ID·활성 상태·해시를 다시 확인. 해시가 바뀌었거나 계정이 비활성화되면 거부. 해시를 포함하는 내부 객체는 문자열 출력 시 값을 가림 |
| 본인 Push 목록·해제 | 목록 최대 50행 및 개별 해제 잠금에서 endpoint·키를 포함한 행 전체를 읽은 뒤 응답 구성 | 목록은 표시 열과 현재 기기 여부만 반환. 해제 잠금은 소유자 조건과 ID만 사용. 기존 정렬·개수·재해제 동작 유지. 두 기기 응답의 7개 필드, 다른 회원의 빈 목록과 해제 404 검사 |
| 거절 응답과 로그 | 고정 코드·메시지, 오류 상세 제한. 모든 로그 수집 계층에서의 실측 자료는 없음 | 합성 이름을 넣은 권한 없는 명단 생성에서 403, 응답·캡처한 애플리케이션 콘솔에 해당 값 없음, 생성 행 0개 검사 |

이 변경은 DB에서 프로세스로 읽어 오는 개인정보의 양을 줄인다. 기존 HTTP 응답에서 비밀번호 해시나 Push 키가 노출됐다는 관측은 없다. 테스트 전용 열 권한은 독립 DB 연결의 한 트랜잭션 안에서 설정하고 롤백한다.

## 개인정보 수명과 열람 경계

| 필드와 수집 목적 | 저장 및 조회 | 종료 시 동작과 보관 판단 |
| --- | --- | --- |
| 로그인 ID·표시 이름·사전 명단 이름 — 인증, 명단 연결과 팀 구성 | `users.login_id/display_name`, `roster_entries.name/user_id`, 초대 수신자 이름. 본인·관리자 DTO와 허용된 팀 명단에서 용도별로 표시. 타 팀 상세에 명단·로그인 ID 미제공 | 탈퇴로 상태와 소속은 바뀌지만 식별자·이름은 잔존. 명단·초대·자유기재란에도 복제될 수 있어 사용자 행 하나만 가명화해도 재식별 가능 |
| 비밀번호 — 본인 확인 | 가입/로그인의 요청 본문, DB에는 BCrypt 해시. 로그인 서비스가 비교하고 세션에는 회원 ID를 보관 | 탈퇴 이후 로그인 거부. 해시 자체는 잔존. 비활성화(복구 가능성)와 확정 탈퇴(자격 폐기)의 정책을 분리할 여지 |
| 초대 — 명단에 지정된 1회 가입 | 무작위 원문은 발급 응답에서 전달. DB에는 SHA-256 digest, 수신자·명단 연결·발급자·만료/사용/회수 정보. 초대 확인 응답은 만료 시각 | 사용·회수·만료 후 재가입 불가. 발급 이력과 수신자 이름·digest의 보관 필요 기간은 개별 검토 |
| 세션·CSRF — 인증 유지, 쓰기 출처 확인 | HttpOnly·Secure·SameSite=Lax 쿠키, `spring_session` 및 속성 행. CSRF 값은 현재 세션의 클라이언트와 서버에서 사용. 회원 관리 DTO에서 제외 | 로그인 시 갱신, 로그아웃·탈퇴 시 세션 폐기, 속성은 FK CASCADE. 익명 유휴 30분·인증 90일. 탈퇴 전 세션이 담긴 오래된 백업은 복원 시 별도 고려 |
| Push endpoint·p256dh·auth·기기명·세션 digest — 기기 바인딩·전달 | `push_subscriptions`, 발송과 재등록 비교에 사용. 기기 목록은 소유자에게 표시용 DTO만 제공 | 로그아웃은 해당 세션 연결, 탈퇴는 모든 연결을 비활성화하고 대기 작업 취소. endpoint·키·기기명은 행에 남음. 발송 중단과 저장값 제거는 별도 검증 대상 |
| 예약·점유·한도·교환·팀 소속·곡 — 이용 이력과 중복 방지 | 업무 테이블의 회원/팀 FK, 생성자, 시각, 상태·버전. 소유자·현재 팀·관리자별 DTO. 공통 시간표는 타 개인 식별 제한 | 탈퇴는 미래·진행 개인 예약 취소, 종료 이력과 존속 팀 예약 유지. 숫자 FK를 유지하면서 표시 이름을 분리하는 방안 검토 가능 |
| 알림·전송 작업 — 개인 수신함과 기기 배송 | `notifications`, `notification_jobs`, 수신자·자원 참조·본문 등. 본인 수신함과 내부 worker | 과거 수신함 보존, 탈퇴 후 새 배달 차단. 알림 텍스트와 기기/수신자 FK는 별도 보관 대상 |
| 관리자 행위 — 승격·강등·회원/팀 종료 책임 추적 | `member_role_audit`, 생명주기 작업 기록, 실행자·대상 ID·전후 역할·시각·사유. 관리자 관리 경로와 DB 운영 권한은 별개 | 감사상 필요한 사건·시각·주체 연결과 자유기재 사유의 필요성을 구분. 원문 이력 물리 삭제는 참조 무결성과 감사 추적에 영향 |
| 브라우저 — 로그인 상태 표시·Push 클릭 복구 | API fetch는 no-store, 세션 전환 시 React Query의 이전 조회·변경 캐시 제거. 서비스 워커 IndexedDB에 구독 ID·bindingVersion·대기 클릭·진단 상태 저장 | 바인딩 해제·교체 시 낡은 클릭 정리, 클릭 유효 시간 120초. 이미 렌더된 화면·OS 알림·단말 백업을 서버가 일괄 제거할 수는 없음 |
| 오류·로그 — 장애 분류와 요청 추적 | 표준 예외 응답의 코드·메시지·요청 ID, 바인딩 오류·스택 상세는 숨김. 코드상 예외별 매핑과 위의 합성 403 콘솔 검사 | 이번 검사는 애플리케이션 출력 한 경로에 한정. 프록시·DB 상세 SQL 로깅·운영 로그 사본의 실제 설정과 보존 기간은 미실측 |
| 복구본 — 장애 복구 | DB 덤프에는 세션·해시·구독·업무 이력이 포함. 암호화·객체 버전·복호화 권한으로 접근 제한. 설정 복구본은 별도로 관리 | 문서상 시간별 7일·주간 28일 보존 목표. 버전·잠금·정리 지연, PC 사본은 개별 관리 대상. 라이브 계정 탈퇴가 기존 암호문에 소급되지는 않음 |

### 탈퇴 정책 결정이 필요한 사항

1. **즉시 효력을 잃어야 하는 값.** 세션과 CSRF, 기기 연결, 미전송 작업은 현재 탈퇴 트랜잭션에서 폐기·무효화한다. 로그인용 해시와 Push 인증 재료 자체를 폐기할지 결정해야 한다. 현재 NOT NULL·고유 endpoint·재등록 및 전송 작업 FK가 있어 단순 NULL/삭제로 바꾸기 어렵다.
2. **지켜야 하는 업무 관계.** 예약 작성자·소유자, 한도·취소·교환 계보, 관리자 작업의 주체를 보존해야 한다. 불변 회원 ID를 남기고 로그인 식별자·표시 정보를 분리하면 FK 유지가 가능하다. 가명 표시는 재식별 가능하고, 로그인 ID 재사용 허용 여부·기존 명단 재연결·기기 재등록·감사 조회도 함께 결정해야 한다.
3. **백업 복원 시점.** 오래된 스냅샷에는 탈퇴 전 자격과 개인 데이터가 있을 수 있다. 복구 시 기준 시점 이후의 탈퇴·권한 회수를 확인하고 복원된 세션·Push 발송 재개를 검토하는 절차가 필요하다. 백업 버전, 오프라인 사본, 복호화 키의 책임자·보관 기간·폐기 기준은 별도 결정한다.

이 PR은 합성 데이터로 현재 동작을 검증했다. 보관 목적·기간의 확정이나 법률상 적정성 판정은 별도 검토 대상이다.

## DB 최소 권한과 복구 호환성

[초기화 스크립트](../../deploy/postgres/init-app.sh)는 빈 볼륨에서 앱 역할을 NOSUPERUSER·NOCREATEDB·NOCREATEROLE·NOREPLICATION으로 만들고 DB와 public 스키마의 소유자로 설정한다. PUBLIC의 DB 권한을 회수한다. [앱 설정](../../backend/src/main/resources/application.yaml)의 Flyway는 기본 datasource를 사용한다. 앱이 생성한 업무 테이블의 소유자 권한은 평상시 DML에 필요한 범위보다 크다. 이번 열 권한 시험은 평상시 조회에 필요한 최소 열을 보여 주며, 실제 운영 ACL을 측정한 시험은 아니다.

[백업](../../scripts/operational-backup.py)은 postgres 실행자·동일 snapshot에서 no-owner/no-acl 덤프를 만든다. [독립 복원](../../scripts/operational-restore.py)은 새 빈 격리 DB에서 postgres로 연결하고 지정 owner 역할로 복원한다. 소유권·시퀀스·원본 출처도 대조한다. 현재는 역할/ACL이 덤프에 그대로 복원되는 계약이 아니다.

Compose는 PostgreSQL 초기화용 관리자 비밀번호와 앱용 비밀번호를 별도 파일에서 읽는다. Backend에는 앱 자격만 필요하다. DB 암호문과 설정 복구본을 읽을 수 있는 권한, 복호화 개인키를 사용할 수 있는 권한은 사용자 데이터 전체에 영향을 준다. 따라서 앱의 DTO 제한만으로는 DB 관리자·호스트 운영자·복구 작업자의 열람을 제한할 수 없다. [Compose](../../deploy/compose.production.yaml) · [런타임 비밀 파일](../RUNTIME_SECRET_PERMISSIONS.md) · [백업 보존 설계](../OPERATIONS_BACKUP_PLAN.md)

**별도 개선 제안.** 스키마 소유자를 NOLOGIN 역할로 두고 마이그레이션 작업만 소유 역할을 사용하도록 분리한다. Web 프로세스에는 소유자 비밀을 탑재하지 않고 업무 DML·필요한 시퀀스/세션 정리 권한만 준다. 동일 호스트라도 Web 프로세스에서 DDL 자격을 얻을 수 없을 때 분리 효과가 있다. 먼저 복제한 합성 환경에서 새 설치·기존 V13·다음 migration·백업·빈 DB 복원·구버전 앱 롤백을 시험해야 한다. 기존 restore owner 검사, 복원 뒤 GRANT/default privileges, Flyway 검증 주체, 백업 읽기 역할·snapshot 권한, 시퀀스와 future table 권한, 긴급 복구 자격 보관을 함께 설계한다. 재배포 시 예전 앱이 소유자 자격을 다시 요구하는지 확인한 뒤 전환한다.

## 측정 결과

| 합성 검사 | 관측 결과 |
| --- | --- |
| Backend 전체 | 최종 소스의 Gradle `test bootJar` 성공. JUnit XML 23개 스위트, **423개 통과**, 실패·오류·건너뜀 각 0개 |
| 권한·개인정보 경계 집중 검사 | 3개 통합 테스트 클래스의 5개 메서드 성공. 관리자 강등 중 대기 요청 거부, 해시 열 읽기 권한 없는 회원 조회, 로그인 직전 자격 변경, 명단 쓰기 거부 및 콘솔 출력, 타 계정 기기 격리 |
| Frontend | Vitest 26개 파일, 441개 테스트 성공. TypeScript·ESLint·Next.js production build 성공 |
| 합성 HTTPS 컨테이너 | 58개 성공. API 24개, 재시작 6개, 같은 합성 PostgreSQL 클러스터의 별도 DB 복원 6개 포함. 결과 파일에서 테스트 자원 정리 확인, 실제 Push 전송 0건 |

첫 Backend 전체 실행에서는 423개 중 422개가 통과했다. 실패한 관리자 강등 테스트가 DB 잠금 대기를 판정할 때 구 버전 쿼리의 `SELECT *` 문구를 찾고 있었다. 차단 연결의 PID를 `pg_blocking_pids`로 확인하도록 변경했다. 수정 후 해당 테스트는 강등이 먼저 커밋된 뒤 초대 발급이 거부되는 기존 단언을 통과했다. 집중 검사에서 사용한 별도 빌드 디렉터리와 작업 트리의 Backend 추적 파일 209개는 SHA-256이 모두 일치했다.

## 재현과 한계

- Docker가 실행된 PC의 `backend`에서 `.\gradlew.bat --no-daemon test bootJar` 실행. JDBC 통합 테스트는 각 클래스의 Testcontainers URL·합성 계정 사용. 와일드카드 비교와 열 권한 제한은 `DirectoryIntegrationTest.profileReadsAndLocksWorkWithoutPermissionToSelectPasswordHashes`에서 재현한다.
- 같은 커밋의 `frontend`에서 `npm ci` 후 `npm run test`. 저장소 루트의 PowerShell 7에서 `./scripts/Test-ProductionContainers.ps1` 실행. 컨테이너 검사의 재시작과 복원은 임시 합성 스택에서 실행된다.
- 권한별 대표 API·DB 잠금 순서·오류 하나의 콘솔 출력을 검사했다. 모든 엔드포인트 조합, 운영 로그 수집기, 실제 단말의 잔류 데이터 및 보안 취약점 전반에 대한 보증으로 해석할 수 없다.
- 11월 30일 OS 복구, 12월 1일 rc.9, 12월 2일 rc.10의 운영 보고서·측정 CSV·체크섬은 별도 비공개 자료다. 이번에는 rc.9와 rc.10의 로컬 SHA-256 목록에서 보고서·측정 CSV 각각 2개와 3개를 대조해 모두 일치했다. 오래 열린 탭의 구버전 정적 자산 404와 교체 구간 밖 응답 관측 누락은 별도 후속 분석 대상으로 유지한다. 관측 누락만으로 서비스 중단을 산정하지 않는다.

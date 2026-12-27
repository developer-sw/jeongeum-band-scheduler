# 테스트 및 운영 검증 계획

> **V14 검토 후보** V14 후보는 같은 ID 재가입 전후의 원문 폐기·세션·소속·예약·구독 분리, 마지막 관리자·멱등성·실패 원자성, 발송과 복원 차단을 별도로 검증한다. 단일 연결 시험은 서버 잠금 경합 판정에 쓰지 않는다. [탈퇴 개인정보 처리](WITHDRAWAL_PRIVACY.md)에 적용 조건과 제한을 정리했다. 아래 과거 기록과 충돌하면 이 후보의 설명을 우선한다. 운영 반영 전이다.

## P-06 수신 확인 후보 검증

- PostgreSQL 17.11 V14에서 PushIntegrationTest의 기존 38건과 PushConfirmationDefaultIntegrationTest, PushConfirmationOffIntegrationTest, PushConfirmationIntegrationTest를 실행한다. 두 409 경로, 발송 직전 재검사, 미도달·일회성·120초 경계·정리·취소·재요청, 세션·회원·구독 변경, 동시 확정·실패 롤백과 타인 연결·과거 작업 보호를 구분한다.
- VapidPushSenderTest는 합성 키로 암호화한 확인 본문의 필드와 TTL을 외부 전송 없이 검사한다. 기존 업무 발송과 스케줄 검증도 유지한다. 재기동은 같은 DB와 살아 있는 세션으로 이전 확정만 거절되는지 확인한다.
- 프런트의 src/features/push 시험과 격리 Chrome 두 탭에서 서버 접수·워커 수신·사용자 확정·저장 복구를 각각 확인한다. 저장 실패 시 활성 0건, 확정 직후 유실 시 동일 연결 1건이어야 한다. 이후 실기기에서는 iPhone 홈 화면 앱과 PC Chrome의 잠금·백그라운드·포커스 이동·서비스 워커 교체·권한 변경을 별도로 확인한다.

## V14 정책별 검증

기존 조사 항목 I-01~55의 적용 결과를 정책별로 묶었다. 동일 시험이 여러 행에 걸쳐도 한 번만 집계한다. 서버 시험은 PostgreSQL 17.11과 프로젝트의 JDBC·HikariCP·Spring Session 설정, 화면 시험은 로컬 합성 계정의 Chrome 데스크톱과 터치 화면 크기를 사용한다.

| 정책 | 구현과 처리 범위 | 확인한 근거 | 남은 확인 |
| --- | --- | --- | --- |
| P-01 확정 | 최종 확인, 현재 관리자·버전·마지막 관리자 보호, 멱등 처리와 실패 롤백 | AuthenticationIntegrationTest의 기본 설정 3가지 사유·마지막 관리자, LifecycleIntegrationTest의 경합·실패 주입 및 관리자 확인창 | 실제 관리자 확인 절차와 안내 승인 |
| P-02 재가입 | 이전 자격·세션 제거, 같은 로그인 ID는 새 내부 회원·명단·초대에만 연결 | recycledLoginSeparatesBothPrincipalsCredentialsRosterRightsDeviceAndDelayedWrites, PersistentLoginIntegrationTest, 두 화면에서 새 가입과 기존 탭 재검사 | 장시간 오프라인 기기·브라우저별 복귀 |
| P-03 표시 | 이름·표시명·로그인 ID를 지우고 탈퇴 표시와 업무 참조를 분리 | DirectoryIntegrationTest, 탈퇴 직후·새로고침 뒤 관리자 명단 | 수기 명단과 반출 자료 심사 |
| P-04 초대 | 탈퇴자 수신 초대 정리, 일반 사용·회수 시 자동 폐기와 만료 worker는 기본 꺼짐 | managedExpiryIsBoundedAndReissueUsesRosterRightsEvenAfterClockRollback 및 미확인 귀속 제외 시험 | 모집 종료 확인과 귀속 불명 건 심사, 만료 worker 개시 승인 |
| P-05 업무·감사 | 개인 점유 해제, 시작 전 차감만 환원, 존속 공연조와 완료 이력 유지 | 취소·교환·진행 중 한도 경계, 실제 탈퇴 전후 및 독립 복원 원장 | 목적별 최장 기한·열람자·종료 증거 |
| P-06 Push | 처리 당시 소유한 연결 정보 폐기, 이전된 타인 연결 보호, 증명 없는 등록 보류 | PushIntegrationTest와 PushConfirmation 계열, 설정 화면·워커·IndexedDB, 권한·제공자 모의 | 실기기 수신·전환 경합·OS 표시와 외부 제공자 처리 |
| P-07 개인 알림 | 본인 알림 본문·경로·읽음 폐기, 사유 코드 제한과 과거 상세 숨김 | freeTextCannotReachTheLedgerApiOrNoticesAndLegacyDetailIsHiddenWithoutErasure 및 지연 발송 결과 시험 | 공용 자유기재·제3자 보유 사본별 심사 |
| P-08 사본 | 세션 변경 시 개인 캐시 초기화, 민감 응답 저장 금지, 격리 백업과 매체별 종료 설계 | Chrome 재조회·캐시·서비스 워커 검사와 합성 암호문 독립 복원 | 숨은 탭은 재검사 전까지 이전 표시가 남을 수 있음. 운영 로그·WAL·외부 객체 버전·클립보드 폐기 미검증 |
| P-09 공개 | 버전별 백업·복원 판정과 독립 최신 기록 심사를 분리 | test_privacy_schema_model.py, 실제 pg_dump·age·pg_restore, test_privacy_recovery_model.py의 탈퇴·권한 회수·신규 예약 대조 | 독립된 최신 사건과 정상 거래 증명, 네 경로의 지속 차단 및 재개 통제는 모형 범위 |
| P-10 기존 탈퇴 | 설치·기동 시 소급 폐기 및 중복 취소·환원 방지, 기본 비활성 | V13→14와 재기동, bothQualifiedArchivesPreserveLegacyIdentitiesAndReferencesOnUpgradeToFourteen, test_privacy_backfill_model.py | 실제 소급 처리 미실시. 별도 예외 심사와 실행 승인 필요 |

기존 기본값 시험은 일반 초대 자동 폐기를 보류하면서 관리자 탈퇴도 전부 409로 거절할 것으로 예상했다. 관리자 확정 업무와 일반 초대 처리를 분리했으므로 이제 미지정·명시적 false 모두에서 사유 미지정·본인 요청·관리자 결정은 정상 대상에 200, 이전 세션에 401, 마지막 활성 관리자에 409 LAST_GLOBAL_ADMIN, 일반 회원에게 403을 확인한다. 일반 초대 사용·회수 직후 원문은 유지하며, 탈퇴 확정 시 귀속이 확인된 초대만 정리한다. true로 전환하거나 다시 꺼도 이전 결과 재생 시 추가 환원이나 소급 처리가 없어야 한다. 만료 worker는 두 설정이 모두 true일 때만 등록된다.

개인정보 모형은 저장소 루트에서 `python -I -B -m unittest discover -s scripts -p "test_privacy_*_model.py"`로 별도 실행한다. 복원·소급 모형과 스키마 계약 검증은 운영 기록의 최신성이나 실제 폐기 완료를 증명하지 않는다.

로그인 회귀 시험은 각 시험의 회원 번호를 재사용하지 않는다. 같은 앱에서 10분간 유지되는 회원별 로그인 제한이 다음 합성 회원에게 잘못 이어지지 않도록 데이터만 비우고 시퀀스는 계속 진행한다. 제한 초과 429와 다른 회원 로그인 성공, 90일 갱신 검증을 함께 유지한다.

검증 중에는 [구버전 중단 경계](DEPLOYMENT.md), [버전별 백업 계약](OPERATIONAL_DATABASE_BACKUPS.md), [복원본 공개 보류](PRIVACY_RECOVERY.md), [보관 종료](PRIVACY_RETENTION.md)를 함께 확인한다. 합성 암호문을 복원했다고 운영 재개 요건이 충족되지는 않는다.

## 2026-11-14 컨테이너 CI의 JDK revision 복구

PR #42 최초 HEAD `572a01c`의 합성 컨테이너 CI는 이미지 빌드에서 공통 exit 오류로 두 번 실패했다. 같은 Backend Dockerfile을 별도 진단 태그에 `docker build --no-cache`로 실행해 고정 JDK revision `21.0.12.1+1-1~22.04.4` 미존재·APT exit 100을 재현했다. 공개 원격 로그에 상세 APT 오류가 있었다고 주장하지 않으며, 이 원인 확인은 캐시 없는 로컬 재현에 근거한다.

기존 pinned base의 실제 APT policy와 [Ubuntu 공식 보안 공지](https://ubuntu.com/security/notices/USN-9015-1)에 일치하는 `21.0.13.0.3+1-1~22.04.1`로 builder pin을 갱신했다. **캐시 없는 전체 Backend Docker 빌드·Java 21 컴파일·bootJar·비root runtime 이미지 생성이 종료 코드 0으로 성공**했다. 실제 DB·기존 볼륨·운영 서버는 사용하거나 변경하지 않았다. 이 빌드는 서버 기동·실제 DB migration 검증을 뜻하지 않는다.

QA 실행기에는 build exit에만 적용되는 순수 고정 코드 분류를 추가했다. AST로 함수를 가져오는 `production-qa-result-export.test.ps1`의 **42개 isolated 검사**가 통과했다. 구·신 JDK revision 미존재, BuildKit 접두사/CRLF, 알 수 없는 오류·다른 패키지·불완전한 진단·비문자열 입력과 비밀 sentinel을 포함하며 모든 출력 stream에 고정 코드 한 개만 나오는지 확인한다. 비빌드 exit·start/timeout·릴리스 export 7필드·기존 58개 통합 검사 계약은 유지한다. 상세 Docker 출력의 공개·QA 폴더 artifact 업로드는 추가하지 않았다.

로컬 진단 로그는 ignored `.local/ci-container-build-20261114/`에 보관한다. 수정 커밋의 새 원격 Backend/Frontend·합성 컨테이너·백업 회귀 결과는 PR #42의 동일 HEAD CI에서 확인한다. 최초 UI 커밋의 6개 성공 결과를 새 수정의 전체 CI 성공으로 대신하지 않는다. main 병합·이미지 발행·운영 배포는 별도 단계다.

## 2026-11-14 달력 표시와 iOS 날짜 입력 폭

모바일 라벨 여백 후속 조정은 CSS만 변경했다. production webpack 빌드를 통과했고 최신 합성 미리보기의 실제 320/393/430px에서 카드 테두리 포함 위·왼쪽 19px(안쪽 padding 18px), 라벨~월 제목 4px, 44×44px 월 이동 버튼과 제목 비겹침·가로 넘침 없음을 확인했다. 1440px에서는 기존 위 21px·왼쪽 17px·제목 간격 18px 배치를 유지했다. 측정 요청 직후 이전 320px 상태가 반환된 한 건은 중복 증빙에서 제외하고, 393px는 실제 적용 폭을 재확인했다. `calendar-mobile-spaced-393.png`와 `calendar-spacing-checks.private.json`을 같은 ignored 폴더에 보관한다. 단순 CSS 간격 조정에는 새 테스트를 추가하거나 기존 441건을 다시 실행하지 않았으며, 아래 441건은 직전 아이콘·라벨 수정의 실행 결과다.

후속 시각 정정에서는 밝은 하늘색 상단·연한 격자·네모 바디의 SVG로 바꾸고 `MONTHLY NOTE`를 공통 월간 컴포넌트로 옮겼다. 같은 441건·타입·lint·production webpack 빌드를 다시 통과했으며, 최신 loopback 빌드의 393px 펼친 달력과 1440px PC 달력에서 동일 아이콘·월 제목 위 라벨 1회 표시를 확인했다. 새 캡처는 같은 ignored 폴더의 `calendar-mobile-corrected-393.png`와 `calendar-desktop-corrected-1440.png`다. 실기기/운영 반영 범위는 아래와 동일하다.

프론트 타입 검사·lint·전체 Vitest **26파일 441건**과 production webpack 빌드 **20 routes**를 통과했다. 월간 달력의 일요일 시작을 월/연도 경계·윤년으로 확인하며, 같은 SVG의 PC/모바일 사용과 날짜 스트립의 실제 요일·월요일 기준 주간 계산 보존을 검사한다. UI 전용 수정으로 Backend·DB migration·업무 정책·API는 변경하지 않았고 백엔드 테스트는 재실행하지 않았다.

실제 frontend standalone 빌드에 loopback의 **GET 전용 합성 API**를 연결해 PC/모바일 브라우저에서 확인했다. 실제 개발/운영 DB·계정·세션·예약은 사용하지 않았으며 합성 API는 모든 쓰기를 405로 차단한다.

- 320/375/393/412/430px: 연습 날짜 입력의 좌우 끝과 아래 이전/다음 버튼 전체 폭이 일치했다. 두 날짜 입력은 `appearance: none`·`border-box`·최소 폭 0이며 이력 입력은 카드의 padding 안쪽에 들어갔다. 문서 가로 넘침은 없었다.
- 768/1440px: 날짜와 두 이동 버튼의 기존 한 줄 배치를 유지하고, 이력 입력도 카드 안쪽에 들어갔다.
- PC 월간 달력·모바일 펼친 달력: 공통 SVG, 일~토 머리글, 2026년 11월 1일의 일요일 열을 확인했다. 모바일에서 11월 15일 선택 후 열린 달력의 해당 날짜·내 공연조 고정 예약 요약을 확인했다. 메인 기간 아래에는 `20초마다 갱신`만 표시했다.
- 이전 날의 첫날 비활성화·다음 날 이동·이전 날 복귀를 확인했다. 브라우저 자동화의 네이티브 date `fill`은 표시값을 바꾸지만 React 상태에 확정되지 않아, 이 방식의 마지막 날짜 버튼 경계와 이력 날짜 변경을 통과로 기록하지 않는다. 기존 `type=date`·min/max·onChange는 소스 대조로 보존을 확인했다.

ignored 증빙은 `.local/mobile-calendar-date-2026-11-14/`의 폭별 측정 JSON·날짜 동작 기록·PC/모바일 PNG에 보관한다. **Chromium의 반응형 폭 검증이며 실제 iPhone Safari/홈 화면 앱·Android 실기기 확인을 대신하지 않는다.** iPhone의 OS 날짜 입력 기본 렌더링과 기존 `width: 100%`의 조합을 넘침 원인으로 판단해 폭 규약을 명시했으나, 실기기 최종 확인은 남아 있다. 해당 기기에서 연습 날짜와 이력 날짜 선택창 열기·선택 확정·이전/다음 이동 및 카드 양쪽 여백을 확인한다. GitHub 게시·운영 반영은 이번 로컬 수정 뒤의 별도 단계다.

## 2026-11-06 새벽·오전 반복 고정 배정 검증 수정

[반복 고정 배정](RECURRING_ASSIGNMENTS.md)의 B11~B22 클라이언트 거절 회귀를 추가했다. 수정 전 신규 입력/충돌 36건과 예약 변경/교환 응답 24건이 실패하는 것을 재현하고, 수정 후 Frontend 전체 435건·타입/lint/production 빌드를 통과했다. 유효한 새 코드와 잘못된 코드·객체·프로토타입 키를 함께 검사한다.

전용 Testcontainers PostgreSQL에서 `RecurringAssignmentIntegrationTest` 59건(신규 26개 포함)·`TimeBlockTest` 2건, 총 61건을 통과했다. 정규조/추가조 × B11~B22의 preview/create/update, 점유 6개·60분 면제/0한도·반복 개방 중복 방지와 충돌 원본 보존을 확인한다. 별도 합성 앱의 실제 브라우저에서 추가조 화요일 B11 생성/회차 4개, B22 수정 미리보기와 B11 충돌 표시·확정 차단을 확인했다. 기존 운영/개발 DB와 볼륨은 테스트 대상으로 사용하지 않았으며 이번 수정의 원격 CI·운영 배포는 아직 실행하지 않았다.

## 2026-11-04 전일 시간 블록·달력 요약 — 로컬 검증 완료

[전일 시간·달력 요약](FULL_DAY_BOOKING_CALENDAR.md)에 실제 결과와 제한을 기록했다. Backend 최초 전체 380건 중 기대값/격리 migration 설정 6건을 수정하고 영향 5개 class 85건을 다시 통과해 고유 380건이 최종 통과했다. Frontend 351건·타입/lint/빌드, 최종 CSS 변경 후 관련 22건·lint/빌드를 통과했다. 실제 격리 V13 서버와 320/393/1440px 브라우저에서 22블록·682슬롯·달력 5예약 중 소속 2팀 강조·달력 열린 채 날짜 전환·자정 예약 확정을 확인했다. Python 백업/복원 31/61/30건, Node 38건, PowerShell 26건도 통과했다. 아래는 확인 범위이며 실제 브라우저 강제 오류·전체 키보드·실기기 Push, 새 58항목 전체 컨테이너 검사와 실제 V13 암호화 dump/독립 복원은 아직 실행하지 않았다. 이전 rc.5의 운영 31일 배포와 이번 V13 실제 적용/배포를 구분하고 실제 개발/운영 DB·회원 데이터·기존 볼륨을 검증 fixture로 사용하지 않는다.

- 격리 V12에 기존 합성 예약·점유·고정 회차·계보·한도·세션을 만든 뒤 V13 한 번 적용, 기존 B01~B10 및 참조/시각/이력 불변과 새 B11~B22만 추가됨을 대조한다. fresh V1~V13과 확장 제약의 잘못된 코드/시각 거부도 확인한다.
- 00:00~18:00의 60분 18개·기존 야간 90분 4개, 실제 시간순 22블록과 31개 준비 날짜의 682개 응답 슬롯을 확인한다.
- 새벽/오전 생성·변경·교환·반복 배정과 일일 개인/팀 각각 120분을 실제 PostgreSQL로 검증한다. B22→B01의 코드 번호와 무관한 인접 판정, B10 종료→다음 날짜 B11 시작의 자정/한도 경계와 두 악기 교환 예외를 포함한다.
- 기존 잠금·충돌·고정 면제·취소/변경/교환 회차 예외·날짜 개방·재시도·중복 방지·시작 알림 회귀를 확인한다. 기존 V12 백업의 복원과 새 V13/22블록 백업 검증 계약을 구분해 검사한다.
- PC·모바일 칸의 이용 가능 악기 수 문구 제거와 높이 감소, 빠른 예약 설명 제거·필수 예약 UI 보존을 확인한다.
- 달력 선택 날짜의 확정 예약만 시간순 노출, 개인 공유 한 행 요약·식별정보 미노출·기존/새 블록 시간 정렬·현재 복수 소속 강조를 확인한다. 같은 이름의 미소속 팀·본인 개인 예약·관리자 미소속 팀은 강조하지 않는다.
- 모바일 달력을 펼친 채 날짜를 바꾸고 새 요약이 바로 갱신되는지, 빈 날/준비 중/미조회/실패 캐시를 구분하는지 실제 브라우저에서 확인한다. 31일 마지막 날짜·00시·월/연도 경계·가로 넘침·키보드 진입과 기존 상단/하단 탐색도 확인한다.
- Backend 빌드/테스트·Frontend 타입/lint/테스트/production build·합성 컨테이너와 백업 회귀의 실제 실행 결과·재검증·미실행 범위를 최종 기록한다. 현재 문서만으로 V13 실제 적용·운영 배포·실기기 Push 검증을 완료 표시하지 않는다.

## 2026-11-03 예약 가능 기간 31일 확장

서울 오늘~오늘+30일의 포함 31일로 예약·변경·교환·반복 날짜 개방과 화면 안내를 맞췄다. 오늘+30일 허용/오늘+31일 거절, 31일 조회 허용/32일 거절, 자정 이동·월/연도 경계, 고정 회차 우선 반영·중복 방지와 기존 예약 예외 보존을 격리 PostgreSQL 및 프론트 테스트로 검증했다. Backend는 전체 실행 후 알림 회차 기대값 1건을 보완하고 해당 suite를 재검증해 고유 371건 최종 통과, Frontend 340건·타입·lint·production build와 Backend bootJar를 통과했다. 상세 실행·재검증 과정은 [예약 기간 확장](BOOKING_WINDOW_EXPANSION.md)에 기록한다. 기존 운영 DB·중지한 개발 원본은 사용하지 않았고 기존 Docker 17개 컨테이너·13개 볼륨 메타데이터를 보존했다. worker 시작/자정/catch-up 콜백은 격리 DB에서 검증했으며, 운영 적용·새 코드의 운영 재부팅·실제 기기 Push 수신은 이번에 실행하지 않았다.

## 2026-10-30 후속 모바일 두 줄 상단

타입·lint·최종 production webpack 빌드(20 routes)를 통과했다. 실제 loopback standalone/합성 응답으로 로그인 전후 320/375/390/393/430/460/767px 14상태에서 요청 폭=실제 폭·제목 한 줄/잘림 없음·제목/배지 비겹침·가로 넘침 없음을 확인했다. 로그인 후 계정의 설명 줄 세로 중앙/오른쪽 끝 정렬·현재/hover 투명 배경/테두리0/굵기700, 768px 양쪽 상태, 1560px 양쪽 상태도 확인했다. 로그인 PC의 상단/브랜드/메뉴/직접 링크 위치·크기는 수정 전후 정확히 일치했다. 새 393px 저장 전체 캡처도 다시 열어 확인했다. [최종 UI 기록](DIARY_UI_REDESIGN.md)을 따른다. 아래 3px/44×44px·제목 자연 줄바꿈은 최초 구현 이력이며 실제 인증/DB·기기 Push·운영 배포·원격 CI를 검사한 결과로 확대하지 않는다.

## 2026-10-30 모바일 상단 여백

타입·lint·production webpack 빌드(20 routes)를 통과했다. DB 없는 loopback 합성 응답과 실제 frontend standalone 빌드의 브라우저 검사에서 로그인 전/후 각각 320/375/390/430/460/767/768/1560px, 16개 화면의 제목·설명 3px 간격·같은 시작점·비겹침·가로 넘침 없음·계정 44px 터치 영역을 확인했다. 본문 인증 진입·하단 더보기/상단 계정 이동과 콘솔 오류 0개도 확인했다. [UI 실행 기록](DIARY_UI_REDESIGN.md)을 따른다. 실제 인증/예약 업무·DB·기기 Push·운영 배포·추가 원격 CI를 검사한 결과로 취급하지 않으며 기존 전체 회귀 테스트를 이번에 재실행한 것으로 합산하지 않는다.

후속 정정: 최초 부분 캡처 저장본의 깨짐과 16항목의 폭/회원 상태 중복을 확인해 해당 증빙을 무효 처리했다. 요청 폭=실제 폭과 예상 회원 상태를 각각 검증하고 결과를 즉시 직렬화한 새 16개 고유 조합 검사는 통과했다. 새 전체 캡처 파일을 다시 열어 실제 저장 상태까지 확인했으며 최초 실패 기록은 삭제하지 않았다.

## 2026-10-29 실제 이전·공개 전환

최종 원본·운영 후보·정확한 S3 version의 PC 독립 복원 사이 전체 행·29시퀀스·Flyway·집계·무결성·한정된 논리 schema 대조를 완료했다. rc.3 실제 앱의 HTTPS/health·보호 API·설치 자산·API/HTML 캐시·보안 헤더, 5개 플래그·15일 날짜 개방·작업 복구와 최종 새 hourly 백업/감시를 확인했다. 기존 로그인·전체 관리자 권한·명단·팀은 사용자가 직접 확인했다. 최신 선택 34파일 설정 암호문의 별도 Windows 인증/디스크 복원·ACL·임시 평문 정리와 실제 서버 내용/Linux metadata 일치도 통과했다. 최초 Backend metadata 해시 불일치와 명시적 Compose/이미지 계약을 통한 후속 확인의 차이, 백업별 복원 시점은 [실제 실행 기록](DATA_MIGRATION_CUTOVER.md)에 남긴다.

운영 origin의 실기기 Push 수신·새 VM Linux 재난 복구·새 암호문 PC 밖 사본 확인·추가 GitHub/원격 CI는 완료로 보고하지 않는다. 전체 Backend/Frontend 회귀를 이번 운영 실행에서 재실행한 것으로 합산하지 않는다. 아래 날짜별 미실행 문구는 해당 시점의 결과다.

## 2026-10-29 실제 개발 데이터의 독립 로컬 복원

정확한 개발 원본을 읽기 전용 exported snapshot으로 백업하고, 저장 암호문 인증·변조 거부 후 새 network-none PostgreSQL/빈 볼륨에 실제 복원했다. 39테이블 내용/집계·29시퀀스·Flyway V1~V12·관계 무결성·NOLOGIN 최소 소유자 매핑·원본/기존 Docker 자원 보존을 확인하고 새 대상만 중지했다. 최초 schema 문자열 지문은 불일치였으며, 전체 metadata의 40개 literal-array cast·1개 지정 OR 결합 차이만 분리 검증했다. native 배열 33종 값/타입과 3값 OR 27조합, archive 보호 13개·schema 규칙 보호 24개를 통과했다. [실제 결과와 제한](DATA_MIGRATION_PREPARATION.md)을 따른다. 운영 이전·앱/로그인/Push·전역 DB 자격증명/ACL 복제·전체 RPO/RTO 검증이 아니며, 실제 전환 시 최종 snapshot은 다시 확보해야 한다.

## 2026-10-28 최신 설정 복구본·새 코드 재부팅

34파일 새 암호문의 별도 Windows age 인증·새 폴더 디스크 복원·내용/ACL 대조와 임시 평문 0개, 실제 서버 내용/uid/gid/mode 일치를 확인했다. 실제 재부팅 후 두 DB의 각 39테이블·29시퀀스·Flyway V1~V12·데이터/인증/권한, 컨테이너 7개·볼륨 6개·설정·4개 timer를 대조했다. 기본 bridge ID 한 건은 모든 정의와 사용자 정의 네트워크 ID 불변을 확인한 한정 예외로 기록한다. 두 백업의 18시 정규 자동 실행·후속 지표와 새 운영 암호문의 PC exact-version 다운로드 대조, 독립 CloudWatch의 snapshot 나이 초기화·경보 OK를 확인했다. 재개 후 저장된 설정 암호문 SHA·age 인증·내부 34파일 재검사와 같은 부팅 상태의 전체 보존 감사도 통과했다. 상세 시각과 경계는 [실행 기록](OPERATIONAL_SETTINGS_REFRESH_REBOOT.md)을 따른다. 이 결과는 정각 누락 catch-up·강제 PG 지연/timeout의 실제 서버 시험, Linux 소유권 복원 재현·전체 재난 복구·실회원 이전·앱 공개를 뜻하지 않는다.

## 2026-10-28 재개 후 정규 실행 관측

수동 재실행 없이 systemd journal·성공 상태·timer trigger를 읽어 새 코드의 **00시~09시 hourly 10회 성공**과 최근 **09:00:28 snapshot·09:00:31 원격 검증**, **09:37:22 신선한 metric**을 확인했다. 09:38:16 보존 감사와 HTTPS 준비 페이지 TLS/200 재검사도 통과했다. 아래 10월 27일 단발 실행의 관측 한계를 이 후속 결과와 구분하며, 새 코드의 재부팅/catch-up·강제 지연/timeout은 실제 서버에서 검증하지 않았다. [실제 결과](OPERATIONAL_READINESS_SERVER_VALIDATION.md)를 따른다.

## 2026-10-27 준비 대기 코드 실제 운영 적용·새 암호문 복원

main `351bf69`·main CI 7개 job 성공 후 운영 실행자 한 파일만 기존 lock 아래 교체했다. 로컬 fake filesystem 21개·격리 Linux 실제 POSIX 6개, 실제 서버 `validate`·자동 start 없는 `ready`·systemd backup/metric을 통과했다. **23:20:56 KST** 새 snapshot·**23:20:59 KST** hourly exact-version 원격 검증과 기존 weekly 보존, CloudWatch 5분 bucket의 새 snapshot 나이 반영·기존 경보 OK를 확인했다. **23:34:13 KST** 보존 재검사에서 7컨테이너·6볼륨·두 DB 각 39테이블/29시퀀스·Flyway/데이터/권한, 선택 34파일 중 변경 대상 외 33파일·기존 별도 33파일·4개 timer를 보존했다.

이번 새 hourly 암호문 21,600bytes의 VersionId/SHA 대조 후 PC의 새 network none PostgreSQL 17.11/새 볼륨에 Windows age 메모리 bridge로 실제 복원해 schema·행/시퀀스/Flyway 지문·최소 권한 소유권과 기존 Docker 메타데이터 보존을 확인했다. 복구키 서버/컨테이너 전달·평문 archive 디스크 저장·기존 DB 복원은 없다. 수동 단발 service 실행이며 새 코드의 자연 hourly/재부팅 catch-up·강제 지연/timeout 또는 Linux 복원 CLI 전체 실행으로 확대하지 않는다. 서버 재부팅·시간 조작·실제 개발 DB 접속·실회원 이전·공개 전환·추가 GitHub 게시와 최신 설정 암호문 갱신은 수행하지 않았다. [실제 실행 결과와 다음 경계](OPERATIONAL_READINESS_SERVER_VALIDATION.md)를 따른다. 아래 로컬 검증 당시 미적용 설명은 해당 실행의 이력이다.

## 2026-10-27 운영 PG 준비 대기·제한시간 보완

최대 120초 monotonic 준비 예산·개별 Docker/SQL 최대 10초·최종 SQL 예산 공유, 매 poll의 정적 target 선검사, 자동 start 금지와 직접 `backup` guard를 검증했다. 시간 후퇴 3개를 포함한 최종 운영 백업 회귀 **Windows/Linux 각각 57개**, 복원 각각 28개, Linux 기존 합성 백업 27개·기존 준비 21개를 통과했다. 최종 native 통합 **외부 4항목·원본 37항목·독립 복원 7항목**은 실제 2초 PG 기동 지연과 2초 timeout의 이전 성공/주간/객체 보존·PG 없는 metric·복귀 후 백업·별도 PG 복원을 포함하며, 소유 시험 자원 정리와 기존 Docker 메타데이터 보존도 확인했다. UTC 후퇴 3개는 준비 대기 중 2개의 AWS 호출 전 거부, identity 조회 중 1개의 읽기 전용 STS 한 번 뒤 capture·dump·업로드 전 거부와 이전 성공 보존을 확인한다.

보완 뒤 비특권 QEMU guest의 실제 PID 1 systemd `Persistent` **18항목을 최종 통과**했다. hourly 누락 실행·PG 지연 후 실제 dump/age·55초 동안 timer 재시작 중복 없음·기본 120초 준비 timeout·이전 성공/객체 및 원본 보존을 포함한다. timer 활성화→첫 백업 완료 **20.863초**, overlap lock 확인 뒤 timeout 관측 **117.961초**이며 전체 RTO나 120초 예산 변경을 뜻하지 않는다. systemd 252.39·Python 3.13.17·PG 17의 격리 환경이고 Docker/AWS는 shim이므로 실제 Ubuntu 24.04 운영 OS나 AWS와 동일한 시험으로 확대하지 않는다. 호스트·guest OS clock은 변경하지 않았다. 느린 부팅의 자연 정각 오판을 막는 시간 창 helper는 첫 timer 등록 직전 최대 241초 자연 대기로 보완했고 **Windows/Linux 각각 7개 회귀**를 통과했다. 최종 VM의 실제 대기는 0초이며 241초 경계는 fake clock으로 검증했다. 소유 시험 자원 정리·기존 Docker 메타데이터 불변도 확인했다. CI는 기존 운영 DB 백업 job의 QEMU step·30분 제한·관련 경로 필터와 별도 fake 전송 job의 helper 회귀를 연결했으며 원격 실행은 하지 않았다. [검증 상태와 제한](OPERATIONAL_READINESS.md)을 따른다. 실제 운영 서버는 이전 실행자를 유지하며 이번 서버 적용·AWS/실제 개발 DB·키/설정/암호문 변경·앱 전체 재시험·원격 CI·GitHub 게시를 수행하지 않았다. 기존 실제 재부팅 기록과 이번 로컬 guard 검증을 구분한다.

## 2026-10-27 실제 서버 백업·서버 밖 복원

실회원 없는 새 운영 스키마의 실제 Flyway V1~V12·39테이블·29시퀀스, S3 exact-version 암호문을 PC의 새 PostgreSQL/볼륨으로 복원한 행·시퀀스·Flyway·소유권 대조, 실제 systemd backup/metric 성공과 ALARM/OK 이메일 양쪽 실수신을 확인했다. 운영 timer 활성화·실제 발화 범위와 선택 34파일 설정 복구본의 서버 대조·Windows 디스크 복원·ACL·임시 평문 정리 결과는 [실제 실행 기록](OPERATIONAL_SERVER_VALIDATION.md)을 따른다.

Windows 인증/다운로드 bridge의 호환성 보완 후 관련 오프라인 회귀 **35개(17+18)**를 재검사했다. 기존 Backend·Frontend 전체 테스트를 이번 서버 적용에서 재실행한 것으로 보고하지 않는다. Linux 복원 CLI 전체 실행·전체 서비스 RPO/RTO·실회원 이전·공개 전환과 구분한다. 아래 날짜별 합성 검증과 미실행 설명은 당시 이력이다.

## 2026-10-26 운영 DB 백업·독립 복원·감시

기존 합성 전용 백업의 제한을 유지하고 별도 운영 실행자의 설정·원본/대상 보호·인증·재시도·이전 성공 보존·감시를 회귀 검사했다. 새 PostgreSQL 원본과 별도 PostgreSQL 복원 엔진·새 볼륨에서 실제 MVCC snapshot·`pg_dump`·age v1.3.2 암호화/인증·단일 트랜잭션 복원과 테이블/시퀀스/Flyway/소유권 대조를 수행했다. 최종 검사 수와 증빙·실패 보완은 [운영 DB 백업 검증](OPERATIONAL_DATABASE_BACKUPS.md)에 기록한다.

fixture는 일반 합성 테이블과 수동 Flyway 이력으로 구성하며 실제 앱 migration·실제 회원 데이터를 사용하지 않는다. Docker 명령 전달은 대상 컨테이너에 한정한 adapter, S3 버전 저장/CloudWatch 전송은 로컬 simulator, 주기 호출은 짧게 제어한 scheduler다. 실제 AWS/SNS 이메일·운영 서버 systemd 타이머·다른 물리 호스트의 재난 복구·원격 CI를 통과한 결과로 확대하지 않는다. 기존 DB·Docker 자원·16/25파일 설정과 암호문 보존 및 시험 자원 정리를 확인한다.

후속 사용자 승인으로 변경 검토·커밋·Push·main 대상 초안 PR·원격 CI 확인을 진행한다. 최신 원격 검증 결과는 해당 초안 PR의 동일 HEAD 검사를 따르며, 위 로컬 결과를 원격 CI 성공으로 대신하지 않는다. 실제 AWS/SNS·운영 서버 적용·데이터 이전·공개는 이 게시 승인에 포함하지 않는다.

## 2026-10-25 권한 설정 암호화 복구본

기존 실제 비활성 값을 유지한 새 25파일 묶음을 age v1.3.2로 암호화하고 독립 Windows 복원했다. **실제 암호화/복원·실패 거부 114검사**, **원본과 복원 사본 정적 참조 각각 154검사**, **격리 Linux 권한 재현 96검사**를 통과했다. 새 암호문은 13,012bytes이며 전체 내용·크기·SHA·Windows native ACL과 기존 원본/암호문 보존을 확인했다. 임시 복원 평문 26파일·시험 컨테이너는 정리했다.

Windows archive의 uid/gid 기록은 운영 소비자 소유권 적용 결과가 아니다. Linux에서는 검토된 고정 소유권/모드를 재현하고 복원한 master로 runtime 사본을 재생성·대조했다. 범용 restore의 자동 chown, 실제 앱/DB 실행, 서버 적용·AWS 변경·원격 CI와 구분한다. [실행 결과와 제한](RUNTIME_SETTINGS_RECOVERY.md)을 따른다. 기존 백업 도구·앱 코드를 바꾸지 않았으므로 이번 단계에서 기존 회귀/앱 테스트를 재실행한 것으로 보고하지 않는다.

## 2026-10-25 비밀파일 소비자 권한

새 Linux root helper 회귀 **18개(건너뜀 0)**와 실제 Linux 파일 bind·Compose 참조·고정 PG 초기화/인증/재시작·rc.3 Backend entrypoint 권한/재로딩·정리의 통합 검사 **18개**를 통과했다. Windows portable 단독 실행은 2개 통과·POSIX 16개 skip이므로 Linux 결과와 구분한다. 이미지 발행 계약은 37개 통과·Windows 링크 권한 1개 skip, CI actionlint는 통과했다. 초기 두 하네스 실패와 보완, 정확한 실행 환경·기존 환경 보존·mock Java의 범위는 [RUNTIME_SECRET_PERMISSIONS](RUNTIME_SECRET_PERMISSIONS.md)를 따른다. 실제 개발 DB·운영 서버·Spring/Flyway·원격 CI는 실행하지 않았다.

## 2026-10-24 후속 — 비활성 운영 설정·scope 분리

설정 복구 도구의 신규 `inactive-production-settings`는 pack·restore의 명시적 opt-in, v2·정확한 boolean/상태, 기본 v1 응답 호환과 키/경로 보호를 검사한다. fake age 회귀는 기존 27개에 14개를 더한 **41개 중 40개 통과·hardlink 1개 건너뜀**이다. workspace의 전용 TEMP/TMP를 사용했으며 실제 DB·Docker 엔진·AWS를 호출하지 않았다. 기존 hardlink skip을 통과로 합산하지 않는다.

별도 실제 age v1.3.2 검증에서는 새 설정 **16파일**을 암호화하고 새 Windows 폴더에 인증 복원했다. 전체 SHA·원본 불변·native ACL, 원본과 복원 각각 **51개 정적 설정 검사**를 통과했다. 기본 pack/restore의 신규 범위 거부·변조·절단·다른 키·기존 destination 등 실제 실패 6종도 거부했다. Compose는 정적 config 렌더링만 했으며 컨테이너·DB·볼륨 생성이나 네트워크 공개는 없다. 초기 검사 하네스의 로컬 실행 파일 경로/JSON 숫자 표현 오류는 하네스만 고쳐 재확인했다. 실제 Linux 복원·새 원격 CI·운영 앱 검증은 미실행이다. [실행 결과와 제한](INACTIVE_PRODUCTION_SETTINGS.md)을 따른다.

## 2026-10-24 게시 준비 — 로컬 회귀·새 CI

게시 전 독립 검토에서 DB 백업 **27개**, 기존 합성 PG readiness **21개**가 통과했다. 설정 복구는 Windows 예약 장치 별칭(`CONIN$`/`CONOUT$`)·위 첨자 COM/LPT의 대소문자/확장자/중첩 경로 거부를 보완하고 새 회귀를 추가해 **27개 실행 중 26개 통과·hardlink 1개 건너뜀**이었다. 새 회귀는 32개 인증된 fake archive에서 복원 폴더 생성·쓰기 전 거부를 확인한다. 건너뜀은 로컬 sandbox 파일 시스템의 hardlink 생성 제한이며 통과로 집계하지 않는다.

기본 OS TEMP가 fixture 쓰기를 거부한 최초 실패는 환경 실패로 보존했고, 프로세스의 TEMP/TMP/TMPDIR을 새 workspace `.local` 시험 폴더로 제한하여 재실행했다. 실제 DB·Docker·AWS·네트워크를 호출하지 않은 오프라인 검사이며 기존 서버의 실제 복원/재부팅 검사와 구분한다. 소스 보완 후 원격 서버의 helper를 재설치하거나 기존 archive를 덮어쓰지 않았다.

`.github/workflows/ci.yaml`에 **Synthetic backup and recovery guard tests**를 추가하고 세 도구·회귀 파일의 경로를 push/PR 필터에 포함했다. Ubuntu 24.04에서 DB 백업·설정 복구·readiness의 총 **75개**를 실행하며 기존 Backend·Frontend·합성 컨테이너·발행 계약 job도 유지한다. actionlint 정적 검사는 통과했다. 원격 실행 여부·hardlink를 포함한 실제 결과는 해당 초안 PR의 현재 HEAD CI를 따르며 job 추가만으로 원격 성공을 주장하지 않는다.

[PR #28의 첫 Linux CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/40073855916)에서 DB 27개와 설정 hardlink/예약 장치명 검사는 통과했으나, 자식 프로세스 실패 시험이 `sys.executable`의 심볼릭 링크를 사용해 의도한 실패 경로 전에 링크 거부에 걸렸다. 테스트에서만 실제 실행 파일의 정규 경로를 사용하도록 보완했고 운영 코드의 링크 거부는 유지했다. 해당 시험 1개와 로컬 전체 27개(26개 통과·hardlink 1개 건너뜀)를 다시 확인했다. 최초 실패를 보존하고 새 HEAD의 Linux 결과를 별도로 확인한다.

## 2026-10-24 최신 — 실제 VM 재부팅·hourly 백업

| 검증 | 결과·실제 범위 |
|---|---|
| readiness 오프라인 | fake Docker 기반 **21개 통과**. 정확한 기존 합성 PG만 시작하고 ID/label/이미지/볼륨/공개 포트/상태 불일치·시간 초과·비밀 출력 방어 검사 |
| 실제 source unit | systemd 정적 검증·enabled/active, 부팅 journal의 기존 합성 PG 시작 확인. QA Compose와 원본 합성 PG의 `restart: no` 유지, 컨테이너 5개 각각의 기존 정책 불변 |
| VM 실제 재부팅 | 새 boot ID, 기존 컨테이너 5개 ID/이미지/mount/restart 정책과 전체 볼륨명 일치. PG·공개 준비 Caddy healthy, QA 앱 3개 중지 |
| 실제 보존 | 원본 설정 30파일 SHA·39개 테이블 행 지문·29개 시퀀스·Flyway V1~V12 전체 이력·역할/pg_authid/ACL 지문 동일. 비공개 부팅 후 **16항목 통과** |
| 실제 hourly 실행 | 원래 타이머가 **16:00:18 KST** 실행, **16:00:24 KST** 새 S3 시간별 객체 exact-version Head/Get·크기/SHA 검증 완료. 같은 주 주간본 유지. 부팅 후 수동 실행·축약 trigger 없음 |
| 부팅 metric·외부 감시 | 현재 부팅 journal의 metric-published/stale:false·서비스 success/종료 0, 16:01:00 KST 새 datapoint(백업 나이 약 1.37분), 경보 원래 설정 보존·최종 OK |
| HTTPS·플랜 | 기본 인증서 검증 GET200·공개 준비 화면 문구, 읽기 전용 플랜 API FREE·ACTIVE |
| 추가 설정 복구 | 새 자산 3파일 별도 age 암호문 **4,356bytes**, 원본 불변·서버/PC 전체 SHA 일치·Windows age 인증 복원·3파일 disk SHA·현재 사용자/SYSTEM native ACL 확인 |

AWS Basic 계정·결제 문의는 접수했으며 답변 대기다. 기존 30파일 archive는 보존하고 추가 3파일 archive와 함께 쓰며 단일 33파일 archive로 다시 만든 것이 아니다. 추가 복구는 Windows 실제 복원이며 helper 자체 Linux restore·자동 활성화·S3 설정 업로드는 없다. 유료 플랜/Support 전환·실회원 DB 접근/이전·앱 공개는 하지 않았다. 이 결과는 장시간 장애·90분 경보 수신 지연·전체 RPO/RTO 달성을 뜻하지 않는다. [OPERATIONS_REBOOT_VALIDATION](OPERATIONS_REBOOT_VALIDATION.md)에 정확한 범위와 점검 중 자동 시작 중단 절차를 기록한다. 아래 문의 미전송·재부팅/실제 hourly 미검증 설명은 선행 단계의 실행 경계다.

## 2026-10-24 이전 단계 — 준비 설정 암호화·복원 검증

`scripts/configuration-backup.py`·`.test.py`의 **26개 fake 검사**와 별도 읽기 검토를 완료했다. 실제 서버의 allowlist 30파일을 age v1.3.2로 암호화한 **64,967bytes**를 PC에 암호문만 전송하여 SHA를 대조하고, 새 Windows private 폴더에서 30파일 disk SHA·크기·현재 사용자/SYSTEM native ACL을 확인했다. 비공개 통합 **21개 검사**에는 참조 파일 map·QA 역할/DB 비밀번호 구분·worker/Push OFF·빈 VAPID·rc.2 원본/rc.3 배포 출처, 실제 변조/절단/다른 키/기존 destination 거부·부분 폴더 0·비밀값 stdout 0을 포함한다.

별도 Linux 검증은 기존 PG17 이미지의 `network=none`·tmpfs·read-only·sh 파일 도구로 30파일 SHA·mode·uid/gid를 재현한 것이다. **실제 DB 시작·호스트 mount·DB volume 사용·helper 자체 Linux restore 실행은 하지 않았다.** 일회 도구 컨테이너 자동 제거와 기존 컨테이너 ID·볼륨명 보존을 확인했다. 원본 수정·설정 활성화·실회원 DB 접근·S3 새 업로드·새 AWS 자원 생성도 없다.

이 수동 archive는 실제 기술 자격증명을 포함하며 기존 DB 자동 3파일 백업과 별개다. TLS/age/SSH 개인키·root API 키는 제외했고 원래 복구 키의 recipient 유도를 확인했다. **2026-10-24 PC 밖 복구 개인키 직접 보관·사본 확인 완료를 사용자에게 확인**했으며, 에이전트가 외부 사본을 직접 읽은 검증은 아니다. 당시 통합 시험 결과는 후속 사용자 확인으로 덮어쓰지 않는다. 현재 QA env의 이전 복원 대상 참조를 보존하여 향후 활성화 전 대조해야 한다. 새 실서비스용 DB/VAPID 생성·자동 설정 백업·전체 RTO·실회원 이전/공개는 미완료다. 상세 계약·실제 시험/제한은 [OPERATIONS_CONFIGURATION_RECOVERY](OPERATIONS_CONFIGURATION_RECOVERY.md)를 따른다.

## 2026-10-24 이전 단계 — 합성 정기 백업 실제 검증

| 검증 | 결과·범위 |
|---|---|
| 오프라인 실행기 | fake Docker/AWS/age/DB 회귀 **27개 통과**. 실제 외부 연결과 별개이며 기본 Windows sandbox 임시 폴더 권한 실패는 workspace TMP 재실행으로 원인을 분리 |
| 실제 서버·S3 | 합성 snapshot·dump·age 암호화·정확한 VersionId의 Head/Get·크기/SHA 일치. 중복 Put 412, 버전 삭제·보존 변경·외부 prefix·다른 metric namespace 거부. 이전 정상 객체 보존 |
| 서비스·타이머 | 백업·metric 단발 서비스 성공, 두 타이머 enabled/active·재시작 후 상태/주간본 보존. runtime 10초 trigger로 새 성공 시각·S3 시간별 객체 생성과 주간본 유지를 확인하고 원래 hourly 설정으로 복구 |
| 실패·복구 | 합성 DB 실제 정지 후 백업 실패·이전 성공 보존, 동일 manifest로 DB 재기동 후 복구 확인 |
| 경보·실수신 | 격리된 빈 성공 상태로 stale ALARM→정상 OK 복귀, 양쪽 SNS action 성공 및 사용자 ALARM·OK 메일 수신 확인 |
| 미수신 평가 | 동일 경보의 데이터 없는 시험 차원에서 약 50.35초 후 missing datapoint breaching ALARM 확인. 원래 차원·집계/평가·활성 설정을 모두 복원하고 최종 OK·SNS action 성공 확인 |
| S3 암호문 PC 독립 복원 | **10개·19.477초 통과**. 새 PostgreSQL 17.11 엔진/볼륨/내부 네트워크·호스트 포트 없음. 39개 테이블 전체 행·세션 지문, 29개 시퀀스, Flyway V1~V12, 제한 역할/소유권, PG 실제 stop/start 후 동일성 확인. 정상 종료·자원 보존·기존 개발 DB 미접근 |

백업 QA 원본은 **rc.2 / `8b24285`**이며 새 배포용 **rc.3 / `a00a791`**과 구분한다. 앞선 수동 20개·약 83초 복원은 다른 실행이다. 새 10개는 PG만 검증했고 앱/API·worker·Push를 실행하지 않았다. 전송/키 회수·서버 재구축/서비스 공개는 19.477초에 포함되지 않는다.

타이머는 축약 trigger로 검사했고 실제 hourly 경계는 기다리지 않았다. QA PG의 `restart: no`를 바꾸지 않았고 VM 중단/재부팅 복구·90분 경과 후 메일 지연은 검증하지 않았다. 자동 PC 복사·운영 비밀 설정 복구·실제 백업 요금 상계·전체 RPO/RTO·실회원 데이터 이전/공개는 후속이다. 완료 증빙·원본 실패 기록은 비공개로 보존하며 현재 상세 기준은 [OPERATIONS_BACKUP_PLAN](OPERATIONS_BACKUP_PLAN.md)을 따른다.

## 이전 검증 기록 — 각 실행 시점의 결과

아래 미발행·미실행 표시는 해당 기록 작성 당시의 경계다. 기존 기능 검증 결과와 최초 실패 이력을 보존하며 최신 합성 백업 결과와 섞어 새 실행 횟수로 합산하지 않는다.

2026-10-23 홈 화면 PR 보안 패치: 첫 Push/PR CI의 Frontend가 기존 Next.js 16.4.0에 대한 운영 의존성 audit에서 실패했다. 공식 [Image Optimization](https://github.com/advisories/GHSA-2464-fhr4-w9xw)·[App Router cache](https://github.com/advisories/GHSA-673q-mjm6-r5xr) 보안 공지와 [16.4.2 릴리스](https://github.com/vercel/next.js/releases/tag/v16.4.2)를 확인해 Next.js와 공식 lint plugin만 16.4.2로 고정하고 lockfile을 갱신했다. 이후 운영 의존성 audit 0건·타입·lint·334건·운영 이미지 빌드와 설치 정보 11개를 다시 통과했다. 전체 audit에는 개발 전용 Next lint plugin→fast-glob/micromatch/braces 경로의 high 4건이 남으며 운영 의존성 0건과 구분한다. `npm audit fix --force`가 제안한 plugin major downgrade는 적용하지 않았다. 이 로컬 결과를 새 HEAD 원격 CI 성공으로 대신하지 않는다.

2026-10-23 홈 화면 GitHub·이미지 반영 준비: Frontend 타입 검사·lint와 전체 23파일·334건을 다시 실행해 통과했다. 실제 PNG 5개의 포맷/크기·불투명 배경, iPhone 180px fallback 일치 및 Android maskable 안전 여백을 검토했다. 신규 Frontend 운영 이미지의 로컬 빌드와 metadata/manifest/PNG 응답 11개 검사를 통과했다. 검사는 비root·읽기 전용·네트워크 없음·공개 포트 없음인 임시 컨테이너에서 수행했고 정상 종료했다. 원격 PR CI와 최종 병합 SHA의 이미지 발행은 이 미발행 preview 검증과 구분한다. 최종 GHCR 발행·main 병합·실데이터 이전·실기기 설치를 완료한 결과는 아니다.

2026-10-23 홈 화면 이름·로고: manifest/Apple 설치 이름 `정음`, 따뜻한 로고의 iPhone PNG·Android 일반/maskable 아이콘을 반영했다. Frontend 타입 검사·lint와 관련 Push 테스트 26건이 통과했다. 공개 준비 페이지의 설치 meta/manifest, PNG 5개 URL의 HTTPS200·MIME·크기·원본 SHA 일치, 기존 edge health/www 이동을 실제 확인했다. 준비 페이지 CSP는 같은 origin의 이미지·manifest만 추가 허용했다. 모바일 실기기의 홈 화면 추가 UI·이미 설치한 아이콘 갱신은 자동 검증하지 않았으며 새로 추가해 확인해야 한다. 새 Frontend 운영 이미지 발행·실제 예약 앱 공개 전환은 수행하지 않았다.

2026-10-18 README·연결 문서 최신화: PR #23~25 병합, main `8b24285` CI 4개 job 성공과 rc.2 발행 prepare/publish 성공을 GitHub에서 읽기 전용으로 재확인했다. README와 운영 관련 8개 문서의 로컬 파일 참조 175개가 존재하고 보존한 이미지 참조 3개가 일치했다. 공개 기록의 알려진 민감 값 패턴·문서 전용 변경·비공개 파일 Git 제외·`git diff --check` 검사도 통과했다. `ci.yaml`은 README/docs 경로만 바뀌면 자동 CI를 실행하지 않으며 기존 앱 테스트를 새 실행 결과로 보고하지 않는다. 앱/DB·원격 서버 설정은 이번 문서 갱신에서 변경하지 않는다.

2026-10-18 승인된 VM 기본 구성 검증: 기존 서버의 고정 IPv4 생성/연결 뒤 새 SSH로 접속했다. 공식 apt Docker29.9.1/Compose5.6.0·docker/containerd active/enabled·포트/볼륨 없는 `hello-world --rm --network none` 실행과 컨테이너/볼륨 없음·원격 Docker API 미공개를 확인했다. SSH를 Lightsail 브라우저 IPv4 전용으로 제한한 뒤 별도 새 연결/명령 실행에 성공했고 PC의 직접 TCP22 연결은 한 번의 5초 시험에서 시간 초과였다. 최종 cloud 규칙은 TCP80/443 IPv4·IPv6 전체와 브라우저전용SSH22다. OS UFW/sshd·권한을 변경하지 않았다. 증빙 화면/명령은 Git 제외 비공개 구성 기록에 보존했다. 실제 앱 HTTPS·부하·DB 이전/복구·Push·재부팅·OS 보안 패치 검증이나 앱 테스트 재실행을 완료한 것으로 집계하지 않는다.

2026-10-18 사용자 승인 읽기 전용 점검: 직접 로그인 후 AWS Billing/크레딧·Budgets·Lightsail/Networking과 기존 VM 브라우저 SSH의 OS·자원·CLI/서비스·수신 포트·UFW/DOCKER-USER 상태를 확인했다. 실제 크레딧 상계는 Bills 서비스 데이터가 준비되지 않아 미검증이며 플랜 UI는 남은 일수만 확인했다. 설치·기동·재부팅·네트워크 변경·리소스 생성·실제 DB 접근/이전·앱 테스트 재실행은 없었다. [AWS_LIGHTSAIL_DEPLOYMENT](AWS_LIGHTSAIL_DEPLOYMENT.md)의 실제 관찰과 Git 제외 비공개 점검 기록을 기준으로 하며 기존 합성 57검사를 새 VM 부하/복구 완료로 집계하지 않는다.

2026-10-17 Lightsail/Free Plan 검토: 기존 main `8b24285`의 Backend 368건·Frontend 334건·컨테이너 57개·Node 38건·PS export 15항목과 실제 `rc.2` 발행 결과를 재사용했다. 이번에는 문서/설정 대조·공식 조건/요금 조사만 수행했고 앱 테스트·DB·Docker·AWS/SSH 접속을 재실행하지 않았다. 기존 VM 성능·고정 IP/방화벽·공개 HTTPS·외부 백업·독립 복구·실데이터 이전·운영 origin Push는 통과로 표시하지 않는다. [AWS_LIGHTSAIL_DEPLOYMENT](AWS_LIGHTSAIL_DEPLOYMENT.md)의 다음 실행 순서를 따른다.

이전 계획 작성 단계의 문서 검증 결과: 당시 변경 문서 8개의 로컬 파일 참조 126개가 존재하고 rc.2 이미지 참조 3개가 보존한 `release.env`와 일치했다. Compose의 메모리 제한 합계 2816MiB와 비용 산술을 대조했고 비공개 계정 기록의 Git 제외·`git diff --check`를 확인했다. 독립 검토에서 찾은 Push 기능/worker 활성 순서의 모호함을 수정했다. 애플리케이션 테스트를 새로 통과한 수치로 집계하지 않는다.

## 2026-10-17 실제 발행·공개 범위 보완

PR #24 병합 main `e84c183`의 CI 39022663319에서 Backend 368건·Frontend 334건·컨테이너 QA 57개·발행 계약 28건/PS 15항목이 성공했다. 첫 실제 실행 39023497060의 prepare는 성공했고 publish는 SHA/version tag 생성 후 `RELEASE_PACKAGE_PRIVACY_REJECTED`로 실패했다. package가 실제 Public이라는 브라우저 표시 및 익명 manifest/config 조회로 확인했으며 원본 candidate의 이미지 ID/source/version·manifest digest와 QA 57개/정리 성공 증빙이 일치한다. 로컬에서는 image tar 전체 checksum을 다시 계산하지 않았고 main의 검증된 발행 코드가 archive 검사·pull 비교를 통과한 뒤 privacy 검사에서 중단된 흐름과 구분한다. 최종 release artifact가 없으므로 이 실행을 완전 성공으로 표시하지 않는다.

사용자의 명시적 공개 사용 승인 후 private/public 선택·candidate와 publish 선택 불일치 거부·기존 visibility 변경 금지·공개 source의 비공개 신규 package bootstrap 사전 차단·각 SHA 후 즉시 공개 범위/연결 검사를 추가했다. 기존 태그 충돌·재개·digest/비밀값 경계는 유지한다. 보완한 Node 회귀 38건이 실패/건너뜀 0으로 통과했고 Node 구문·actionlint 두 workflow·diff 검사를 통과했다. 독립 검토에서도 추가 확정 차단 결함을 발견하지 못했다. 실제 원격 재검증 결과는 해당 PR/run에 기록한다.

## 2026-10-17 운영 이미지 발행 준비

[PRODUCTION_IMAGE_RELEASE](PRODUCTION_IMAGE_RELEASE.md)의 수동 workflow와 release helper를 대상으로 Docker/registry/GitHub API를 대체한 계약 검사를 추가했다. main/원본 저장소/성공 CI·엄격한 버전과 경로·archive 무결성·비공개 package·image ID/manifest digest·기존 tag 충돌·부분 실패/재시도·비밀값 배제를 검증했다. QA `ResultPath`의 parser·경로/덮어쓰기 방어도 Docker 없이 검사했다.

| 실행 | 이번 결과 |
|---|---|
| `node --test scripts/production-image-release.test.mjs` | 28건 통과, 실패/건너뜀 0. Windows junction 경로 방어도 격리 임시 폴더에서 검증 |
| `pwsh -NoProfile -File scripts/production-qa-result-export.test.ps1` | 15항목 통과. 상대/외부/중첩/기존 파일·parent/target 링크 거부, 내용 보존과 안전 필드 내보내기 |
| PowerShell parser·`node --check` | QA 실행기·PS 검증기·Node helper 구문 성공 |
| actionlint 1.7.12 | CI·수동 발행 workflow 정적 검사 성공. 공식 checksum 대조 도구 사용, shellcheck/pyflakes 별도 실행 안 함 |
| 기존 합성 QA 결과 호환성 | 이전 57개 결과(이름은 51종, 재시작/복원 6개 중복)를 새 validator가 수용. 기존 결과 파일을 읽은 호환성 검사이며 새 QA 실행 아님 |

독립 검토로 확인한 단기 registry token 재사용과 최종 artifact 재실행 이름 충돌을 수정했다. 각 manifest 조회 직전 token을 갱신하며 candidate는 같은 run/SHA로 보존하고 최종 결과에는 attempt를 붙인다. 기존 Backend 368건·Frontend 334건과 컨테이너 57개를 이번 단계에서 재실행하지 않았다.

실제 workflow dispatch·GHCR Push/Pull·새 컨테이너 기동·개발 DB 접근/변경은 이번 준비 검증에서 실행하지 않는다. 기존 운영 컨테이너 PR #23 병합 main `911c181`의 [CI 39006934855](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/39006934855)는 Backend 368건·Frontend 334건·합성 57개 성공이며 이번 새 발행 도구의 검증과 구분한다.

후속 승인된 GitHub 반영에서는 현재 커밋의 Backend·Frontend·운영 컨테이너·발행 계약 4개 CI job을 확인한다. 원격의 합성 컨테이너 실행은 GitHub runner의 임시 DB를 사용하며 로컬 개발 DB/서버를 실행하거나 변경하지 않는다. 실제 통과 여부는 초안 PR과 해당 run을 따른다.

## 2026-10-17 운영 컨테이너 합성 검증

운영 Docker·Compose·Caddy 구현 승인 후 별도 `jeongeum-prod-qa-*` 프로젝트의 합성 DB·계정만으로 이미지 기동·CA를 신뢰한 HTTPS·Secure 쿠키/CSRF·현재 권한·예약·앱 재시작과 같은 QA 클러스터의 별도 DB 복원 후 실제 앱 조회를 검증한다. 자세한 실행 명령과 결과는 [PRODUCTION_CONTAINERS](PRODUCTION_CONTAINERS.md)를 따른다. 비공개 시험 상태/덤프는 Git에서 제외하고, 생성 전 resolved 구성과 종료 전 자원 라벨을 검사해 실제 개발 DB/볼륨에 접근하거나 정리하지 않는다. 아래 사전 점검의 미실행 표시는 이전 단계 기록이다.

로컬 실행 완료: Linux 운영 이미지 3개를 빌드하고 합성 통합 검사 57개를 통과했다(HTTPS API 24개·재시작 후 조회 6개·복원 DB 실제 앱 조회 6개 포함). 39개 테이블·29개 시퀀스·세션·V1~V12 일치와 앱/프록시 종료 시 OOM/강제 종료 없음·QA 자원 정리 각 0개를 확인했다. Frontend 타입/lint/334건·standalone 빌드를 새로 통과했고 Backend는 Linux 컴파일/bootJar를 실행했다. Backend 전체 368건은 직전 CI 결과이며 이 로컬 단계에서 재실행하지 않았다. 후속 승인된 초안 PR에서 기존 Backend/Frontend와 새 합성 CI job의 현재 커밋 결과를 확인한다. 실제 VPS·공개 CA·실기기 Push·외부 복구·부하는 별도 검증이다. 개발 DB 데이터는 조회/변경하지 않았으며 기존 DB 컨테이너·볼륨과 실행 서버 PID를 보존했다.

## 2026-10-17 운영 배포 사전 점검

소스 정적 감사와 기존 검증 기록 대조를 완료했으며 상세 현황·미구현 항목·권장 구성·배포 전 체크박스는 [DEPLOYMENT_PREFLIGHT](DEPLOYMENT_PREFLIGHT.md)를 따른다. 기존 368+334건/CI는 기능 검증이며 이번 문서 작성의 새 테스트 결과가 아니다. 구매·운영 이미지·실제 VM 부하·운영 HTTPS·외부 백업/복원은 미실행이다.

추가 검증 경계는 다음과 같다. 새 V12 최종 백업과 원본/대상 데이터 대조는 네 worker와 외부 sender OFF로 수행한다. 기존 localhost 쿠키·Push 구독이 새 origin으로 자동 이전된다고 가정하지 않는다. 과거 구독/대기 작업 정리 뒤 유효한 운영 키·Push 기능 ON/Push worker OFF 상태의 새 기기 등록과 outbox 대조, 마지막 발송 worker 활성화를 분리해 확인한다. 환경변수/키는 기동 때 읽으므로 파일 수정만으로 즉시 중단됐다고 간주하지 않는다. 운영 스모크·실기기·복구 목표는 실제 수행 후에만 통과로 기록한다.

## 2026-10-16 역할별 명단·가입 전 관리자 지정

- 관리자/팀장/일반 회원의 배타 분류, 관리자 겸 팀장·복수 팀장의 단일 표시, 동명이인·미가입 명단·미연결 계정·조회 시점 차이를 ID로 처리한다.
- 미가입 지정·해제·기본값, 올바른 초대 명단의 역할 적용, 공개 가입의 역할/다른 명단 ID 위조 차단, 수동 연결의 기존 계정 권한 보존을 검사한다.
- 관리자·CSRF·version·연결 상태, 지정/가입/연결의 directory guard 경합·실패 rollback·마지막 관리자 보호를 실제 PostgreSQL에서 확인한다.
- 데이터가 있는 V11→V12의 원래 컬럼/행·소속/팀장/예약/세션 보존과 새 기본값·제약을 확인한다. 실제 명단은 비공개 백업·격리 복원으로 보존하고 쓰기 시험은 합성 데이터만 사용한다.
- 별도 시험 환경에서 PC/모바일의 세 영역·관리자 버튼·중복 없음과 미가입 지정→개인 초대 가입의 실제 흐름을 확인한다. 실행 결과·제한은 [MEMBER_TEAM_MANAGEMENT](MEMBER_TEAM_MANAGEMENT.md)에 기록한다.
- 관리자 지정/해제의 확인·취소·오류·완료가 해당 카드에 귀속되고 상단 확인 영역을 사용하지 않는지 검사한다. 가입 전/후 네 경로, 그룹 이동 뒤 완료 포커스, 처리부터 재조회까지 중복 차단, version 충돌의 카드 내 재조회·stale 차단·재선택을 합성 환경에서 확인한다.

작성 기준: 2026-10-12, Asia/Seoul. 이 문서는 업무 테스트의 기준이다. 로컬 DB·초기 앱 검증은 [DEV_ENVIRONMENT.md](DEV_ENVIRONMENT.md), [INITIAL_SETUP.md](INITIAL_SETUP.md), 초대·가입·세션·권한 회수·경합은 [AUTHENTICATION.md](AUTHENTICATION.md), 명단·팀·곡 단계는 [MEMBER_TEAM_MANAGEMENT.md](MEMBER_TEAM_MANAGEMENT.md), 예약 기본 단계는 [RESERVATION_FOUNDATION.md](RESERVATION_FOUNDATION.md), 반복 배정·개방은 [RECURRING_ASSIGNMENTS.md](RECURRING_ASSIGNMENTS.md), 단건 변경·V6의 실제 결과는 [RESERVATION_CHANGES.md](RESERVATION_CHANGES.md)에 기록한다. 기본 예약이나 단건 변경 검증을 교환·Push 등 후속 항목의 통과로 간주하지 않는다. [RESERVATION_RULES.md](RESERVATION_RULES.md), [API.md](API.md), [ERD.md](ERD.md), [UX.md](UX.md), [NOTIFICATIONS.md](NOTIFICATIONS.md)와 함께 검토한다.

## 1. 목표와 우선순위

첫 운영 필수 범위인 초대·인증·팀·팀 곡·고정 일정·예약·한도·변경·교환·공지·알림함·Push를 검증한다. 포트폴리오용 테스트 수보다 실제 중복 예약·권한 우회·부분 교환·알림 오발송을 막는 증거를 우선한다.

**P0 배포 조건:** 서버 정책·권한·동시성·전체 롤백·운영 데이터 복원·실제 모바일 주요 흐름을 확인한다. 검증하지 못한 항목은 미검증으로 기록하고 테스트 통과로 표시하지 않는다. 2026-10-30은 목표일이며 테스트 실패를 목표일 때문에 성공으로 간주하지 않는다.

**P1 운영 점검:** 일일 회차 생성·알림 worker 재시작·Push 실패 정리·모바일 가독성·로그·비용·운영 종료 처리를 검증한다. 필수 기능 자체를 P1이라는 이유로 첫 운영에서 제외하지 않는다.

## 2. 테스트 계층과 환경 제안

| 계층 | 대상 | 방식 |
| --- | --- | --- |
| 단위 테스트 | 슬롯·예약 범위·한도·교환 배치·권한 조건·알림 시각 | 고정 Clock과 명시적인 입력/결과 |
| PostgreSQL 통합 테스트 | migration·점유 제약·트랜잭션·잠금·계보·outbox | 실제 PostgreSQL, Testcontainers 우선 |
| API/Security 테스트 | 직접 호출·인증·소속·작성자·팀장·관리자·CSRF | 실제 보안 필터·서비스 조건 포함 |
| 중요 UI 테스트 | 일반/예외 악기 선택·교환 순서·오류·남은 시간 | 필요한 컴포넌트와 핵심 브라우저 흐름 |
| 실기기·운영 확인 | 설치·Push·HTTPS·worker·백업 복원 | iPhone·Android·격리된 복원 환경 |

DB 동시성 증거를 H2·SQLite·Repository mock으로 대체하지 않는다. 운영과 같은 PostgreSQL 계열 버전을 고정하고 실제 Flyway migration을 적용한다. Testcontainers는 PostgreSQL 컨테이너를 지원한다. [공식 PostgreSQL 모듈 문서](https://java.testcontainers.org/modules/databases/postgres/)

시간은 Asia/Seoul 기준 고정 Clock으로 주입해 테스트한다. 임의 sleep에 의존해 자정·시작 직전·만료 경계를 만드는 테스트를 피한다. 네트워크 Push는 자동 테스트에서 대체 발송기로 검증하고 실제 단말 확인은 별도 체크리스트로 수행한다.

## 3. 기본 예약·시간 정책

| ID | 시나리오 | 기대 결과 |
| --- | --- | --- |
| R01 | 전 요일 B01~B22 생성 | 00~18시 60분 18개·18~24시 기존 90분 4개만 성공; 실제 시간순 정렬 |
| R02 | 12:30~13:30, 18:30~20:00 또는 임의 길이 직접 API 호출 | 서버 거절, 점유·알림 없음 |
| R03 | 오늘~오늘+30일, 한국 00:00 전후 | 준비 완료된 31개 날짜만 성공; +31일은 새 날짜 개방 전 거절 |
| R04 | 종료 전 진행 중 블록 예약 | canonical 블록 유지, 실제 남은 시간만 이용, 60분 블록은 60분 사용량 |
| R05 | 블록 종료 시각 또는 이미 종료된 블록 생성 | 거절; 다음 블록은 별도 정책으로 판단 |
| R06 | 22:30~24:00 예약 | 다음 날 00:00 종료와 해당 예약 날짜의 계산 일치 |
| R07 | 개인 한 악기, 다른 회원의 다른 악기 동시 예약 | 공유 성공 |
| R08 | 같은 악기·블록 예약, 팀 전체 합주와 개인 예약 겹침 | 중복 거절 |
| R09 | 한 회원이 같은 시간 다른 악기로 개인 예약 두 건 | 거절 |
| R10 | 신규 일반 개인 예약에 두 악기·예외 권한 필드 위조 | 거절 |
| R11 | 고정 회차 이후 평일·주말 미배정 시간 조회 | 동일 블록 정책과 선착순 가용 상태 |

## 4. 60분 블록 하루 한도

- 개인 회원별·팀별 하루 120분을 별도로 검사한다. 개인 120분이 해당 팀의 120분을 자동 소비하지 않는다.
- 같은 날짜 60분 두 건은 성공하고 일반 세 번째 60분은 거절한다. 진행 중 블록 신청도 잔여 분수로 한도를 줄이지 않는다.
- 한 회원이 여러 팀에서 예약해도 팀별 사용량을 정확히 구분한다. 예약 작성자를 팀 한도 주체로 잘못 사용하지 않는다.
- 관리자 고정 배정의 면제를 서버 출처로 판단한다. 일반 예약 요청에서 면제 플래그를 보내 한도를 우회할 수 없다.
- 시작 전 취소는 한도를 복구한다. 진행 중 취소는 이미 소비한 사용량을 유지한다. 종료된 예약은 취소하지 않고 이용·소비 이력을 보존한다.
- 진행 중 취소자는 60분 사용량을 유지하고, 잔여 시간을 새로 예약한 다른 회원은 본인의 60분 사용량을 소비한다.
- 날짜 이동·60↔90 변경·교환에서 양측 최종 60분 배치를 계산한다. 자기 source의 기존 사용량을 잘못 중복 가산하지 않는다.
- 원래 관리자 고정 회차·위치의 60분만 면제다. 실제 단건 변경·교환으로 이동한 60분은 일반 사용량을 소비하며, 상대도 면제를 얻지 않는다. no-op 요청은 원래 면제를 유지한다.
- 이미 다른 60분 예약이 있는 상대에게 120분 묶음이 도착해 한도가 초과하면 교환 전체를 거절한다.

## 5. 변경·취소·계보

단건 변경의 실행 기록은 [RESERVATION_CHANGES](RESERVATION_CHANGES.md)를 따른다. `ReservationChangeIntegrationTest`는 격리 PostgreSQL에서 원본·점유·quota·operation·lineage·회차·멱등 기록의 집계 상태를 실패 전후 대조한다. 원본은 시작 전이어야 하며 목적지는 종료 전 잔여 시간도 허용한다. 개인 owner 비활성화는 관리자 대리 새 변경도 막고, 존속 팀의 비활성 최초 작성자는 이력으로 유지한다. 완료 재시도는 새 날짜 개방이나 후속 예약을 만들지 않는다.

V6는 빈 테스트 DB에서 전체 Flyway 적용과, 데이터가 있는 V1~V5 DB의 V6 업그레이드를 구분해 검증한다. 실제 개발 DB에 V6를 적용하거나 계정·예약 fixture를 넣지 않는다. 실제 PostgreSQL 잠금으로 시작 경계 통과·10초 timeout·동시 변경/취소/예약/한도/고장 경합을 확인하며 timeout 후 원본을 유지하는지 대조한다. 프론트는 권한·no-op·원본 사용량 제외·다른 주체의 관리자 한도·불확실한 동일 요청 재시도와 성공 후 공통 Query 갱신을 검사한다.

| ID | 시나리오 | 기대 결과 |
| --- | --- | --- |
| C01 | 시작 전 시간·악기 변경 성공 | 원본 REPLACED 이력과 후속 예약, 점유·사용량·알림 일관성 |
| C02 | 변경 대상 점유·사용 중지·한도 충돌 | 원래 예약 유지; 후속 예약·부분 알림 없음 |
| C03 | 원래 시작 시각 도달 후 변경 | 거절 |
| C04 | 시작 전 취소 | 점유·한도 해제, 시작 알림 무효화 |
| C05 | 진행 중 취소와 다른 회원 잔여 예약 | 이력·소비량 유지와 즉시 점유 해제, 새 예약 성공 |
| C06 | 종료 후 취소 시도 | 거절, 과거 이용·소비 기록 보존, 지난 시간 생성 불가 |
| C07 | 동일 날짜·블록·악기의 no-op 변경 | 원본·고장 기존예약 예외·면제·대기 교환·알림 계획 그대로 유지 |
| C08 | 관리자 대신 변경 수행 | actor 기록과 원래 creator 분리, creator 임의 교체 없음 |
| C09 | 기존 예약 ID로 후속 예약 조회 | 권한 있는 사용자에게 계보·후속 예약 안내; 전체 교환 결과 확인 가능 |

변경을 후속 DB 행 생성으로 구현해도 업무상 CHANGED 이벤트만 발생해야 한다. 별도 CREATED 이벤트까지 보내지 않는다. 동일 규칙을 EXCHANGED 후속 행에도 적용한다.

## 6. 교환과 개인 두 악기 예외

2026-10-12 교환 구현 검증은 [RESERVATION_EXCHANGES](RESERVATION_EXCHANGES.md)에 실행 결과·미검증 항목을 기록한다. 실제 개발 DB는 V1~V6 상태로 보존하고 V7·시간 제어·경합·쓰기 검증은 별도 PostgreSQL에서 수행한다.

- 60↔60, 60↔90, 90↔90, 연속 두 60↔90을 실제 최종 점유로 검증한다. 정규조·추가조·개인 조합에서 같은 검사 원칙을 적용한다.
- 두 60분 묶음은 같은 날 연속, 같은 개인/팀, 같은 creator 조건을 확인한다. 관리자·팀장의 권한이 있어도 서로 다른 creator 조건을 우회하지 않는다.
- 다른 악기의 개인 60분 두 건이 90분에 도착하면 두 악기를 90분 전체 동안 점유한다. 전반·후반으로 자동 분할하지 않는다.
- 두 악기 예외 90분이 두 60분에 도착하면 해당 개인 예약자가 직접 선택·저장한 순서대로 각 블록 하나를 배정한다. 순서 누락·중복·허용 외 악기 선택은 거절한다. 전체관리자의 승인 권한과 개인 악기 배분 권한을 구분하고, 미선택 상태에서는 관리자도 승인 완료할 수 없다.
- 한 악기 90분이 두 60분에 도착하면 각 블록에 같은 악기 하나를 유지한다.
- 두 악기 예외는 90분에서 최대 두 종류다. 일반 신규 개인 예약·일반 한 악기 예약에 예외를 위조할 수 없다.
- 예외 90→다른 90 일반 변경에서는 악기 선택·교체, 점유·고장 검증을 확인한다. 예외 90→단일 60 일반 변경은 한 악기 선택을 요구한다.
- 두 악기 예외 90↔단일 60 직접 교환은 거절한다. 먼저 한 악기로 변경한 경우와 두 60분 경로의 허용 여부를 구분한다.
- 개인↔팀 교환에서 팀의 전체 독점이 도착 위치의 제3자 개인 예약과 충돌하면 전부 거절한다. 상대 예약만 비웠다는 이유로 나머지 자원을 무시하지 않는다.
- 대기 요청 중 원래 예약·점유는 유지한다. 승인 전 실제 배치는 이동하지 않는다.
- 승인 시 source 전 건·현재 버전·양측 권한·소속·활성 상태·시각·자원·한도를 재검증한다.
- 가장 이른 source 시작 직전 승인은 조건을 만족하면 성공, 해당 시작 시각부터는 만료로 거절한다.
- 관련 예약 변경·취소, 요청자 권한 상실, 개인 탈퇴에 따른 실제 예약 취소, 팀 해체 후 해당 이전 요청을 승인할 수 없다. 같은 요청 중복 승인은 추가 계보·알림을 만들지 않는다.
- 상대 승인 후보 한 명만 팀장·소속 권한을 잃으면 그 사람의 승인은 403이지만 요청을 자동 무효화하지 않는다. 다른 적법한 예약자·팀장·전체관리자는 현재 조건을 검증받아 승인할 수 있다.
- N:M 교환에서 원본·후속 계보, 예약 주체·creator 유지, 새 실제 길이와 면제 출처를 확인한다.
- 첫 범위에 없는 두 건 묶음↔두 건 묶음 등 다른 교환 모양을 직접 API 호출로 추가할 수 없다.

## 7. 실제 PostgreSQL 동시성·전체 롤백

테스트는 독립 DB 연결과 독립 트랜잭션으로 동시에 시작한다. 시작 장벽과 종료 제한시간을 사용하고 실제 경합이 발생했는지 확인한다. 각 작업이 같은 테스트 트랜잭션을 공유하거나 전체가 순차 호출되는 상황을 동시성 테스트 성공으로 보고하지 않는다.

| ID | 경합 | 검증할 불변조건 |
| --- | --- | --- |
| X01 | 여러 사용자의 같은 자원·날짜·블록 생성 | 정확히 하나 성공, 나머지 충돌; 성공 알림도 한 업무 결과 |
| X02 | 다른 자원 개인 예약 동시 생성 | 자원이 다르면 필요한 예약 모두 성공 |
| X03 | 전체 합주 생성과 개인 생성 경합 | 최종 상태에 전체 합주와 개인 점유 공존 없음 |
| X04 | 한 회원의 같은 블록 다른 악기 생성 경합 | 최대 개인 예약 한 건 |
| X05 | 같은 개인/팀의 잔여 하루 한도를 넘는 서로 다른 블록 동시 생성 | 점유는 달라도 120분 초과 없음 |
| X06 | 생성과 고장 상태 변경, 고정 회차 생성과 자유 예약 경합 | 최종 정책·충돌 처리 일관성, 조용한 덮어쓰기 없음 |
| X07 | 변경 또는 교환 승인과 제3자 예약 생성 | 최종 전체 배치에 중복 없음; 패자는 원래 상태 유지 |
| X08 | 같은 요청 중복 승인, 같은 source가 포함된 다른 요청 동시 승인 | 최대 한 유효 적용; 중복 후속 예약·업무 알림 없음 |
| X09 | 승인과 source 취소·탈퇴·해체 경합 | 결정된 순서에 맞는 상태, 권한 상실 후 잘못된 추가 승인 없음 |
| X10 | 일일 회차 생성 worker 두 개 동시 실행 | 실제 회차·예외·생성 이벤트 중복 없음 |
| X11 | Push worker 두 개와 변경·취소 경합 | 중복 DB 알림 없음, 이전 버전 시작 알림의 발송 조건 재검증 |
| X12 | 서로 다른 전체 관리자가 서로 다른 팀에 개방 범위 밖의 같은 미래 요일·블록 고정 패턴을 동시 등록 | 날짜 행 유무와 관계없이 패턴 하나만 성공, 상대는 충돌; 미래 중복 배정 없음 |
| X13 | 날짜 개방·고정 회차 생성과 주간 패턴 수정 경합 | recurring_schedule_guard와 날짜 잠금의 순서 준수, 최신 패턴 재검증, 고정 반영 전 자유 시간 공개 없음 |

묶음 교환은 두 번째 또는 마지막 후속 점유 생성에서 의도적으로 충돌·실패하도록 구성한다. 실패 후 **source 전체, 점유 전체, 사용량 전체, 교환 상태, 계보, 알림함, outbox, 시작 알림 계획**이 부분 성공 상태로 남지 않는지 확인한다. mock이 예외를 던졌다는 사실만으로 DB 롤백을 증명하지 않는다.

경합 시 내부 DB 제약 오류가 사용자에게 원문으로 노출되지 않고 일관된 API 오류가 되는지도 검사한다. 교착 상태·타임아웃은 무한 대기 대신 정해진 실패 또는 안전한 제한 재시도로 끝나야 한다.

## 8. 반복 일정·악기 사용 중지

반복 배정 단계의 실제 실행 결과와 회차 경계·날짜 개방 계약은 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md)에 기록한다. 가변 Clock과 실제 PostgreSQL을 사용해 서울 자정, 시작/종료 경계, 동일 날짜 중복 worker, V4 데이터 보존과 V5 적용, 예외 tombstone, 미래 패턴 경합, preview 후 최종 충돌 rollback을 검증한다. 악기 고장 관리와 변경·교환 API는 후속 단계이며 계획 목록을 구현 완료로 취급하지 않는다.

실제 worker 활성화 상태의 별도 3개 JVM과 합성 PostgreSQL에서도 등록된 서울 자정 cron을 제어된 시각으로 실행하고, 10초 실제 잠금 timeout의 전체 rollback·비공개 날짜 유지, 등록된 60초 catch-up의 자동 재시도, 재시작 누락/PREPARING 복구와 중복 방지를 확인했다. 개발 PC의 시스템 시각이나 실제 개발 DB를 조작하지 않았다. 일반 수정·종료 화면의 VERSION_CONFLICT 후 명시 갱신, 동일 미래 적용일의 최신 revision 선택, 종료일을 넘는 예정 패턴 오표시 방지는 프론트 회귀 검증에 포함한다.

- 같은 주간 패턴과 날짜를 반복 생성해도 회차가 하나만 존재한다. 한국 자정에 새 오늘+30일 회차가 생성되고 자유 예약보다 고정 점유가 먼저 확정된다.
- 단일 회차 변경·교환·취소 후 일일 생성 작업을 재실행해도 원래 시간이 되살아나지 않는다.
- 전체관리자의 반복 패턴 적용 시작일 변경이 시작일 전 회차·기존 단일 예외·계보를 손상하지 않는다. 일반 회원·팀장은 반복 패턴을 바꿀 수 없다.
- 새 고정 배정이 이미 존재하는 자유 예약과 충돌하면 조용한 삭제·덮어쓰기를 하지 않는 오류 처리를 검증한다. 구체 충돌 응답은 API 설계 제안을 따른다.
- 고장 악기의 신규 개인 예약은 거절하고 다른 정상 악기는 예약할 수 있다. 고장 하나가 합주실 전체 폐쇄로 취급되지 않는다.
- 기존 개인·팀 예약은 사용 중지 등록 때문에 자동 취소되지 않는다. 팀 전체 예약은 고장 경고를 표시한다.
- 기존 고장 자원 예약의 no-op 요청은 유지된다. 실제 시간·자원 재배치는 현재 정책을 검증한다.
- 복구 후 신규 개인 예약 가능 상태, UI 가용 상태, server 검증이 일치한다.

### 관리자 고장 등록·복구·이력과 V8

`codex/instrument-incidents`의 계약과 실제 검증 결과는 [INSTRUMENT_FAULTS](INSTRUMENT_FAULTS.md)를 따른다. 실제 개발 DB의 V7·계정·예약·볼륨은 보존하며 아래 쓰기·실패 주입·업그레이드는 임시 PostgreSQL의 합성 데이터에서만 검증한다.

- 전체 관리자 등록·복구와 실행자·시각·사유/메모·버전·커서 이력, 비회원·일반 회원·팀장·권한 상실·CSRF·계약 외 필드·입력 경계를 확인한다.
- 동일 키 재확인·본문/경로 키 재사용 거절, 이미 고장/복구된 상태·오래된 버전·한 악기 열린 이력 한 건을 확인한다.
- 실제 PostgreSQL 동시 고장 등록·복구·개인 신규/이동·교환 승인, 권한 변경 잠금 대기, 부분 쓰기 실패와 10초 timeout 전체 롤백·재시도를 확인한다.
- 기존 예약·점유·quota·회차·대기 교환의 값이 고장 등록·해제 전후 보존되는지 대조한다. 고장 중 no-op·팀·반복 배정의 허용과 개인 새 배치 차단을 함께 검증한다.
- populated V7→V8에서 모든 기존 테이블·컬럼·Flyway 이력·세션과 assets NORMAL/FAULTY·버전을 보존하고, LEGACY를 원래 등록자/시각으로 오인하지 않는지 확인한다. 재기동·마이그레이션 재실행 0건·validate를 확인한다.
- 프론트는 관리자 접근·등록/복구 확인·입력·오래된 버전 새로고침·같은 본문/키 응답 유실 재확인·계정/권한 캐시 제거와 PC/모바일 레이아웃을 확인한다.

## 9. 인증·인가·팀·곡·공지

- 미인증 예약·변경·교환·관리 API, 잘못된 로그인, 초대 방식 우회와 중복 초대 사용을 검사한다.
- 허용된 일정·교환 정보와 현재 권한 범위를 넘는 다른 개인 예약 상세·개인정보 조회 및 변경을 차단한다. 다른 사용자의 알림·Push 구독 ID를 직접 지정한 조회·변경도 차단한다.
- 비소속·비활성 회원은 팀 예약을 생성할 수 없다. 소속 일반 팀원은 생성 가능하지만 다른 creator의 변경·취소·교환 요청은 불가하다.
- 한 회원의 여러 정규조·추가조 소속을 허용하고 같은 팀의 활성 멤버십 중복은 거절한다. 정규조 두 팀에 동시에 등록해도 서로 다른 멤버십이 유지되는지 실제 PostgreSQL 경합 테스트로 확인한다. 팀별 예약 한도는 다른 소속 팀·개인 한도와 합산하지 않는다.
- 여러 팀 소속에서 한 팀의 팀장 권한이 다른 팀으로 전파되지 않는지 검사한다. A팀 팀장·B팀 일반 팀원은 A팀 곡만 수정할 수 있으며, 전체 관리자 권한은 별도로 검사한다.
- 가입 전 명단의 여러 소속·팀장 배정이 개인 초대 가입 후 같은 계정에서 조회되는지 검사한다. 동명이인·표시 이름 변경은 연결 기준이 아니며 공개 초대 확인에서 명단·팀 정보가 노출되지 않는다.
- 명단 일대일 연결·기존 계정 연결과 가입의 경합, 기존 계정 중복 연결, 같은 명단의 초대 중복·재발급 ID 계승·해지 경합을 실제 PostgreSQL로 검사한다. 실패하면 계정·명단·초대 상태를 함께 롤백한다.
- 역할·팀장·소속 변경을 기다린 뒤 현재 권한을 다시 검사한다. 마지막 활성 전체 관리자 강등, 오래된 version의 명단·팀·곡 수정, 다른 팀 경로로 곡 ID를 바꾼 요청을 거절한다. 역할 감사 이력과 자기 팀 밖의 명단 비노출을 확인한다.
- 해당 팀장·전체관리자의 기존 예약 관리와 상대 측 승인 권한을 검사한다. 요청자 자신이 상대 승인자 역할을 위조할 수 없다.
- 생성 당시 조원이었더라도 요청·승인 직전 탈퇴·비활성·팀장 해제됐으면 현재 권한을 적용한다. 과거 로그인 세션의 낡은 권한만 사용하지 않는다. 요청자 권한 상실과 승인 후보 한 명의 권한 상실이 전체 요청에 미치는 차이를 검사한다.
- 회원 탈퇴 시 미래·진행 중 개인 예약과 실제 취소·요청자 권한 상실로 영향을 받는 대기 교환 정리를 확인하고, 존속하는 팀 예약은 보존한다. 상대 승인 후보 한 명만 탈퇴한 경우 다른 승인자의 처리 경로가 유지된다. 팀 해체는 관련 미래·진행 중 팀 예약·교환을 정리하고 과거 이용 이력은 보존한다.
- 팀 곡 CRUD는 전체관리자·해당 팀장만 가능하다. 다른 팀장·일반 조원의 직접 API 수정은 거절한다. 팀명·곡명·공지 입력의 검증과 XSS 렌더링을 확인한다.
- 관리자 API·중요 공지 기능·악기 관리의 권한을 직접 호출로 검사한다. 프론트 메뉴를 숨긴 사실로 테스트를 대체하지 않는다.
- 쿠키 인증 설계의 CSRF·CORS·로그아웃·세션 만료·계정 전환을 실제 보안 필터로 확인한다. secret·password hash·구독 키가 응답과 로그에 노출되지 않는다.
- 90일 로그인 유지: 실제 PostgreSQL에서 로그인 쿠키의 `Max-Age`·`Expires`·보호 속성, 새 클라이언트의 쿠키 복원, 30분을 넘는 유휴 후 인증, 인증 요청의 DB·쿠키 만료 연장, 90일 만료 거절을 검사한다. 만료되지 않은 기존 30분 세션과 로그인 전 CSRF 세션도 90일로 전환한다. 같은 DB로 앱을 재시작해 세션을 복원하고, 로그아웃·비활성·탈퇴 응답이 연장 쿠키를 재발급하지 않으며 이전 쿠키 재사용이 거절되는지 검사한다. 시간 경과는 DB의 접근·만료 시각을 조정해 재현하고 임의 장시간 sleep을 사용하지 않는다.

## 10. 알림·worker·Push

### 회원 탈퇴·팀 해체 정리 V11

`codex/member-team-lifecycle`의 계약과 실제 실행 결과는 [MEMBER_TEAM_LIFECYCLE](MEMBER_TEAM_LIFECYCLE.md)을 따른다. 실제 개발 DB V10과 관리자·예약·볼륨을 유지하며 종료·실패 주입·업그레이드는 격리 PostgreSQL의 합성 계정/데이터에서 검증한다.

- 관리자·CSRF·입력/version·마지막 활성 관리자·동일 키 재확인/다른 요청 재사용과 현재 권한을 검사한다.
- 미래/진행 중 개인·팀 예약 취소, 종료 이력·최초 예약자·계보·존속 팀 예약, 시작 전 quota 복원/시작 후 소비·점유를 대조한다.
- 팀장 공석·소속 종료·모든 세션/기기 해제와 로그인 최종 저장/새 예약/변경/교환/반복 개방 경합을 확인한다.
- 관련 대기 교환만 정리하고 다른 승인 후보·팀/회원 상태를 보존한다. 해체 전 활성 수신자 확보·탈퇴자 제외·기존 알림함·존속 팀 계획 보존을 검사한다.
- 후반 INSERT 실패와 실제 10초 잠금 timeout의 전체 rollback·동일 요청 재시도, V10→V11 기존 데이터 보존을 확인한다.
- 관리자 확인 화면·PC/모바일·응답 유실 뒤 같은 원래 요청 재확인·오프라인 쓰기 차단·다이어리 UI 보존을 검사한다.

### 공지·알림함 V9 이번 구현 검증

- 관리자 공지 생성·수정·고정 변경·soft delete, 현재 계정/역할·CSRF·버전·입력 제한·일반 텍스트를 실제 HTTP로 확인한다. 일반/비활성 회원의 쓰기를 직접 API로 차단한다.
- 처음 중요 공지로 작성할 때만 활성 회원별 한 건이 생성되고 일반 작성·수정·중요 전환·고정 해제/재고정·동일 키 재시도에서는 추가 생성되지 않는다. 삭제 후 참조·재시도 기록을 보존한다.
- 공지 중요/시각/ID cursor와 본인 알림의 ID cursor·미읽음 필터·건수, 다른 수신자 ID 거절·읽음 멱등·전체 읽음 기준 시각·미래 기준 거절을 검증한다.
- 예약·실제 고정 회차 CREATED, 단건 CHANGED/CANCELED, 교환 요청/완료/거절/철회/만료/무효화의 개인/활성 팀/요청자 수신자와 중복 제거를 검증한다. 전체 관리자에게 무조건 발송하지 않는다.
- no-op·성공 재시도·회차 재개방·교환 후속 행 생성의 중복 알림을 막는다. 마지막 알림 INSERT 실패와 실제 PostgreSQL 잠금 timeout 시 업무 데이터·알림·재시도 기록이 함께 롤백되는지 확인한다.
- 합성 값을 채운 V8→V9에서 기존 모든 테이블·컬럼·Flyway·세션·예약/교환/고장 상태를 보존하고 migration 재실행 0건·validate를 확인한다. 실제 개발 DB에는 V9를 적용하거나 검증용 공지·알림·예약을 만들지 않는다.
- PC·모바일 공지/알림함과 중요 최초 안내·확인·권한 차단·계정 전환·오래된 항목 이동·응답 유실 동일 키 재확인을 격리 환경에서 검사한다. 실제 Push·시작 알림 worker·실기기·운영 준비 완료로 확장 보고하지 않는다.

아래 worker·Push 항목은 2026-10-14 구현의 검증 기준이다. V9 알림함 기록은 [NOTICES_NOTIFICATIONS](NOTICES_NOTIFICATIONS.md), V10·Push·시작 계획·CSRF 동시 초기화의 실제 결과와 실기기 제한은 [WEB_PUSH_REMINDERS](WEB_PUSH_REMINDERS.md)에 별도로 기록한다.

- 논리 예약 생성만 CREATED, 변경은 CHANGED, 교환은 EXCHANGED로 처리한다. 후속 예약 행 생성으로 중복 CREATED가 생기지 않는다.
- 팀 활성 조원 전체와 개인 본인 수신자를 검사한다. 같은 사용자의 여러 역할은 한 이벤트로 중복 제거한다. 알림 수신자가 승인 권한을 얻지 않는다.
- 고정 회차 생성 즉시 알림을 만든다. 재실행은 중복하지 않는다. Push 일괄 요약을 채택하면 건별 알림함 보존과 즉시 처리 여부를 검증한다.
- 1시간 전 시각이 미래인 생성·변경만 새 계획을 등록한다. 이미 지난 시각·진행 중 예약은 생성/변경 알림만 제공한다. 동일 시각 경계 처리도 API 계약대로 검사한다.
- 미래 시작 알림 계획을 저장했다고 시작 알림함 항목이 미리 노출되지 않는다. due 시점의 유효성·수신자 검증 후 알림함과 발송 작업을 생성한다.
- 변경·취소·교환 시 이전 계획 무효화와 새 계획을 검증한다. 같은 논리 예약 계보·실제 시작 시각의 이미 보낸 시작 알림을 후속 ID 때문에 재발송하지 않는다.
- 트랜잭션 실패 시 알림함·outbox가 생성되지 않는다. Push 실패는 예약 성공을 되돌리지 않는다.
- worker 재시작·중복 실행·발송 후 처리기록 전 중단·일시 오류·만료 endpoint를 검증한다. DB 알림은 중복되지 않고 외부 표시 중복 가능성은 기록·완화한다.
- 탈퇴·비활성·팀 소속 변경 후 대기 Push 수신자를 다시 확인한다. 존속 팀 예약의 creator 탈퇴만으로 다른 조원의 예정 알림을 종료하지 않는다. 팀 해체 결과 안내에 필요한 관련 당사자 정보가 사라지지 않는다.
- 중요 공지는 전체 활성 회원에게 전달한다. 일반 공지 Push는 확정되지 않은 범위를 자동으로 확대하지 않는다.
- 알림 읽음 처리와 구독 등록·해제는 본인만 가능하다. 한 기기에서 계정 전환 시 이전 계정 Push 연결이 남지 않는다.

## 11. 중요한 브라우저·실기기 흐름

### 내 공연조 일정 자동화·브라우저 검증

| 시나리오 | 확인할 결과 |
|---|---|
| 공연조 하나·복수 소속 | 현재 소속 전체 또는 선택한 팀 일정만 표시; 다른 팀원이 만든 팀 예약도 포함 |
| 일반/고정 통합 | MANUAL과 실제 FIXED 예약을 한 목록에 표시; 개인·취소·교체·미개방 패턴은 제외 |
| 패턴 수정·회차 취소 | 최신 실제 예약 시간으로 갱신, 취소한 회차만 제외, 다음 주 회차 유지 |
| 날짜·시간·상태 | 서버 today~bookableThrough의 OPEN 날짜, 날짜/시작 시간 오름차순, 확정/진행 중/종료 구분 |
| 팀 필터·빈 상태 | 현재 소속만 선택 가능, 결과가 없으면 안내와 시간표 연결 |
| 일정 선택 | `/reservations?date=YYYY-MM-DD`의 해당 날짜와 기존 상세/취소 권한 적용 |
| 접근·계정 변경 | 미로그인 차단, 미소속 예약 제외, 다른 계정/소속 변경 후 이전 Query 초기화 |
| PC·모바일·회귀 | 가로 overflow 없이 시간/팀/출처 읽기, 기존 예약 생성·취소와 관리자 흐름 유지 |

프론트 단위 테스트는 목록 선택·정렬·OPEN/소속/상태 필터와 기간 API 요청·Query 갱신을 확인하고, 실제 브라우저 검증은 별도 임시 PostgreSQL의 합성 계정으로 수행한다. 기존 실제 개발 DB 예약은 검증 fixture로 변경하지 않는다. 최신 실행 수치와 성공/미실시 범위는 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md)의 6절에 기록한다.

1. 모바일과 PC에서 같은 날짜·자원의 상태와 정책을 확인하고 화면 전환이 API·mutation을 중복 실행하지 않는지 확인한다.
2. 일반 신규 개인 예약은 악기 하나, 교환 예외는 정확히 두 개까지 선택하게 한다. 90→두 60 배정 순서를 확인한다.
3. 남은 시간·60분 사용량·고장 경고·시작 직전 변경 금지·교환 만료·권한 상실의 메시지를 확인한다.
4. 두 사용자 화면에서 생성·취소·변경 후 polling/focus/refetch로 반영되는지, 충돌 후 재선택할 수 있는지 확인한다.
5. 모바일에서 시간·자원·긴 팀명·곡명이 잘리지 않고 가로 표 축소에 의존하지 않는지 확인한다. 터치·키보드·대비·하단 안전 영역을 확인한다.
6. iPhone Safari 홈 화면 앱, Android Chrome에서 설치·standalone·권한 허용·거절·실제 업무 Push·알림 클릭 후 최신 상태를 확인한다.
7. 미설치·미허용·오프라인·재연결에도 수신함과 정책이 일관적인지 확인한다. 오프라인 예약 변경 자동 제출은 없어야 한다.
8. 로그아웃·다른 계정 로그인 후 이전 데이터·알림·service worker 캐시가 노출되지 않는지 확인한다.

실제 기기 검증을 브라우저 화면 크기 에뮬레이션만으로 완료했다고 기록하지 않는다. 테스트 참여자와 기기는 운영 준비 체크리스트에서 확보한다. 지금 추가 시간 확보 질문을 요구하지 않는다.

### 다이어리 UI 최신 검증 (2026-10-11)

`codex/diary-ui-redesign` 로컬 최종 검사에서 Frontend 11개 파일·88건, 타입·ESLint·Next production build를 통과했다. 격리 DB의 실제 브라우저로 로그인·초대 가입·0/1/복수 소속·계정 전환·공유/팀 예약·취소·한도·불확실 응답 동일 요청 재확인·권한 회수·세션 만료와 기존 관리/일정 화면을 확인했다. 375~1920px 실제 viewport 8개에서 3단/2단/하루 10개 카드 전환과 가로 넘침 없음, modal Tab/Shift+Tab·Escape·포커스 복원을 확인했다. 실제 개발 DB 26개 테이블 건수·해시와 Flyway V1~V5·기존 관리자·Docker 볼륨을 보존했다.

후속 사용자 화면 피드백을 반영한 최종 화면은 작은 `JEONGEUM · SENTIMENTAL MUSIC`·굵은 닉네임 인사말·연한 로그인 ID/전역 역할을 표시한다. 모바일은 전체 제목·`STUDIO NOTE` 배지와 소개·계정·더보기 행을 유지한다. 최종 인사말 수정 후 프론트 88건·타입·lint·build를 통과했고, 격리 DB 합성 관리자·회원으로 실제 320/375/390/768/1440px에서 가로 넘침 없음·계정 안내 한 줄·계정 전환 후 이전 정보 비노출을 확인했다.

이번 UI 요청에서 백엔드는 변경/테스트 재실행하지 않았고 기존 JUnit 114건 결과를 확인했다. 실제 iOS/Android·가상 키보드·200% 확대·스크린리더·offline 전환·PWA/Push·운영 검증을 통과한 것으로 간주하지 않는다. 제어된 proxy 409/502/503과 실제 API 방어 검사를 구분한 시나리오·수정 파일·증빙·직접 확인 절차는 [DIARY_UI_REDESIGN](DIARY_UI_REDESIGN.md)을 따른다. 커밋·Push·`main` 대상 초안 PR·새 원격 CI 확인은 사용자 승인 범위이며, 새 원격 CI 결과는 다이어리 UI PR의 검사에서 확인한다. 정식 전환·`main` 병합은 별도 승인 후 진행한다.

## 12. 배포·백업·운영 종료 체크리스트

2026-10-10 최신 검증에서 Backend 114건(반복 배정 31건·기본 예약 31건), Frontend 66건(반복 배정 15건·내 공연조 일정 9건 포함), 타입·lint·양쪽 production build를 통과했다. 격리 DB 실제 백업 복원, 실제 서버 시작·종료·재시작과 개발 DB Flyway V1~V5·계정/예약/볼륨 보존도 확인했다. UI 단계 최종 대조는 세션을 제외한 24개 테이블이 동일했으며 세션 테이블 변화(7→8개)는 별도로 기록했다. 제어된 자정 cron·실제 잠금 timeout·자동 재시도와 관리자 UI, 내 공연조 일정의 최신 실행 기록 및 미검증 항목은 [RECURRING_ASSIGNMENTS](RECURRING_ASSIGNMENTS.md)의 6절을 따른다. 아래 운영 체크리스트의 완료를 뜻하지 않는다.

- [ ] 실제 도메인 HTTPS, 로그인·쿠키·CSRF, 내부 앱→PostgreSQL 연결과 health 확인.
- [ ] 빈 DB migration 적용 및 기존 버전에서 업그레이드 확인; 적용된 migration 수정 없이 진행.
- [ ] 초대·회원·팀·팀장·팀 곡·반복 시간표·6자원 기초 데이터 확인.
- [ ] 예약 생성·변경·교환·공지·수신함·Push를 운영과 같은 설정으로 smoke test.
- [ ] 애플리케이션 재시작 후 고정 회차·예외·대기 교환·시작 알림·outbox 유지 확인.
- [ ] 백업 파일에서 격리 DB로 복원하고 예약·점유·한도·계보·공지·알림 건수와 조회 확인.
- [ ] 복원 환경은 외부 Push 발송을 끄고 실제 사용자에게 과거 업무를 재발송하지 않게 설정.
- [ ] 로그·오류·반복 실패 알림·DB 저장량·비용 확인 경로 문서화.
- [ ] 2026-12-11 종료 시 신규 예약·미래 Push·worker 정리, 최종 백업·복원 확인·문서 보존.
- [ ] 유료 서버/DB 리소스 종료와 잔여 과금 확인; 백업 보존 위치·접근 권한 확인.

검증 기록에는 수행 일시, 환경·버전, 시나리오, 성공/실패/미검증, 필요한 화면 또는 로그 증거와 해결 상태를 남긴다. 운영 사용자 개인정보는 테스트 데이터·포트폴리오 자료에 그대로 포함하지 않는다.

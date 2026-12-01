# 인증 세션 수명과 로그인 요청 제한 검증

기준은 `b8188f20`이다. 문제는 두 가지였다. 첫 CSRF 토큰을 받은 방문자가 로그인하지 않아도 JDBC 행의 유휴 만료가 90일이었다. 또한 기존 단일 JVM 제한기는 같은 ID의 자격 확인이 진행되는 동안 그 요청을 잔여 횟수에 반영하지 않았다. 첫 문제는 PostgreSQL의 실제 행으로 확인했고 두 번째 문제는 코드 검토 후 임계 경계에서의 동시 처리 계약을 단위 테스트로 고정했다.

## PostgreSQL과 HTTP에서 측정한 결과

2026-12-01, 같은 Windows PC·Java 21·BCrypt 비용 12·루프백 HTTP·Testcontainers PostgreSQL 17.11에서 변경 전후에 각각 새 DB를 만들었다. 아래 수치는 대상 메서드 두 개를 선택해 실행한 결과다. SQL 횟수는 해당 시나리오 직전에 테스트 DB의 `pg_stat_statements`를 초기화하고 세션 두 테이블을 참조한 SELECT 및 INSERT/UPDATE/DELETE의 calls를 합산했다. 실제 회원, 쿠키 값, SQL 원문, 백업 파일은 수집 대상에서 제외했다.

| 시나리오 | 변경 전 | 변경 후 |
| --- | --- | --- |
| 쿠키 없는 health 및 현재 회원 조회(401) | 세션 0, 조회 0 / 쓰기 0 | 세션 0, 조회 0 / 쓰기 0 |
| 첫 CSRF 발급 | 세션 1, 조회 1 / 쓰기 3 | 세션 1, 조회 1 / 쓰기 3 |
| 같은 쿠키로 CSRF 재발급 | 세션 합계 1, 조회 3 / 쓰기 1 | 세션 합계 1, 조회 3 / 쓰기 1 |
| 인증 전 JDBC 유휴 만료 | 7,776,000초 | **1,800초** |
| 인증 후 JDBC 유휴 만료 | 7,776,000초 | **7,776,000초** |
| 만료된 익명 1 + 유효 회원 1, 정리 직후 | 회원 1, 고아 속성 0 | 회원 1, 고아 속성 0 |
| 고정된 합성 로그인 12건 | 200 × 1, 401 × 10, 429 × 1 | 200 × 1, 401 × 10, 429 × 1 |
| HTTP 왕복 시간(ms), 401 평균 / 429 단건 / 200 단건 | 207.90 / 17.72 / 234.55 | 207.40 / 15.30 / 232.85 |

효과는 **익명 행의 유휴 보관 기간 단축**이다. 첫 발급에 필요한 행의 개수와 요청당 SQL은 동일했다. 실제 운영 DB 크기, 디스크 반환량, p95 또는 처리량 개선은 측정하지 않았다. 지연에는 루프백 HTTP 처리와 테스트 클라이언트 시간이 포함되며 횟수가 적어 성능 우위를 판정할 수 없다. 정리 호출은 만료 시간을 테스트 DB에서 이동한 뒤 실제 저장소 메서드로 수행했다. 운영 중 cron 지연을 측정한 값은 아니다.

### 화면 진입과 전체 회귀

별도 Testcontainers DB와 앱 JAR, 루프백 Next.js standalone 서버로 실제 화면도 확인했다. Headless Chrome의 새 프로필로 홈과 로그인 화면을 각각 열고 초기 로딩이 끝나 비회원 메뉴 또는 로그인 입력란이 표시된 뒤 JDBC 행 수를 읽었다. **홈 0행, 로그인 화면 0행**이었다. 이 두 브라우저 관측은 로컬 보조 시험으로, CI의 상시 HTTP 회귀와 구분한다.

로컬 Backend 전체 `test bootJar`에서 **418개 통과, 실패·오류·건너뜀 0개**를 확인했다. 코드 변경 전후 비교는 위 표의 동일한 HTTP 시나리오로 한정했다.

## 흐름과 호환성

- 홈과 로그인 화면은 공통 SessionProvider에서 현재 회원을 읽는다. 로그인 폼을 제출할 때 API 클라이언트가 CSRF 토큰을 요청한다. 요청 캐시는 NullRequestCache이고 CSRF는 지연 초기화를 유지한다.
- JdbcSessionCsrfTokenRepository는 세션 속성의 기존 직렬화 형식을 유지한다. 경쟁하는 첫 발급은 같은 DB 속성으로 수렴하며 응답은 각각 XOR 마스킹된다. ID 회전 시 메타데이터 즉시 반영과 이전 토큰 삭제가 필요해 해당 SQL과 IMMEDIATE flush를 유지했다.
- 새 세션의 서버 기본값만 30분이다. 회원은 자격 검증 후 탈퇴 처리와 공유하는 잠금에서 활성 상태를 재확인하고, ID 변경·CSRF 회전·SecurityContext 저장 후 90일을 설정한다. 다음 인증 요청에서 DB와 쿠키 만료를 연장한다. 요청마다 DB의 현재 역할·활성 상태로 인가하고, 비활성화 시 해당 세션을 폐기한다. 일반 로그아웃은 해당 기기의 Push 연결과 세션을 해제하고, 탈퇴는 회원 세션 전체를 폐기한다.
- 기존 익명 행에는 일괄 변경을 적용하지 않는다. 로그인하거나 기존 유휴 만료에 도달하기까지 이전 간격이 남을 수 있다. 최초 쿠키의 브라우저 수명은 종전과 같으며, 만료된 서버 행은 쿠키만으로 인증을 복원할 수 없다. 새 토큰은 다시 발급받을 수 있다.
- Spring Session JDBC 4.1.1의 기본 정리 주기는 매분이다. V1부터 존재한 만료 시각 인덱스와 속성의 ON DELETE CASCADE를 사용한다. 조회만 하는 방문은 이미 세션 0건이고, 쓰기 요청에는 서버가 검증할 CSRF 토큰이 필요하므로 무상태 토큰 전환과 별도 정리 작업을 추가할 근거가 없었다.

## 단일 JVM 제한기

ID별 실패 10회/10분, 초대별 60회/10분, 프로세스 전체 600회/분 및 동시 BCrypt 4개를 유지한다. 변경 후에는 잠금 안에서 같은 ID의 진행 중인 확인을 예약하고 계산은 잠금 밖에서 수행한다. 자격 오류만 실패로 반영하고 성공하면 같은 구간의 실패 수를 초기화한다. 운영상 오류나 수용량 거절은 예약 자리를 반환한다. 만료된 구간의 늦은 응답은 이전 구간 객체만 정산한다.

합성 단위 테스트는 남은 자리가 하나일 때 진행 중인 확인, 다른 회원의 정상 처리, 내부 오류 후 자리 반환을 확인한다. 시계를 이동해 실패 구간과 전역 예산이 복구되고, 20개 식별자의 만료 항목이 다음 처리 후 0개가 되는지도 확인한다. 최대 10,000개 제한은 코드에서 확인했다. 바이트 단위 힙 사용량과 최대 용량에서의 지연은 미측정이다. 만료 제거는 요청 시 맵을 순회한다.

JDBC의 회원 세션과 달리 제한 이력은 메모리에만 있다. 새 제한기 인스턴스의 예산은 독립적이고, 별도 웹 JVM을 실제 종료·시작하는 통합 테스트에서는 같은 PostgreSQL과 유효한 쿠키로 기존 로그인을 복구한다. 한 프로세스의 전역 예산을 소진하면 정상 회원도 일시적으로 제한될 수 있다. 단일 Backend에서는 별도 저장소 없이 자원 상한을 유지한다. 다중 인스턴스 도입이나 재시작 간 실패 이력 보존이 요구되면 공유 저장소·장애 시 로그인 가용성·추가 쓰기 비용을 함께 결정해야 한다.

## 재현과 회귀 범위

JDK 21과 Docker가 있는 PC에서 `backend` 디렉터리 기준으로 실행한다. 각 JDBC 테스트의 DB 접속값은 Testcontainers가 생성한다.

```powershell
.\gradlew.bat test --tests '*PersistentLoginIntegrationTest.anonymousReadsTokenIssuanceAndCleanupHaveMeasuredJdbcCosts' --tests '*PersistentLoginIntegrationTest.loginOutcomesAndLatencyStayWithinTheFixedWindowContract'
Select-String -Path build/test-results/test/TEST-*PersistentLoginIntegrationTest.xml -Pattern 'SESSION_AUDIT'
.\gradlew.bat test bootJar
```

이전 값은 기준 커밋의 별도 작업 트리에 위 두 측정 메서드와 같은 컨테이너 설정을 적용하고 익명 간격의 기대값을 7,776,000으로 두어 재현할 수 있다. 매 실행 시 지연은 달라질 수 있다. DB 확장과 통계 초기화는 격리 테스트 컨테이너에서만 실행한다.

- `PersistentLoginIntegrationTest`, `AuthenticationIntegrationTest`, `CsrfConcurrencyIntegrationTest`는 HTTP·쿠키·JDBC로 ID와 토큰 회전, 활성 세션 연장, 만료·폐기 후 거절, 가입, 권한, 다기기 로그아웃 및 재시작을 검사한다.
- `LifecycleIntegrationTest`, `PushIntegrationTest` 및 예약·공연조·알림 테스트는 탈퇴 경합, 기기별 연결과 기존 업무 회귀를 검사한다. 실기기 Push 수신은 이 PR에서 측정하지 않았다.

## 운영 성과와 README 범위

11월 30일 OS 재기동 및 12월 1일 Backend rc.9 교체는 별도의 **실제 운영 기록**이다. 이번 PR에서는 기존 보고서·외부 응답 CSV·12월 1일 SHA-256 목록을 로컬에서 대조했다. 원본은 비공개 보관한다. 이 PR의 변경은 운영 서버에 적용하지 않았다.

README 후속 변경은 기존 운영 구성 행을 Backend rc.9 및 Temurin 21.0.13.1+2-LTS로 정정하고, 12월 1일 외부 API 관측 중단 15.50초 및 전후 독립 복원을 한 문장으로 요약하는 범위가 적절하다. 인증 검증 수치는 이 문서로 연결한다. 개인 정보, 인프라 식별자, 원본 측정 파일은 공개할 필요가 없다. APT 빌드 재현성은 별도 유지보수 항목이다.

## 병합 전 추가 검증

- 같은 Gradle·Dockerfile·앱 소스에서 `e7ff188`의 Push CI는 7/7, 보고서만 추가한 `d94d4ac`의 PR CI는 두 번 모두 6/7이었다. 세 작업 모두 Ubuntu 24.04 실행기 이미지 `20261122.23.1`과 runner `2.338.2`였다. 실패는 이미지 빌드 시작 후 각각 36초와 39초에 Backend Gradle 명령 블록에서 발생했다. 별도 Backend 테스트·빌드는 통과했다. QA 프로세스의 1,200초 제한에 도달하지 않았고 JDK 설치 단계는 이미 끝났다. 비공개 하위 로그는 아티팩트로 남지 않아 과거 실패를 다운로드, 저장소 응답, 컴파일, JAR 검증 중 하나로 확정할 수 없다. [성공한 Push CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/46610024750) · [실패한 PR CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/46611103268)
- 별도의 새 BuildKit 빌더에서 `linux/amd64`, `--no-cache`, 비어 있는 Gradle 캐시로 같은 Dockerfile을 빌드했다. Gradle 9.8.1 다운로드와 JDK 설치, 컴파일, JAR 생성 및 최종 이미지 조립이 성공했다. Gradle이 기록한 빌드 시간은 53초다. 로컬 1회 성공으로 GitHub 실행기의 과거 네트워크 상태를 재현할 수는 없다. 기존 Compose 합성 HTTPS 검사는 별도 실행에서 재시작·복원을 포함해 58개 통과했다.
- 다음 실패부터는 Compose의 Backend Gradle 단계 번호로 로그를 한정하여 다운로드 통신, HTTP 응답 종류, 배포본 검증, 컴파일, 툴체인, 의존성 해석 신호를 고정 코드로만 기록한다. 식별할 신호가 없으면 기존 단계 코드로 남긴다. 원본 명령·URL·오류 출력은 공개하지 않는다.
- 로그인 전 CSRF를 이미 받았던 합성 방문자의 JDBC 행을 31분 유휴 상태로 만들었다. 같은 쿠키로 폼 제출 시 사용하는 순서대로 새 토큰을 받고 로그인한 결과, 만료된 ID와 교체된 익명 ID는 조회되지 않았고 새 회원 세션은 90일, 회원 조회는 HTTP 200이었다. 프런트는 제출 때마다 토큰을 새로 요청하고 Push 서비스 워커는 로그인 요청을 캐시하지 않는다. 이 항목은 실제 HTTP·PostgreSQL 검증이며 실기기 대기 시간 측정은 하지 않았다.
- 10분 구간 마지막에 시작한 합성 로그인의 성공을 다음 구간까지 지연시켰다. 응답 순서가 뒤바뀌어도 새 구간에 쌓인 실패가 지워지지 않았다. 기존 테스트는 성공·자격 실패·내부 오류·동시 BCrypt 한도에서의 정산을 함께 검증한다.

### 운영 Frontend rc.8의 보안 업데이트 판단

운영 기록에 고정된 rc.8 digest `sha256:3026cd6026727d71307226dc3cf24efb2312f871f629a3cf1b28b6948c78c165`의 이미지를 네트워크 없이 로컬에서 열어 Next.js **16.4.2**를 확인했다. 이미지 소스 `abb6c9b`의 설정과 코드를 공급자 공지와 대조했다. `npm audit --omit=dev`는 Moderate 패키지 1개에 공지 7개를 연결한다. 일곱 공지의 16.x 수정 버전은 16.4.5이며 이 잠금 파일에서 npm이 제시한 업데이트는 16.4.6이다.

| 공지의 영향 조건 | rc.8에서 확인한 범위 |
| --- | --- |
| 특정 캐시 함수·키 또는 Cache Components의 공유 셸 | 해당 캐시 API·설정을 사용하는 코드가 발견되지 않았다. [중첩 캐시](https://github.com/vercel/next.js/security/advisories/GHSA-mfr8-8qww-v76h) · [루트 매개변수](https://github.com/vercel/next.js/security/advisories/GHSA-vc7v-qv4w-wrv8) · [바이너리 캐시 키](https://github.com/vercel/next.js/security/advisories/GHSA-rhh4-g77r-r9qj) · [공유 셸](https://github.com/vercel/next.js/security/advisories/GHSA-vvgp-ww4w-46vf) |
| Edge 라우트가 쿠키를 설정하거나 Next 라우트가 업스트림 Response를 그대로 전달 | 해당 라우트가 없고 Caddy가 인증 API를 Backend로 직접 전달한다. [Edge 쿠키](https://github.com/vercel/next.js/security/advisories/GHSA-f3mh-rxg3-f5g2) · [응답 전달](https://github.com/vercel/next.js/security/advisories/GHSA-pc58-hwjq-p385) |
| 자체 호스팅 이미지 최적화기에 신뢰할 수 없는 SVG가 도달 | 이미지 최적화기를 사용한다. 화면의 입력은 번들 로고·마스코트이며 외부 이미지 허용 설정은 발견되지 않았다. 외부에서 전달 가능한 모든 입력을 배제하지는 못했다. [이미지 최적화](https://github.com/vercel/next.js/security/advisories/GHSA-7qx7-33qx-rqx2) |

Frontend는 별도 유지보수 PR에서 수정 버전으로 올리고 잠금 파일, 운영 의존성 감사, 이미지 표시, 로그인 프록시와 standalone 컨테이너를 함께 다시 검증하는 것이 적절하다. 운영 시스템에 보안 시험을 수행하지 않았다.

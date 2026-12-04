<div align="center">

<img src="frontend/public/jeongeum-logo.jpg" alt="정음 JEONGEUM 로고" width="112" />

# 정음 | JEONGEUM

**실제 밴드 동아리가 사용하는 합주실 예약·공연조 관리 서비스**

Java 21 · Spring Boot · PostgreSQL · Next.js · Docker · AWS

[실제 서비스](https://bandjeongeum.studio/) · [핵심 설계](#설계) · [테스트·CI](#테스트와-ci) · [기술 문서](#기술-문서)

</div>

## 핵심 성과

**31일 일정 조회·동시 사용자 30명** 조건에서 p95 **64.3% 감소**, 처리량 **166.6% 증가**, 요청당 SQL **86.7% 감소**. 동일 호스트·합성 데이터·Docker 자원 제한에서 A→B→B→A로 비교한 결과입니다. [통합 성능 검증](docs/portfolio/PERFORMANCE_FINAL_COMPARISON.md) · [전체 측정표와 그래프](docs/portfolio/performance-final/MEASUREMENTS.md)

| 지표 | 최초 기준 A | 최종 개선 B |
| --- | ---: | ---: |
| p95 | 792.5ms | 283.2ms |
| 처리량 | 69.2 RPS | 184.5 RPS |
| SQL/요청 | 180.13회 | 24.00회 |

합성 실험 390회에서 HTTP 155,328건, 고유 신규 예약 14,028건, 예상 충돌 2,424건을 확인했습니다. 예상 밖 오류와 예약 정합성 위반은 각각 0건이었습니다.

**2026년 12월 4일 운영 검증**에서 최적화 코드를 포함한 Backend rc.11을 단독 교체했습니다. 기존 PostgreSQL 컨테이너·볼륨을 보존했고, 교체 전후 암호화 백업의 별도 PostgreSQL 복원과 정규 백업 재개를 확인했습니다. [실제 운영 배포 검증](docs/portfolio/PERFORMANCE_PRODUCTION_ROLLOUT.md)

## 프로젝트 소개

약 **40명이 활동하는 밴드 동아리**의 회원·공연조·연습곡과 합주실 이용 일정을 한곳에서 관리하기 위해 시작했습니다. 개인 주도로 백엔드 설계와 구현, 프론트엔드, 테스트, 배포·운영을 맡았으며 **2026년 10월 29일부터 실제 예약 앱을 공개 운영**하고 있습니다.

| 영역 | 주요 기능 |
| --- | --- |
| 예약·점유 | 개인의 악기별 공유 예약, 공연조의 합주실 독점 예약, 취소·변경·교환 |
| 일정·반복 배정 | 오늘 포함 31일, 하루 22개 시간 블록, 주간 고정 배정과 회차별 예외 |
| 회원·권한 | 1회용 개인 초대 가입, JDBC 세션, 전체 관리자·팀장·일반 회원별 권한 |
| 알림·화면 | 공지·개인 알림함·Web Push, PC·모바일 반응형 화면 |

[예약 운영 규칙](docs/RESERVATION_RULES.md) · [기존 상세 README 보존본](docs/README_FULL_ARCHIVE_2026-11-15.md)

## 설계

### 예약 충돌과 변경 실패를 트랜잭션으로 처리

개인은 악기별로 합주실을 공유하고 공연조는 합주실 전체를 독점합니다. `JdbcTemplate`으로 PostgreSQL 잠금 순서를 명시하고, 점유 제약과 `quota_entries` 이용 한도 원장을 함께 검증합니다. 변경·교환은 원본 점유 해제, 새 예약 및 점유 생성, 한도 반영을 한 트랜잭션에서 처리하므로 실패 시 원본 상태로 돌아갑니다. 실제 PostgreSQL을 띄운 Testcontainers 테스트에서 동시 요청 뒤 예약·점유·한도·이력까지 대조했습니다. [예약 Repository](backend/src/main/java/kr/jeongeum/scheduler/reservation/repository/ReservationRepository.java) · [동시성 검증](docs/portfolio/RESERVATION_CONCURRENCY_VERIFICATION.md) · [ERD와 잠금 설계](docs/ERD.md)

### 권한을 유지하면서 일정 조회의 잠금과 SQL을 줄임

날짜 준비 상태를 일괄 조회해 미준비 날짜만 개방하고, 준비된 일정은 공통 디렉터리 행에 공유 잠금을 사용합니다. 잠금 아래에서 권한·소속·날짜 상태를 확인합니다. 일정에 영향을 주는 쓰기는 같은 행의 배타 잠금으로 순서를 지킵니다. 일정 요약에 필요한 공연조 이름·활성 상태를 한 번에 읽어 요청 안에서 재사용했습니다. [날짜 준비 일괄 조회](docs/portfolio/BOOKING_READINESS_BATCH.md) · [공유 잠금 검증](docs/portfolio/SHARED_SCHEDULE_READ.md) · [공연조 메타데이터 일괄 조회](docs/portfolio/SCHEDULE_TEAM_METADATA_BATCH.md)

### 세션 수명과 개인정보 조회 범위를 관리

Spring Security와 서비스 권한 검사에 현재 회원 상태·소속을 반영합니다. JDBC 세션의 익명 유휴 만료는 30분, 인증 세션은 90일입니다. BCrypt 해시 조회는 인증 경로로 제한하고, 일반 회원 조회와 Push 기기 목록·해제는 각 동작에 필요한 열만 조회합니다. [인증·세션 검증](docs/portfolio/AUTH_SESSION_VERIFICATION.md) · [권한·개인정보 검증](docs/portfolio/AUTHORIZATION_PRIVACY_VERIFICATION.md)

### 검증된 이미지로 교체하고 복구 가능성을 확인

GitHub Actions에서 합성 스택을 검증한 뒤 GHCR의 불변 digest를 발행합니다. rc.11은 실제 발행 이미지의 혼합 구성과 rc.10 앱 롤백을 합성 PostgreSQL에서 검증했습니다. 운영에서는 기존 DB와 볼륨을 유지한 채 Backend만 교체했고, S3 암호화 백업과 별도 설정 복구본을 독립 복원했습니다. [공식 이미지 발행](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47080217357) · [운영 백업과 복원](docs/OPERATIONAL_DATABASE_BACKUPS.md) · [12월 4일 배포 기록](docs/portfolio/PERFORMANCE_PRODUCTION_ROLLOUT.md)

## 프로젝트 구조

```text
backend/           Spring Boot API, 기능별 패키지, Flyway, PostgreSQL 통합 테스트
frontend/          Next.js UI, 공통 API 클라이언트, 프론트엔드 테스트
deploy/            운영 Compose, Caddy, 백업 설정 예시
scripts/           로컬 검증, 이미지 발행, 복구와 성능 실험 도구
docs/              API·ERD·운영 문서와 포트폴리오 검증 보고서
.github/workflows/ CI, 성능 측정 도구 계약 검사, 공식 이미지 발행
```

Caddy가 같은 HTTPS origin에서 Next.js 화면과 Spring API를 제공하고, Backend가 PostgreSQL에서 세션과 예약 상태를 관리합니다. systemd 타이머는 S3 암호화 백업과 CloudWatch 감시를 실행합니다. [아키텍처](docs/ARCHITECTURE.md) · [API 명세](docs/API.md)

## 기술 스택

| 영역 | 기술 |
| --- | --- |
| Backend | Java 21, Spring Boot 4.1.1, Spring MVC, Spring Security, Spring Session JDBC |
| DB | Spring JDBC / JdbcTemplate, PostgreSQL 17.11, Flyway V1~V13 |
| Frontend | Next.js 16.4.6, React, TypeScript, Tailwind CSS, TanStack Query |
| 테스트·CI | JUnit, Testcontainers, Vitest, Gradle, npm, GitHub Actions |
| 운영 | Docker Compose, AWS Lightsail, GHCR, Caddy, S3, CloudWatch, systemd, age |

## 테스트와 CI

| 검증 시점·대상 | 기록된 결과 |
| --- | --- |
| PR #57 최종 HEAD `4dfe1a75`의 로컬 검증 | Backend 442개, Frontend 441개, 성능 도구 계약 5개 통과. Frontend 타입 검사·lint·production build 성공 |
| 발행 소스 `62d71964`의 main Push CI | 일반 7/7, 성능 도구 1/1. 백업 qualification에서 실제 systemd·PostgreSQL QEMU 게스트 검사 18/18 |
| rc.11 공식 Prepare·Publish | 합성 운영 스택 58/58. 별도의 발행 이미지 기반 혼합 구성·롤백 검사 140/140 |

PR #58의 문서 병합 SHA `8f376d1a`에서는 경로 필터에 따라 자동 CI 실행이 없었습니다. [PR #57 로컬 검증 기록](docs/portfolio/SCHEDULE_TEAM_METADATA_BATCH.md) · [발행 소스 일반 CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47060718522) · [발행 소스 성능 도구 CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47060718444) · [CI 설정](.github/workflows/ci.yaml) · [테스트 계획](docs/TEST_PLAN.md)

## 운영 배포 현황

**2026년 12월 4일 KST 검증 기준**으로 Backend **rc.11**, Frontend **rc.10**, Caddy **rc.3**, PostgreSQL **17.11**, Flyway **V13**입니다.

- Backend 중지 시작 후 **16.95초**에 새 Backend가 healthy가 됐고 **18.38초**에 외부 API가 처음 정상 응답했습니다. 교체 중 API 502가 4건 관측됐습니다.
- 기존 세션과 신규 로그인, 1일·31일 일정, 공연조·알림 조회를 확인했습니다. 배포 전후 독립 DB 복원, 운영 설정 복구본 34파일 대조, 다음 정규 백업과 CloudWatch 지표 수신도 완료했습니다.
- 운영 일정 조회 지연 분포, 예약 쓰기 성능, JVM GC는 미계측입니다. [실제 배포 관측과 검증 범위](docs/portfolio/PERFORMANCE_PRODUCTION_ROLLOUT.md)

## 로컬 실행

Java 21, Node.js/npm, Linux 컨테이너를 실행하는 Docker Desktop이 필요합니다. 로컬 통합 테스트는 격리된 Testcontainers PostgreSQL과 합성 데이터를 사용합니다. 별도 개발 DB와 설정을 준비하세요. [개발 환경](docs/DEV_ENVIRONMENT.md) · [최초 설정](docs/INITIAL_SETUP.md) · [Backend 실행](backend/README.md) · [Frontend 실행](frontend/README.md)

## 기술 문서

| 주제 | 문서 |
| --- | --- |
| 예약·권한 | [예약 동시성](docs/portfolio/RESERVATION_CONCURRENCY_VERIFICATION.md) · [인증·세션](docs/portfolio/AUTH_SESSION_VERIFICATION.md) · [권한·개인정보](docs/portfolio/AUTHORIZATION_PRIVACY_VERIFICATION.md) |
| 성능 병목 분석 | [최초 성능 기준선](docs/portfolio/PERFORMANCE_BASELINE.md) · [날짜 준비](docs/portfolio/BOOKING_READINESS_BATCH.md) · [공유 잠금](docs/portfolio/SHARED_SCHEDULE_READ.md) · [공연조 일괄 조회](docs/portfolio/SCHEDULE_TEAM_METADATA_BATCH.md) |
| 성능·운영 결과 | [최종 통합 성능 비교](docs/portfolio/PERFORMANCE_FINAL_COMPARISON.md) · [실제 운영 배포 검증](docs/portfolio/PERFORMANCE_PRODUCTION_ROLLOUT.md) · [배포 이력](docs/DEPLOYMENT.md) |
| 정책·구조와 개발 이력 | [프로젝트 전제](docs/PROJECT_CONTEXT.md) · [예약 정책](docs/RESERVATION_RULES.md) · [상세 README 보존본](docs/README_FULL_ARCHIVE_2026-11-15.md) |

---

<div align="center">
  <sub>Built for JEONGEUM · SENTIMENTAL MUSIC</sub>
</div>

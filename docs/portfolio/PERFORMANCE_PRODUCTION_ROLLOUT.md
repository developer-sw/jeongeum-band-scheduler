# 일정 성능 개선의 실제 운영 배포 검증

2026년 12월 4일 KST에 Backend rc.11을 배포했다. PostgreSQL 컨테이너와 기존 데이터 볼륨을 유지했고, Frontend와 Caddy의 컨테이너 ID도 교체 전후 일치했다. 외부 API는 교체 구간에 502 응답 4건을 반환했으며, 기존 Backend 중지 시작 후 18.38초에 첫 정상 응답을 확인했다. 배포 전후 독립 DB 복원과 다음 시간별 백업·CloudWatch 지표 갱신을 확인한 뒤 작업을 종료했다.

## 병목과 개선 범위

31일 일정 조회에서는 날짜마다 준비 상태를 확인하고, 공통 디렉터리 배타 잠금 아래 날짜 행을 잠근 뒤 공연조 표시 정보를 반복 조회했다. 조회 비용을 줄이면서 권한 회수 순서와 예약·점유·한도의 트랜잭션 규약을 지켰다.

| PR | 개선·검증 |
| --- | --- |
| [#52](https://github.com/developer-sw/jeongeum-band-scheduler/pull/52) | 인증의 해시 조회를 분리하고 일반 회원 및 Push 기기 조회를 필요한 열로 제한했다. [권한·개인정보 검증](AUTHORIZATION_PRIVACY_VERIFICATION.md) |
| [#54](https://github.com/developer-sw/jeongeum-band-scheduler/pull/54) | 예약 가능 날짜의 준비 상태를 한 번에 읽고 미준비 날짜는 기존 개방 경로로 처리했다. [날짜 준비 일괄 조회](BOOKING_READINESS_BATCH.md) |
| [#55](https://github.com/developer-sw/jeongeum-band-scheduler/pull/55) | 준비된 일정은 공통 행의 공유 잠금 아래 읽고 현재 권한을 재검증한다. 관련 쓰기 경로는 같은 행의 배타 잠금을 사용한다. [공유 잠금 검증](SHARED_SCHEDULE_READ.md) |
| [#57](https://github.com/developer-sw/jeongeum-band-scheduler/pull/57) | 필요한 공연조 이름과 활성 상태를 한 번에 읽어 요청 안에서 재사용한다. [공연조 메타데이터 일괄 조회](SCHEDULE_TEAM_METADATA_BATCH.md) |
| [#58](https://github.com/developer-sw/jeongeum-band-scheduler/pull/58) | 최초 기준 A와 세 차례 최적화를 반영한 최종 B의 통합 비교를 기록했다. [통합 성능 보고서](PERFORMANCE_FINAL_COMPARISON.md) |

### 격리 환경에서 측정한 통합 성능

동일 호스트·합성 데이터·Docker 자원 제한에서 주 실험을 A1→B1→B2→A2 순서로 실행했다. 31일 일정·동시 사용자 30명 결과는 반복별 통계의 중앙값이다.

| 지표 | 최초 기준 A | 최종 개선 B | 개선율 |
| --- | ---: | ---: | ---: |
| p50 | 380.9ms | 153.1ms | |
| p95 | 792.5ms | 283.2ms | 64.3% 감소 |
| p99 | 1,043.0ms | 354.4ms | |
| 처리량 | 69.2 RPS | 184.5 RPS | 166.6% 증가 |
| 전체 SQL/요청 | 180.13회 | 24.00회 | 86.7% 감소 |
| 명시적 BEGIN/요청 | 36회 | 5회 | 86.1% 감소 |
| 공연조 단건 SQL/요청 | 35.13회 | 0회 | |
| 공연조 일괄 SQL/요청 | 0회 | 1회 | |

총 390회 실험, HTTP 155,328건, 고유 신규 예약 14,028건, 예상 충돌 2,424건에서 예상 밖 오류와 정합성 위반이 각각 0건이었다. 1일 조회·동시 5명과 10명의 p95, 일부 쓰기 지연은 증가했다. 31일·30명에서 개선 코드의 Backend CPU는 1.25코어 할당 한도에 도달했고 HikariCP 대기 피크는 26개였다. [전체 조건표](performance-final/MEASUREMENTS.md) · [비교 그래프](performance-final/comparison.svg) · [공개 실행별 집계](performance-final/RUNS.json)

## 발행 이미지와 교체 판단

[공식 발행 실행 47080217357](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47080217357)의 발행 소스는 `62d7196433fa4a632e7f04ff7477abb3146b5959`다. 이후 문서 병합 SHA `8f376d1a22717d978ba6a908f4d63bb956ea3d18`에는 통합 성능 보고서와 집계가 추가됐다. 두 SHA의 Backend 업무 소스 트리는 통합 측정 B와 일치한다.

공식 Prepare와 Publish는 첫 실행에서 성공했다. 스키마 v3 발행 JSON의 Backend 참조와 발행 환경 파일의 유일한 `BACKEND_IMAGE`가 일치했고 실제 GHCR manifest, config, OCI revision, linux/amd64, 비root 사용자와 Temurin 21.0.13.1+2-LTS를 확인했다.

| 서비스 | 교체 전 버전 | 교체 후 버전 | 불변 manifest digest |
| --- | --- | --- | --- |
| Backend | rc.10 | rc.11 | 전 `sha256:cb2d0f548171aac7ee290e087721110f95611a518467c1dec8eb4fea797dc1a7` · 후 `sha256:ca44333980a46ffc42e624f51a3118d4db5903e94da8b30a479ab809e6d3a2ff` |
| Frontend | rc.10 | rc.10 | `sha256:c635796ceeae9cab343893ffa8e27373b3a5d8f3628ab853e7ecf702c4cbd4ff` |
| Caddy | rc.3 | rc.3 | `sha256:9876276ae2e2de72212e1028c5b3cba74a99ee32e7ce17dd7f0a7d4c2000cb5c` |
| PostgreSQL | 17.11 | 17.11 | `sha256:3645570cccdfa447589da9f57dd740faa29b30938e861289a5574b6ca6b03826` |

앱 이미지는 프로젝트의 GHCR `backend`, `frontend`, `caddy` 패키지, PostgreSQL은 Docker Hub 공식 `postgres:17.11-bookworm`을 사용했다.

**GO 판단.** 실제 운영 스택의 health·자원 여유와 경보 상태, 정확한 rc.11 이미지와 로컬 rc.10 롤백 이미지, 유효 Compose의 변경 한 항목, 직전 암호화 백업의 독립 복원, 기존 설정 복구본과 백업 출처의 안전한 전환 절차를 확인했다. 발행·구성·복원 검증이 실패하면 중지 전에 작업을 보류하고, 교체 후 180초 안에 정상화하지 못하거나 지속적인 API·권한·데이터 이상이 발생하면 rc.10 앱과 해당 설정을 복구하는 기준을 사용했다. 앱 롤백의 복구 대상은 Backend와 그 설정이며 운영 PostgreSQL은 제자리에 둔다.

**혼합 구성·롤백 리허설.** 공식 합성 스택 검사 58/58과 별도로 발행 이미지 기반 검사 **140/140**을 통과했다(전환 단계 간 반복 포함). 같은 합성 PostgreSQL에서 rc.10 → rc.11 → rc.10으로 교체하면서 TLS, 세션·CSRF, 권한, 1일·31일 일정, 반복 배정, 예약 생성·수정·취소·교환, 충돌·멱등성, Flyway V13, 외래 키와 점유·한도·원장 지문을 검사했다. 최종 합성 덤프를 별도 DB에 복원해 소유권·지문·세션·예약 조회를 대조했다. 해당 합성 교체에서 새 Backend가 healthy가 된 시각은 교체 시작 후 **7.10초**였다.

## 운영 교체와 외부 응답 관측

기존 Backend의 정상 종료를 확인한 뒤 Backend만 재생성했다. 실행 중인 두 Backend의 worker가 겹치지 않았다. 실제 변경된 Compose 값은 `services.backend.image` 하나였다. 다른 세 컨테이너 ID와 네 서비스의 마운트가 일치했고, 네 서비스 모두 healthy 상태로 검증을 마쳤다. 운영 앱 롤백은 필요하지 않았다.

| 2026-12-04 KST | 관측 |
| --- | --- |
| 13:13:13.972 | 기존 Backend 중지 시작 |
| 13:13:15.675 | 외부 API 첫 HTTP 502 |
| 13:13:28.275 | 외부 API 마지막 HTTP 502 |
| 13:13:30.919 | 신규 Backend healthy, 중지 시작 후 16.95초 |
| 13:13:32.356 | 외부 API 첫 HTTP 200/UP, 중지 시작 후 18.38초 |

외부 PC에서 홈페이지와 API를 각각 13:12:25~13:17:42에 관측했다. 개별 프로브는 응답 완료 후 4초 간격, timeout 4초로 실행했다. 홈페이지는 **78/78 HTTP 200**, API는 **HTTP 200/UP 74건과 HTTP 502 4건**이었다. 첫 502에서 첫 정상 응답까지 **16.68초**는 두 표본 시각의 차이다. 표본 사이의 중단 경계와 장기 가용성은 이 관측 범위를 벗어난다.

운영 사용자가 기존 세션에서 1일·31일 일정, 공연조·알림 조회와 별도 창의 신규 로그인을 확인했다. 익명·인증 세션 유휴 정책은 각각 30분·90일이었다. 초기 로그에서 Backend 오류 및 worker 경고가 각각 0건이었다. 교체 전후 주요 업무 테이블의 집계 지문과 기존 기본 키를 대조했다. PostgreSQL 17.11, 테이블 39개, 시퀀스 29개, Flyway V1~V13, 시간 블록 22개를 확인했다. 외래 키 83개의 고아 참조와 예약 점유·중복 점유·일일 한도·원장 위반은 각각 0건이었다.

## 백업 출처 전환과 독립 복원

| KST 스냅샷 | 검증 범위 |
| --- | --- |
| 13:09:11 · 교체 전 rc.10 | 정확한 S3 객체 버전·크기·SHA-256 및 재다운로드한 암호문 검증. 복구 PC의 새 PostgreSQL·빈 DB·전용 볼륨에 독립 복원 |
| 13:13:33 · rc.11 전환 | 실제 네 이미지 조합의 시간별·주간 암호문과 새 성공 상태 생성. 정확한 S3 객체 버전·크기·SHA-256 대조 및 시간별 암호문 독립 복원 |
| 14:00:22 · 정규 타이머 | 새 시간별 버전의 크기·체크섬 메타데이터·암호화 확인, 14:00:28 백업 서비스 정상 종료. 전환 시 만든 주간 버전도 대조 |

두 독립 복원은 네트워크와 공개 포트가 없는 별도 대상으로 수행했다. 각 스냅샷의 데이터·시퀀스 지문, 소유권, Flyway와 관계·예약 무결성을 대조했다. 교체 전 복원은 복구 PC에 지정된 PostgreSQL 이미지가 없어 대상 생성 전에 멈췄고, 동일 digest를 확보한 뒤 같은 S3 버전으로 완료했다.

백업·감시 타이머는 약 26초간 일시 정지했다. 기존 백업 설정과 성공 상태는 보호 사본에 보존했다. 기존 잠금과 검증 절차로 신규 출처의 실제 객체와 성공 상태를 검증한 뒤 설정과 상태를 함께 전환했다. 백업 출처의 공통 SHA는 혼합 조합을 식별하며 각 이미지의 제작 revision은 이미지별로 기록했다. 두 타이머를 활성 상태로 복구한 뒤 정규 실행을 확인했다.

새 설정 복구본은 이전 복구본과 별도로 암호화했다. 복구 PC의 디스크에 복원한 선택 파일 **34/34개**의 내용과 Linux 메타데이터가 운영 기준과 일치했다. 14:01 CloudWatch 백업 경과 시간은 **0.71분**이었고, 새 정규 백업 전 13:56 표본은 **42.5분**이었다. 경보는 정상 상태였다. [백업·복구·감시 설계](../OPERATIONAL_DATABASE_BACKUPS.md)

## 테스트 근거와 검증 한계

- PR #57 최종 HEAD `4dfe1a75`에서 로컬 Backend 442개, Frontend 441개, 성능 도구 계약 5개와 Frontend 타입 검사·lint·production build가 통과했다. [PR #57 검증 기록](SCHEDULE_TEAM_METADATA_BATCH.md)
- 발행 SHA `62d71964`의 main Push 일반 CI 7/7, 성능 도구 CI 1/1을 확인했다. 일반 CI의 실제 QEMU 게스트 검사는 18/18로, 게스트의 systemd Persistent 타이머와 PostgreSQL 지연 기동을 검증했다. QEMU exit 0, OOM 종료 없음, 결과 마커 1개였다. 문서 병합 SHA `8f376d1a`에는 경로 필터에 따른 자동 실행 기록이 없다. [일반 CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47060718522) · [성능 도구 CI](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47060718444)
- 운영 1일·31일 일정의 지연 분포, 예약 쓰기 성능, JVM GC는 미계측이다. 운영에서는 조회와 인증을 확인했다. 운영 시험 예약과 실기기 Push 수신은 이번 배포에서 검증하지 않았다.
- 독립 복원 범위는 선택한 DB 스냅샷 두 개와 설정 34파일이다. 정규 백업의 새 객체는 버전·메타데이터와 감시로 검증했다. 새 VM 전체 복구와 경보 전달은 이번 실행의 검증 범위 밖이다.
- 공개 근거는 [공식 발행](https://github.com/developer-sw/jeongeum-band-scheduler/actions/runs/47080217357), [통합 성능 비교](PERFORMANCE_FINAL_COMPARISON.md), 이 문서의 비민감 집계다. 원본 운영 응답 CSV, 복원 영수증, 체크섬 목록 등 비공개 증빙 **37개 파일**은 별도로 보존했고 문서 작성 시 목록과 재대조했다.

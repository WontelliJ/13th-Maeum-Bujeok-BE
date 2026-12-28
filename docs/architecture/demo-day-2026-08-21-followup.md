# 데모데이(2026-08-21) 관측 결과 후속 조치

- 작성: 2026-12-28 · 브랜치 `fix/demo-day-findings` (기준 `develop` da1e7e3)
- 코드와 이 문서는 Claude(AI)가 작성했다. 관측과 원인 분석(Grafana·EC2 로그 대조)은 우재원이 데모 직후 했다.

## 1. 관측 (20:30~21:00 KST, Micrometer → Prometheus → Grafana, EC2 app.log 대조)

| 지표 | 값 | 해석 |
|---|---|---|
| 전체 HTTP p95 | 약 348ms | 대부분 요청은 빠름 |
| `/api/home/summary` p95 최대 | 15.6s | 요청 스레드에서 홈 요약 AI(7~10초)를 동기로 기다림 |
| `/api/diaries` p95 최대 | 14.1s | 일기 저장 뒤 AFTER_COMMIT 리스너가 같은 요청 스레드에서 홈 요약 AI 호출 |
| Hikari active 최대 | 약 7/10 | 커넥션 풀 고갈 아님 |
| 5xx | 대부분 `/api/members/withdraw` | `diary_analysis → diaries` FK 오류 |

핵심: **AFTER_COMMIT은 "커밋 뒤에"이지 "다른 스레드에서"가 아니다.** 비동기 실행기로 뺀 일기 분석·주간 리포트는 응답과 분리돼 있었고, 홈 요약만 동기로 남아 있었다.

## 2. 조치

### 2-1. 홈 요약을 요청 경로에서 분리

| 고른 것 | 대안 | 이유 |
|---|---|---|
| `@Async("homeSummaryExecutor")` + AFTER_COMMIT | 리스너를 그대로 두고 AI 타임아웃만 줄임 | 타임아웃을 줄여도 사용자가 그만큼 기다린다. 다른 AI 작업과 같은 방식(전용 실행기)으로 맞춤 |
| 요약이 없을 때 규칙 기반 요약을 바로 저장·응답하고 AI는 비동기 | 202/"생성 중" 응답 | 프런트 응답 계약을 바꾸지 않음. 대가: 첫 화면은 규칙 기반 문구, 다음 조회부터 AI 문구 |
| 큐가 차면 버림(로그) | CallerRuns | CallerRuns는 요청 스레드로 되돌아와 지연이 다시 생김. 버려진 갱신은 다음 일기 변경이나 자정 배치가 다시 만든다 |

### 2-2. 비동기로 바꾸며 생기는 늦은 결과 덮어쓰기 방지

비동기가 되면 A(일기 1개일 때 시작)와 B(일기 2개일 때 시작)가 동시에 돌 수 있고, 느린 A가 나중에 끝나 B를 덮을 수 있다.

- AI에 넘긴 입력 전체(`HomeSummaryInput`: 이름·사주 프로필·오늘 일기 5개)를 기억해 둔다.
- 저장할 때 회원 행을 잠그고(`FOR UPDATE`) 입력을 다시 읽어, **같을 때만 저장**한다. 다르면 버리고 `ai_result_discarded_total`을 올린다.
- 입력을 바꾼 쪽(일기 작성·수정·삭제·소각, 프로필 수정)이 새 갱신을 요청하므로 최신 결과는 결국 저장된다. 일기 삭제는 갱신 요청이 없어 이번에 추가했다.
- 버전 열 대신 입력 비교를 고른 이유: 홈 요약 입력은 여러 테이블(회원·사주 프로필·일기)에서 오므로 한 행의 버전으로 표현할 수 없다.

### 2-3. AI 업무 지표

데모 분석 때는 실행기 스레드 수만 있어 "홈 요약이 몇 건, 몇 초, 몇 번 대체값으로 끝났는지"를 로그 시각을 손으로 맞춰 추정했다.

- `ai_request_seconds{task,result}`: 호출 한 번(재시도 포함) 시간, 히스토그램. result는 `success` 또는 실패 코드
- `ai_fallback_total{task}`: AI 실패로 규칙 기반 결과를 쓴 횟수(홈 요약)
- `ai_result_discarded_total{task}`: 입력이 바뀌어 버린 결과 수

### 2-4. 회원 탈퇴 FK 오류 (7월 수정 뒤에도 남아 있던 원인)

7월 커밋 `d53b17a`가 분석을 먼저 지우도록 고쳤지만 데모에서도 같은 오류가 났다. 실제 MySQL 테스트로 재현했다.

- `diaryAnalysisRepository.deleteByDiaryIn(...)`은 **파생 delete**라 엔티티를 지우기 예약만 하고 flush 때 실행한다.
- 바로 뒤 `diaryRepository.deleteAllInBatch(...)`는 **즉시 실행되는 bulk delete**다.
- 그래서 DB에는 일기 삭제가 먼저 도착했고 FK에 막혔다. 코드 순서와 DB 실행 순서가 달랐다.
- 조치: 분석 삭제도 즉시 실행되는 bulk delete(`deleteAllByDiaryInImmediately`)로 바꿈.
- 추가: 탈퇴 시작 때 회원 행을 잠근다. 비동기 홈 요약 저장도 회원 행을 먼저 잠그므로, 탈퇴 도중 요약이 새로 들어와 members 삭제가 막히는 일을 막는다.
  - 잠금은 엔티티를 올리지 않는 native `SELECT ... FOR UPDATE`(`lockRowByPhoneNumber`)로 한다. 처음에 엔티티 잠금(`findByPhoneNumberForUpdate`)을 썼더니 함께 조회된 일기가 삭제 예정인 그 Member를 참조해 flush 때 `TransientPropertyValueException`이 났다(전체 테스트에서 발견).

## 3. 검증

- `MemberWithdrawalIntegrationTest`(MySQL 8.4): 수정 전 데모와 같은 FK 오류로 실패, 수정 후 통과.
- `HomeSummaryAsyncRefreshIntegrationTest`(MySQL 8.4):
  - AI가 막혀 있어도 커밋한 호출자는 돌아온다
  - 낡은 입력의 결과는 저장되지 않고 버림 지표가 1 오른다
  - 요약이 없을 때 첫 조회가 AI를 기다리지 않는다
- `OpenAiResponsesClientTest`: 성공·실패별 `ai.request` 기록.
- 기존 `HomeIntegrationTest`는 동기 갱신을 전제로 했으므로 비동기 실행기가 빌 때까지 기다린 뒤 확인하도록 바꿨다.
- 전체 테스트(2026-12-28): 222개 중 221개 통과. 실패 1개 `WeeklyReportServiceIntegrationTest.keepsReportIdAndIncrementsSequenceWhenRegeneratedForSameWeek`는 이번 변경 전부터 있던 날짜 의존 실패("A future diary cannot be created")다.
- 재측정(같은 부하에서 p95)은 아직 하지 않았다 `[미측정]`.

## 4. 남은 일

- 사주 분석이 `scheduling-1` 스레드에서 재시도로 56초 이상 걸린 사례(데모 로그)
- traceId 연동, 운영 EC2 디스크 사용률 99.2% 경보
- 첫 화면 규칙 기반 문구가 기획상 괜찮은지 팀 확인

package com.maumbujeok.backend.domain.diary.application;

import com.maumbujeok.backend.domain.diary.repository.DiaryAnalysisRepository;
import com.maumbujeok.backend.domain.diary.repository.PendingAnalysisProjection;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 일기 분석 요청은 커밋 뒤 비동기 실행기로 넘어간다. 실행기 대기열이 차거나 배포·재시작으로
 * 대기 중이던 작업이 사라지면 분석은 PENDING 으로 남고, 다시 집어 갈 곳이 없었다.
 *
 * <p>오래된 PENDING 을 주기적으로 다시 넘긴다. 원래 작업이 늦게라도 실행되면 둘 중 하나만
 * {@link DiaryAnalysisStateService#begin} 에서 PENDING → PROCESSING 으로 바꾸고 나머지는 건너뛴다
 * (행 잠금 + 상태·순번 확인). 그래서 중복 AI 호출은 생기지 않는다.
 *
 * <p>PROCESSING 으로 멈춘 행(AI 호출 중 서버 중단)은 여기서 다루지 않는다. 그건 원래 호출과
 * 다시 시작한 호출이 겹칠 수 있어 만료 시각(리스)이 필요하다.
 */
@Component
@Slf4j
public class DiaryAnalysisRecoveryScheduler {
    private static final int BATCH = 50;

    private final DiaryAnalysisRepository repository;
    private final DiaryAnalysisOrchestrator orchestrator;
    private final Executor executor;
    private final Clock serviceClock;
    private final Duration staleAfter;

    public DiaryAnalysisRecoveryScheduler(
            DiaryAnalysisRepository repository,
            DiaryAnalysisOrchestrator orchestrator,
            @Qualifier("diaryAnalysisExecutor") Executor executor,
            Clock serviceClock,
            @Value("${ai.analysis.pending-stale-after:PT5M}") Duration staleAfter
    ) {
        this.repository = repository;
        this.orchestrator = orchestrator;
        this.executor = executor;
        this.serviceClock = serviceClock;
        this.staleAfter = staleAfter;
    }

    @Scheduled(fixedDelayString = "${ai.analysis.pending-recovery-delay:PT1M}")
    public void requeueStalePending() {
        // updatedAt 은 JPA Auditing 이 JVM 기본 시간대로 채운다. 같은 기준으로 비교한다.
        LocalDateTime cutoff = LocalDateTime.now(serviceClock.withZone(java.time.ZoneId.systemDefault()))
                .minus(staleAfter);
        List<PendingAnalysisProjection> stale = repository.findStalePending(cutoff, PageRequest.of(0, BATCH));
        int requeued = 0;
        for (PendingAnalysisProjection p : stale) {
            try {
                executor.execute(() -> orchestrator.analyze(p.getId(), p.getInputRevision()));
                requeued++;
            } catch (RejectedExecutionException full) { // Spring TaskRejectedException 포함
                // 대기열이 찼다. 남은 것은 다음 주기에 다시 본다.
                break;
            }
        }
        if (!stale.isEmpty()) {
            log.warn("Requeued stale pending diary analyses found={} requeued={}", stale.size(), requeued);
        }
    }
}

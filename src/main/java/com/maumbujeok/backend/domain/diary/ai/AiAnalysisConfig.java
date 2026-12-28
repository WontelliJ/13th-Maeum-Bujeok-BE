package com.maumbujeok.backend.domain.diary.ai;

import java.util.concurrent.Executor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
@EnableConfigurationProperties(AiAnalysisProperties.class)
@lombok.extern.slf4j.Slf4j
public class AiAnalysisConfig {

    @Bean(name = "diaryAnalysisExecutor")
    public Executor diaryAnalysisExecutor() {
        return executor("diary-analysis-", 2, 20);
    }

    @Bean(name = "weeklyReportExecutor")
    public Executor weeklyReportExecutor() {
        return executor("weekly-report-", 2, 20);
    }

    @Bean(name = "sajuAnalysisExecutor")
    public Executor sajuAnalysisExecutor() {
        return executor("saju-analysis-", 2, 20);
    }

    /**
     * 홈 요약 갱신 전용. 예전에는 요청 스레드에서 동기로 돌았다.
     * 큐가 차면 버린다: 다음 일기 저장이나 자정 배치가 다시 만들고, 호출자 스레드로 되돌리면 지연이 다시 생긴다.
     */
    @Bean(name = "homeSummaryExecutor")
    public Executor homeSummaryExecutor() {
        ThreadPoolTaskExecutor executor = executor("home-summary-", 2, 50);
        executor.setRejectedExecutionHandler((task, pool) ->
                log.warn("Home summary refresh dropped: executor queue is full (queue={})", pool.getQueue().size()));
        return executor;
    }

    private ThreadPoolTaskExecutor executor(String prefix, int poolSize, int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix(prefix);
        executor.setCorePoolSize(poolSize);
        executor.setMaxPoolSize(poolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }
}

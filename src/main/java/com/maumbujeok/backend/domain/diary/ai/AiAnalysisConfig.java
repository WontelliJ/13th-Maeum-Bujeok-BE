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
public class AiAnalysisConfig {

    // 반환 타입을 실제 타입으로 둔다. Executor 로 선언하면 TaskExecutor 를 이름으로 주입받는 곳
    // (SajuAnalysisEventListener)이 빈 생성 순서에 따라 다른 실행기(taskScheduler)를 받거나 실패한다.
    @Bean(name = "diaryAnalysisExecutor")
    public ThreadPoolTaskExecutor diaryAnalysisExecutor() {
        return executor("diary-analysis-", 2, 20);
    }

    @Bean(name = "weeklyReportExecutor")
    public ThreadPoolTaskExecutor weeklyReportExecutor() {
        return executor("weekly-report-", 2, 20);
    }

    @Bean(name = "sajuAnalysisExecutor")
    public ThreadPoolTaskExecutor sajuAnalysisExecutor() {
        return executor("saju-analysis-", 2, 20);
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

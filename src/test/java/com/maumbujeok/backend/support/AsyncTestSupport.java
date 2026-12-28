package com.maumbujeok.backend.support;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/**
 * 홈 요약 갱신은 커밋 후 전용 실행기에서 비동기로 돈다.
 * 결과를 확인하거나 데이터를 지우기 전에 실행기가 빌 때까지 기다린다.
 */
public final class AsyncTestSupport {

    private AsyncTestSupport() {
    }

    public static void awaitIdle(Executor executor) {
        if (!(executor instanceof ThreadPoolTaskExecutor pool)) {
            return;
        }
        long deadline = System.nanoTime() + 10_000_000_000L;
        int idleChecks = 0;
        while (System.nanoTime() < deadline) {
            boolean idle = pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty();
            idleChecks = idle ? idleChecks + 1 : 0;
            if (idleChecks >= 3) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("homeSummaryExecutor did not become idle within 10s");
    }
}

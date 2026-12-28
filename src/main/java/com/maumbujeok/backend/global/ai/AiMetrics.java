package com.maumbujeok.backend.global.ai;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 업무 단위 AI 지표. 데모데이 분석 때는 실행기 스레드 수만 있어서
 * "홈 요약이 몇 건, 몇 초, 몇 번 대체값으로 끝났는지"를 로그 시각을 손으로 맞춰 추정해야 했다.
 *
 * <ul>
 *   <li>{@code ai_request_seconds{task,result}}: 호출 한 번(재시도 포함)의 시간. result=success 또는 실패 코드</li>
 *   <li>{@code ai_fallback_total{task}}: AI 실패로 규칙 기반 결과를 쓴 횟수</li>
 *   <li>{@code ai_result_discarded_total{task}}: 기다리는 동안 입력이 바뀌어 버린 결과 수</li>
 * </ul>
 */
@Component
public class AiMetrics {

    private final MeterRegistry registry;

    public AiMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordRequest(String task, String result, long elapsedNanos) {
        Timer.builder("ai.request")
                .description("External AI call duration including retries")
                .tags("task", task, "result", result)
                .publishPercentileHistogram()
                .register(registry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void recordFallback(String task) {
        Counter.builder("ai.fallback")
                .description("AI failures answered with the rule-based composer")
                .tag("task", task)
                .register(registry)
                .increment();
    }

    public void recordDiscardedResult(String task) {
        Counter.builder("ai.result.discarded")
                .description("AI results dropped because their input changed before saving")
                .tag("task", task)
                .register(registry)
                .increment();
    }
}

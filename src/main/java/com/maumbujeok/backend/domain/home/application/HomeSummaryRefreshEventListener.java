package com.maumbujeok.backend.domain.home.application;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
@Slf4j
public class HomeSummaryRefreshEventListener {

    private final HomeSummaryService homeSummaryService;

    /**
     * AFTER_COMMIT은 "커밋 뒤에"라는 뜻이지 "다른 스레드에서"라는 뜻이 아니다.
     * 예전에는 일기 저장 요청 스레드가 이 안에서 OpenAI 응답(7~10초)을 기다렸다.
     * 이제 전용 실행기로 넘겨 요청 응답과 분리한다.
     * fallbackExecution: 트랜잭션 밖(홈 조회의 최초 생성)에서 발행해도 실행한다.
     */
    @Async("homeSummaryExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handle(HomeSummaryRefreshRequestedEvent event) {
        String member = maskPhoneNumber(event.memberPhoneNumber());
        log.info("Handling async home summary refresh for member={}", member);
        try {
            boolean saved = homeSummaryService.refreshForToday(event.memberPhoneNumber()).isPresent();
            log.info("Home summary refresh finished for member={} saved={}", member, saved);
        } catch (Exception e) {
            log.error("Failed to refresh home summary for member={}. Error: {}", member, e.getMessage(), e);
        }
    }

    private String maskPhoneNumber(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.length() < 4) {
            return "****";
        }
        return phoneNumber.substring(phoneNumber.length() - 4);
    }
}

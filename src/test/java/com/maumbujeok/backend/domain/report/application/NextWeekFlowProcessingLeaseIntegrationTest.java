package com.maumbujeok.backend.domain.report.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import com.maumbujeok.backend.domain.report.ai.WeeklyReportAiResult;
import com.maumbujeok.backend.domain.report.domain.EmotionReport;
import com.maumbujeok.backend.domain.report.domain.EmotionReportType;
import com.maumbujeok.backend.domain.report.domain.NextWeekFlow;
import com.maumbujeok.backend.domain.report.domain.NextWeekFlowGenerationStatus;
import com.maumbujeok.backend.domain.report.dto.NextWeekFlowQueryResponse;
import com.maumbujeok.backend.domain.report.repository.EmotionReportRepository;
import com.maumbujeok.backend.domain.report.repository.NextWeekFlowRepository;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 비동기 생성 도중 서버가 멈춰 PROCESSING으로 남은 다음 주 흐름을 실제 MySQL에서 재현한다.
 * 이벤트를 발행하지 않고 PROCESSING 행의 생성 시각만 과거로 돌려 "작업이 끝나지 않은 상태"를 만든다.
 */
@Tag("integration")
@SpringBootTest(properties = "ai.provider=fake")
@ActiveProfiles("integration")
@Testcontainers
class NextWeekFlowProcessingLeaseIntegrationTest {
    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"));

    private static final String PHONE = "01000000088";
    private static final LocalDate WEEK_START = LocalDate.of(2026, 7, 13);

    @Autowired MemberRepository memberRepository;
    @Autowired EmotionReportRepository emotionReportRepository;
    @Autowired NextWeekFlowRepository nextWeekFlowRepository;
    @Autowired NextWeekFlowService nextWeekFlowService;
    @Autowired NextWeekFlowGenerationStateService stateService;
    @Autowired JdbcTemplate jdbc;

    private EmotionReport report;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM next_week_flows");
        jdbc.update("DELETE FROM emotion_reports");
        Member member = memberRepository.findByPhoneNumber(PHONE).orElseGet(() -> memberRepository.save(
                Member.builder()
                        .name("lease")
                        .phoneNumber(PHONE)
                        .passwordHash("encoded")
                        .role(Member.Role.ROLE_USER)
                        .build()));
        EmotionReport weekly = new EmotionReport(
                member, EmotionReportType.WEEKLY, WEEK_START, WEEK_START.plusDays(6), "weekly-report-summary-v1");
        weekly.markProcessing();
        weekly.complete(new WeeklyReportAiResult("완료된 주간 요약", "fake"), 1);
        report = emotionReportRepository.saveAndFlush(weekly);
        // 흐름이 이 보고서 generation 이후에 만들어졌다는 조건을 유지하려고 보고서를 더 과거로 둔다
        jdbc.update("UPDATE emotion_reports SET generated_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(1), report.getId());
    }

    private Long processingFlowCreated(Duration ago) {
        NextWeekFlow flow = nextWeekFlowRepository.saveAndFlush(NextWeekFlow.builder()
                .member(report.getMember())
                .emotionReport(report)
                .weekStart(WEEK_START)
                .periodStart(WEEK_START.plusDays(7))
                .periodEnd(WEEK_START.plusDays(13))
                .generationStatus(NextWeekFlowGenerationStatus.PROCESSING)
                .build());
        jdbc.update("UPDATE next_week_flows SET created_at = ?, updated_at = ? WHERE id = ?",
                LocalDateTime.now().minus(ago), LocalDateTime.now().minus(ago), flow.getId());
        return flow.getId();
    }

    @Test
    void processingFlowPastLeaseIsReplacedOnNextRead() {
        Long stuckId = processingFlowCreated(NextWeekFlowService.PROCESSING_LEASE.plusMinutes(5));

        NextWeekFlowQueryResponse response = nextWeekFlowService
                .getOrGenerateFlowForWeeklyReport(PHONE, report);

        assertThat(response.flowId()).isNotEqualTo(stuckId);
        assertThat(nextWeekFlowRepository.findById(stuckId)).isEmpty();
        assertThat(nextWeekFlowRepository.countByMemberPhoneNumberAndWeekStart(PHONE, WEEK_START)).isEqualTo(1L);
    }

    @Test
    void processingFlowWithinLeaseIsLeftToTheRunningCall() {
        Long runningId = processingFlowCreated(Duration.ofMinutes(1));

        NextWeekFlowQueryResponse response = nextWeekFlowService
                .getOrGenerateFlowForWeeklyReport(PHONE, report);

        assertThat(response.flowId()).isEqualTo(runningId);
        assertThat(response.generationStatus()).isEqualTo(NextWeekFlowGenerationStatus.PROCESSING);
    }

    @Test
    void lateResultOfTheReplacedCallIsNotSaved() {
        Long stuckId = processingFlowCreated(NextWeekFlowService.PROCESSING_LEASE.plusMinutes(5));
        int sequence = report.getGenerationSequence();
        NextWeekFlowQueryResponse replaced = nextWeekFlowService.getOrGenerateFlowForWeeklyReport(PHONE, report);

        boolean saved = stateService.completeIfCurrent(stuckId, report.getId(), sequence, "늦은 제목", "늦은 조언");

        assertThat(saved).isFalse();
        NextWeekFlow current = nextWeekFlowRepository.findById(replaced.flowId()).orElseThrow();
        assertThat(current.getAdviceText()).isNotEqualTo("늦은 조언");
    }

    @Test
    void concurrentReadsReplaceAnExpiredFlowOnce() throws Exception {
        Long stuckId = processingFlowCreated(NextWeekFlowService.PROCESSING_LEASE.plusMinutes(5));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            CompletableFuture<NextWeekFlowQueryResponse> first = CompletableFuture.supplyAsync(
                    () -> readAfterBarrier(ready, start), executor);
            CompletableFuture<NextWeekFlowQueryResponse> second = CompletableFuture.supplyAsync(
                    () -> readAfterBarrier(ready, start), executor);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            Long firstId = first.get(15, TimeUnit.SECONDS).flowId();
            Long secondId = second.get(15, TimeUnit.SECONDS).flowId();

            assertThat(firstId).isEqualTo(secondId).isNotEqualTo(stuckId);
            assertThat(nextWeekFlowRepository.countByMemberPhoneNumberAndWeekStart(PHONE, WEEK_START))
                    .isEqualTo(1L);
        } finally {
            executor.shutdownNow();
        }
    }

    private NextWeekFlowQueryResponse readAfterBarrier(CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("barrier timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return nextWeekFlowService.getOrGenerateFlowForWeeklyReport(PHONE, report);
    }
}

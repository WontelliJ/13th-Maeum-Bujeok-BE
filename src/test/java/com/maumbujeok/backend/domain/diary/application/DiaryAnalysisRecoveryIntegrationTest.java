package com.maumbujeok.backend.domain.diary.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.maumbujeok.backend.domain.diary.domain.Diary;
import com.maumbujeok.backend.domain.diary.domain.DiaryAnalysis;
import com.maumbujeok.backend.domain.diary.domain.DiaryAnalysisStatus;
import com.maumbujeok.backend.domain.diary.domain.DiaryEmotion;
import com.maumbujeok.backend.domain.diary.repository.DiaryAnalysisRepository;
import com.maumbujeok.backend.domain.diary.repository.DiaryRepository;
import com.maumbujeok.backend.domain.diary.repository.PendingAnalysisProjection;
import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 커밋 뒤 분석 작업이 사라진 경우(대기열 초과·재시작)를 실제 MySQL에서 재현한다.
 * 이벤트를 발행하지 않고 PENDING 행만 만들어 "작업이 유실된 상태"를 만든다.
 */
@Tag("integration")
@SpringBootTest(properties = {
        // 테스트가 직접 부르므로 주기 실행은 사실상 끈다
        "ai.analysis.pending-recovery-delay=PT1H",
        "ai.analysis.pending-stale-after=PT5M"
})
@ActiveProfiles("integration")
@Testcontainers
class DiaryAnalysisRecoveryIntegrationTest {
    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"));

    @Autowired MemberRepository memberRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired DiaryAnalysisRepository analysisRepository;
    @Autowired DiaryAnalysisRecoveryScheduler scheduler;
    @Autowired DiaryAnalysisStateService stateService;
    @Autowired JdbcTemplate jdbc;

    private Member member;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM diary_analysis");
        member = memberRepository.findByPhoneNumber("01000000077").orElseGet(() -> memberRepository.save(
                Member.builder()
                        .name("recovery")
                        .phoneNumber("01000000077")
                        .passwordHash("encoded")
                        .role(Member.Role.ROLE_USER)
                        .build()));
    }

    private DiaryAnalysis pending(Duration age) {
        Diary diary = diaryRepository.save(new Diary(member, "오늘은 조금 불안했다", DiaryEmotion.ANXIOUS));
        DiaryAnalysis analysis = analysisRepository.saveAndFlush(new DiaryAnalysis(diary, "diary-v1", "policy-v1"));
        jdbc.update("UPDATE diary_analysis SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minus(age), analysis.getId());
        return analysis;
    }

    private DiaryAnalysisStatus status(Long id) {
        return DiaryAnalysisStatus.valueOf(
                jdbc.queryForObject("SELECT status FROM diary_analysis WHERE id = ?", String.class, id));
    }

    @Test
    void 오래된_PENDING만_찾고_최근_것과_처리_중인_것은_건드리지_않는다() {
        DiaryAnalysis stale = pending(Duration.ofMinutes(10));
        pending(Duration.ofMinutes(1));
        DiaryAnalysis processing = pending(Duration.ofMinutes(10));
        assertThat(stateService.begin(processing.getId(), processing.getInputRevision())).isTrue();
        jdbc.update("UPDATE diary_analysis SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(10), processing.getId());

        List<PendingAnalysisProjection> found = analysisRepository.findStalePending(
                LocalDateTime.now().minusMinutes(5), PageRequest.of(0, 50));

        assertThat(found).extracting(PendingAnalysisProjection::getId).containsExactly(stale.getId());
    }

    @Test
    void 유실된_분석을_다시_넘겨_끝까지_처리한다() throws Exception {
        DiaryAnalysis lost = pending(Duration.ofMinutes(10));

        scheduler.requeueStalePending();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (status(lost.getId()) == DiaryAnalysisStatus.PENDING
                || status(lost.getId()) == DiaryAnalysisStatus.PROCESSING) {
            assertThat(System.nanoTime()).as("20초 안에 끝나야 한다").isLessThan(deadline);
            Thread.sleep(100);
        }
        assertThat(status(lost.getId())).isIn(DiaryAnalysisStatus.COMPLETED, DiaryAnalysisStatus.FALLBACK_COMPLETED);
    }

    @Test
    void 원래_작업이_늦게_와서_재요청과_겹쳐도_처리는_한_번이다() throws Exception {
        DiaryAnalysis lost = pending(Duration.ofMinutes(10));
        AtomicInteger begun = new AtomicInteger();
        int callers = 8;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        for (int i = 0; i < callers; i++) {
            pool.submit(() -> {
                ready.countDown();
                go.await();
                if (stateService.begin(lost.getId(), lost.getInputRevision())) {
                    begun.incrementAndGet();
                }
                return null;
            });
        }
        ready.await();
        go.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(20, TimeUnit.SECONDS)).isTrue();

        assertThat(begun.get()).as("PENDING → PROCESSING 은 한 번만").isEqualTo(1);
    }
}

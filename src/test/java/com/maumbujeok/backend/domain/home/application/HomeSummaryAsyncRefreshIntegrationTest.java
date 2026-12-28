package com.maumbujeok.backend.domain.home.application;

import com.maumbujeok.backend.domain.diary.domain.Diary;
import com.maumbujeok.backend.domain.diary.domain.DiaryEmotion;
import com.maumbujeok.backend.domain.diary.repository.DiaryRepository;
import com.maumbujeok.backend.domain.home.ai.HomeSummaryAiProvider;
import com.maumbujeok.backend.domain.home.ai.HomeSummaryAiResponse;
import com.maumbujeok.backend.domain.home.domain.HomeSummary;
import com.maumbujeok.backend.domain.home.domain.PrimaryElement;
import com.maumbujeok.backend.domain.home.dto.HomeSummaryResponse;
import com.maumbujeok.backend.domain.home.repository.HomeSummaryRepository;
import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.domain.MemberSajuProfile;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import com.maumbujeok.backend.domain.member.repository.MemberSajuProfileRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.LocalDate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

/**
 * 데모데이(2026-08-21) 분석: 홈 요약 AI(7~10초)가 요청 스레드에서 동기로 돌아
 * 홈 조회 p95 15.6초, 일기 저장 p95 14.1초. 이 테스트는 그 경로가 요청과 분리됐는지,
 * 그리고 분리하면서 생기는 늦은 결과 덮어쓰기를 막는지 실제 MySQL에서 확인한다.
 */
@Tag("integration")
@SpringBootTest(properties = "ai.provider=fake")
@ActiveProfiles("integration")
@Testcontainers
class HomeSummaryAsyncRefreshIntegrationTest {

    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"));

    private static final HomeSummaryAiResponse OLD = new HomeSummaryAiResponse(PrimaryElement.WOOD, "old-luck", "old-energy");
    private static final HomeSummaryAiResponse NEW = new HomeSummaryAiResponse(PrimaryElement.FIRE, "new-luck", "new-energy");

    @MockitoBean HomeSummaryAiProvider aiProvider;

    @Autowired HomeSummaryService homeSummaryService;
    @Autowired HomeSummaryRepository homeSummaryRepository;
    @Autowired MemberRepository memberRepository;
    @Autowired MemberSajuProfileRepository sajuProfileRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired ApplicationEventPublisher eventPublisher;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired MeterRegistry meterRegistry;
    @Autowired Clock serviceClock;

    private final CountDownLatch releaseAi = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        releaseAi.countDown();
    }

    @Test
    void committedChangeDoesNotWaitForHomeSummaryAi() throws Exception {
        String phone = newMember("01000000081");
        given(aiProvider.generate(any(), any(), any(), any(), any(), any(), any())).willAnswer(invocation -> {
            releaseAi.await(30, TimeUnit.SECONDS);
            return NEW;
        });

        // AI는 releaseAi가 열릴 때까지(최대 30초) 막혀 있다. 그 전에 호출자가 돌아오면 요청 경로와 분리된 것이다.
        CompletableFuture<Void> caller = CompletableFuture.runAsync(() ->
                transactionTemplate.executeWithoutResult(status ->
                        eventPublisher.publishEvent(new HomeSummaryRefreshRequestedEvent(phone))));

        caller.get(5, TimeUnit.SECONDS);
        assertThat(currentLuck(phone)).isNull();
        releaseAi.countDown();
        assertThat(awaitLuck(phone, "new-luck")).isTrue();
    }

    @Test
    void lateResultBuiltFromOlderInputIsNotSaved() throws Exception {
        String phone = newMember("01000000082");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch firstCallStarted = new CountDownLatch(1);
        given(aiProvider.generate(any(), any(), any(), any(), any(), any(), any())).willAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstCallStarted.countDown();
                releaseAi.await(30, TimeUnit.SECONDS);
                return OLD;
            }
            return NEW;
        });
        double discardedBefore = discardedCount();

        // 1) 일기가 없을 때 시작한 갱신이 AI 응답을 기다린다
        CompletableFuture<Boolean> slowRefresh = CompletableFuture.supplyAsync(
                () -> homeSummaryService.refreshForToday(phone).isPresent());
        assertThat(firstCallStarted.await(5, TimeUnit.SECONDS)).isTrue();

        // 2) 그 사이 오늘 일기가 저장되고, 새 입력으로 만든 갱신이 먼저 끝난다
        Member member = memberRepository.findByPhoneNumber(phone).orElseThrow();
        diaryRepository.save(new Diary(member, "새로 쓴 일기", DiaryEmotion.ANXIOUS, LocalDate.now(serviceClock)));
        assertThat(homeSummaryService.refreshForToday(phone)).isPresent();

        // 3) 낡은 입력의 결과가 늦게 도착해도 저장되지 않는다
        releaseAi.countDown();
        assertThat(slowRefresh.get(10, TimeUnit.SECONDS)).isFalse();
        assertThat(currentLuck(phone)).isEqualTo("new-luck");
        assertThat(discardedCount() - discardedBefore).isEqualTo(1.0);
    }

    @Test
    void missingSummaryIsAnsweredWithoutWaitingForAi() throws Exception {
        String phone = newMember("01000000083");
        given(aiProvider.generate(any(), any(), any(), any(), any(), any(), any())).willAnswer(invocation -> {
            releaseAi.await(30, TimeUnit.SECONDS);
            return NEW;
        });

        CompletableFuture<HomeSummaryResponse> request =
                CompletableFuture.supplyAsync(() -> homeSummaryService.getTodaySummary(phone));

        HomeSummaryResponse first = request.get(5, TimeUnit.SECONDS);
        assertThat(first).isNotNull();
        assertThat(currentLuck(phone)).isNotEqualTo("new-luck");

        releaseAi.countDown();
        assertThat(awaitLuck(phone, "new-luck")).isTrue();
    }

    private String newMember(String phone) {
        Member member = memberRepository.save(Member.builder()
                .name("home")
                .phoneNumber(phone)
                .passwordHash("encoded")
                .role(Member.Role.ROLE_USER)
                .build());
        sajuProfileRepository.save(MemberSajuProfile.builder()
                .member(member)
                .gender(MemberSajuProfile.Gender.values()[0])
                .calendarType(MemberSajuProfile.CalendarType.values()[0])
                .build());
        return phone;
    }

    private String currentLuck(String phone) {
        return homeSummaryRepository.findByMemberPhoneNumberAndSummaryDate(phone, LocalDate.now(serviceClock))
                .map(HomeSummary::getTodayLuck)
                .orElse(null);
    }

    private boolean awaitLuck(String phone, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (expected.equals(currentLuck(phone))) return true;
            Thread.sleep(50);
        }
        return false;
    }

    private double discardedCount() {
        var counter = meterRegistry.find("ai.result.discarded").tag("task", HomeSummaryService.AI_TASK).counter();
        return counter == null ? 0 : counter.count();
    }
}

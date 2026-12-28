package com.maumbujeok.backend.domain.home.application;

import com.maumbujeok.backend.domain.diary.domain.Diary;
import com.maumbujeok.backend.domain.diary.repository.DiaryRepository;
import com.maumbujeok.backend.domain.home.ai.HomeSummaryAiProvider;
import com.maumbujeok.backend.domain.home.ai.HomeSummaryAiResponse;
import com.maumbujeok.backend.domain.home.ai.HomeSummaryComposer;
import com.maumbujeok.backend.domain.home.ai.TodayDiaryInput;
import com.maumbujeok.backend.domain.home.domain.HomeSummary;
import com.maumbujeok.backend.domain.home.dto.HomeSummaryResponse;
import com.maumbujeok.backend.domain.home.repository.HomeSummaryRepository;
import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.domain.MemberSajuProfile;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import com.maumbujeok.backend.domain.member.repository.MemberSajuProfileRepository;
import com.maumbujeok.backend.global.ai.AiMetrics;
import com.maumbujeok.backend.global.error.CustomException;
import com.maumbujeok.backend.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class HomeSummaryService {

    static final String AI_TASK = "home-summary";

    private final HomeSummaryRepository homeSummaryRepository;
    private final MemberRepository memberRepository;
    private final MemberSajuProfileRepository sajuProfileRepository;
    private final DiaryRepository diaryRepository;
    private final HomeSummaryAiProvider aiProvider;
    private final HomeSummaryComposer fallbackComposer;
    private final HomeSummaryWriteService homeSummaryWriteService;
    private final ApplicationEventPublisher eventPublisher;
    private final AiMetrics aiMetrics;
    private final Clock serviceClock;

    /**
     * 오늘 요약이 없으면 AI를 기다리지 않는다. 규칙 기반 요약을 바로 저장해 돌려주고,
     * AI 요약은 비동기 갱신으로 덮어쓴다. (데모데이에 이 경로의 p95가 15.6초까지 올랐다)
     */
    public HomeSummaryResponse getTodaySummary(String phoneNumber) {
        LocalDate today = LocalDate.now(serviceClock);
        return homeSummaryRepository.findByMemberPhoneNumberAndSummaryDate(phoneNumber, today)
                .map(HomeSummaryResponse::from)
                .orElseGet(() -> {
                    HomeSummaryInput input = loadInput(phoneNumber, today);
                    HomeSummary saved = homeSummaryWriteService.saveIfAbsent(phoneNumber, today, compose(input));
                    eventPublisher.publishEvent(new HomeSummaryRefreshRequestedEvent(phoneNumber));
                    return HomeSummaryResponse.from(saved);
                });
    }

    /**
     * AI로 오늘 요약을 다시 만든다. AI를 기다리는 동안 일기·프로필이 바뀌었으면
     * 이 결과는 낡은 입력으로 만든 것이므로 저장하지 않는다(바뀐 쪽이 새 갱신을 요청한다).
     *
     * @return 저장했으면 저장된 요약, 입력이 바뀌어 버렸으면 empty
     */
    public Optional<HomeSummary> refreshForToday(String phoneNumber) {
        LocalDate today = LocalDate.now(serviceClock);
        HomeSummaryInput input = loadInput(phoneNumber, today);

        HomeSummaryAiResponse aiResponse;
        try {
            aiResponse = aiProvider.generate(
                    input.memberName(), input.gender(), input.calendarType(), input.birthDate(),
                    input.birthTime(), input.summaryDate(), input.todayDiaries());
        } catch (Exception e) {
            log.warn("Home summary AI generation failed; using fallback composer. Error: {}", e.getMessage());
            aiMetrics.recordFallback(AI_TASK);
            aiResponse = compose(input);
        }

        Optional<HomeSummary> saved = homeSummaryWriteService.saveIfInputUnchanged(
                phoneNumber, today, aiResponse, input, () -> loadInput(phoneNumber, today));
        if (saved.isEmpty()) {
            aiMetrics.recordDiscardedResult(AI_TASK);
            log.info("Home summary result discarded because its input changed while AI was running");
        }
        return saved;
    }

    public Optional<HomeSummary> generateAndSaveForMember(Member member, LocalDate date) {
        return refreshForToday(member.getPhoneNumber());
    }

    HomeSummaryInput loadInput(String phoneNumber, LocalDate today) {
        Member member = memberRepository.findByPhoneNumber(phoneNumber)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        MemberSajuProfile sajuProfile = sajuProfileRepository.findByMember(member)
                .orElseThrow(() -> new CustomException(ErrorCode.MEMBER_SAJU_PROFILE_NOT_FOUND));

        String gender = sajuProfile.getGender() != null ? sajuProfile.getGender().name() : "NONE";
        String calendarType = sajuProfile.getCalendarType() != null ? sajuProfile.getCalendarType().name() : "SOLAR";
        String birthDate = member.getBirthDate() != null ? member.getBirthDate() : "19950101";
        String birthTime = sajuProfile.getBirthTime() != null ? sajuProfile.getBirthTime().toString() : null;

        List<Diary> activeDiaries = diaryRepository
                .findAllByMemberPhoneNumberAndRecordedDateAndBurnedAtIsNullOrderByIdDesc(phoneNumber, today);

        List<TodayDiaryInput> diaryInputs = activeDiaries.stream()
                .limit(5)
                .sorted(Comparator.comparing(Diary::getId))
                .map(d -> new TodayDiaryInput(
                        d.getSelectedEmotion() != null ? d.getSelectedEmotion().name() : "NONE",
                        truncate(d.getContent(), 200)
                ))
                .toList();

        return new HomeSummaryInput(member.getName(), gender, calendarType, birthDate, birthTime, today, diaryInputs);
    }

    private HomeSummaryAiResponse compose(HomeSummaryInput input) {
        return fallbackComposer.compose(
                input.memberName(), input.gender(), input.calendarType(), input.birthDate(),
                input.birthTime(), input.summaryDate(), input.todayDiaries());
    }

    private String truncate(String content, int maxLen) {
        if (content == null) return "";
        String trimmed = content.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}

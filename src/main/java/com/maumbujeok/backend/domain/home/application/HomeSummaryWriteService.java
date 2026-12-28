package com.maumbujeok.backend.domain.home.application;

import com.maumbujeok.backend.domain.home.ai.HomeSummaryAiResponse;
import com.maumbujeok.backend.domain.home.domain.HomeSummary;
import com.maumbujeok.backend.domain.home.repository.HomeSummaryRepository;
import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import com.maumbujeok.backend.global.error.CustomException;
import com.maumbujeok.backend.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.Optional;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Slf4j
public class HomeSummaryWriteService {

    private final HomeSummaryRepository homeSummaryRepository;
    private final MemberRepository memberRepository;

    /**
     * 회원 행을 잠근 뒤 입력을 다시 읽어, AI 호출을 시작할 때의 입력과 같을 때만 저장한다.
     * 같은 회원의 저장은 잠금으로 한 줄로 서므로, 비교와 저장 사이에 다른 갱신이 끼어들지 않는다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<HomeSummary> saveIfInputUnchanged(String phoneNumber, LocalDate date,
                                                      HomeSummaryAiResponse aiResponse,
                                                      HomeSummaryInput usedInput,
                                                      Supplier<HomeSummaryInput> currentInput) {
        Member member = lockMember(phoneNumber);
        if (!usedInput.equals(currentInput.get())) {
            return Optional.empty();
        }
        return Optional.of(upsert(member, phoneNumber, date, aiResponse));
    }

    /**
     * 요약이 없을 때 먼저 보여 줄 값을 저장한다. 그 사이 다른 요청이 이미 저장했으면 그 값을 그대로 쓴다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public HomeSummary saveIfAbsent(String phoneNumber, LocalDate date, HomeSummaryAiResponse response) {
        Member member = lockMember(phoneNumber);
        return homeSummaryRepository.findByMemberPhoneNumberAndSummaryDate(phoneNumber, date)
                .orElseGet(() -> upsert(member, phoneNumber, date, response));
    }

    private Member lockMember(String phoneNumber) {
        return memberRepository.findByPhoneNumberForUpdate(phoneNumber)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));
    }

    private HomeSummary upsert(Member member, String phoneNumber, LocalDate date, HomeSummaryAiResponse aiResponse) {
        HomeSummary homeSummary = homeSummaryRepository.findByMemberPhoneNumberAndSummaryDate(phoneNumber, date)
                .orElse(null);

        if (homeSummary != null) {
            homeSummary.update(
                    aiResponse.primaryElement(),
                    aiResponse.todayLuck(),
                    aiResponse.todayEnergy(),
                    "gpt-4o-mini",
                    "v1"
            );
            return homeSummary;
        }

        HomeSummary newSummary = HomeSummary.builder()
                .member(member)
                .summaryDate(date)
                .primaryElement(aiResponse.primaryElement())
                .todayLuck(aiResponse.todayLuck())
                .todayEnergy(aiResponse.todayEnergy())
                .modelName("gpt-4o-mini")
                .reportVersion("v1")
                .build();

        return homeSummaryRepository.saveAndFlush(newSummary);
    }
}

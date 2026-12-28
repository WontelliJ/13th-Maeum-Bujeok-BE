package com.maumbujeok.backend.domain.home.application;

import com.maumbujeok.backend.domain.home.ai.TodayDiaryInput;

import java.time.LocalDate;
import java.util.List;

/**
 * 홈 요약 한 번을 만들 때 AI에 넘기는 값 전부.
 * 저장 직전에 다시 읽은 값과 같을 때만 결과를 저장한다(record equals로 비교).
 */
record HomeSummaryInput(
        String memberName,
        String gender,
        String calendarType,
        String birthDate,
        String birthTime,
        LocalDate summaryDate,
        List<TodayDiaryInput> todayDiaries
) {
    HomeSummaryInput {
        todayDiaries = List.copyOf(todayDiaries);
    }
}

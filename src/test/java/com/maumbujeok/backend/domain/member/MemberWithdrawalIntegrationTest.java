package com.maumbujeok.backend.domain.member;

import com.maumbujeok.backend.domain.diary.domain.Diary;
import com.maumbujeok.backend.domain.diary.domain.DiaryAnalysis;
import com.maumbujeok.backend.domain.diary.domain.DiaryEmotion;
import com.maumbujeok.backend.domain.diary.repository.DiaryAnalysisRepository;
import com.maumbujeok.backend.domain.diary.repository.DiaryRepository;
import com.maumbujeok.backend.domain.member.controller.MemberController;
import com.maumbujeok.backend.domain.member.domain.Member;
import com.maumbujeok.backend.domain.member.repository.MemberRepository;
import com.maumbujeok.backend.global.security.CustomUserDetails;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 데모데이(2026-08-21) 5xx의 대부분이 회원 탈퇴의 diary_analysis → diaries FK 오류였다.
 * 실제 MySQL에서 분석 결과가 붙은 일기를 가진 회원이 탈퇴할 수 있는지 확인한다.
 */
@Tag("integration")
@SpringBootTest(properties = "ai.provider=fake")
@ActiveProfiles("integration")
@Testcontainers
class MemberWithdrawalIntegrationTest {

    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"));

    @Autowired MemberController memberController;
    @Autowired MemberRepository memberRepository;
    @Autowired DiaryRepository diaryRepository;
    @Autowired DiaryAnalysisRepository diaryAnalysisRepository;

    @Test
    void memberWithAnalyzedDiariesCanWithdraw() {
        Member member = memberRepository.save(Member.builder()
                .name("withdraw")
                .phoneNumber("01000000077")
                .passwordHash("encoded")
                .role(Member.Role.ROLE_USER)
                .build());
        Diary first = diaryRepository.save(new Diary(member, "첫 번째 일기", DiaryEmotion.ANXIOUS));
        Diary second = diaryRepository.save(new Diary(member, "두 번째 일기", DiaryEmotion.ANXIOUS));
        diaryAnalysisRepository.saveAndFlush(new DiaryAnalysis(first, "diary-v1", "policy-v1"));
        diaryAnalysisRepository.saveAndFlush(new DiaryAnalysis(second, "diary-v1", "policy-v1"));

        memberController.withdrawMember(new CustomUserDetails(member));

        assertThat(memberRepository.findByPhoneNumber("01000000077")).isEmpty();
        assertThat(diaryRepository.findAllByMemberPhoneNumberOrderByRecordedDateDescCreatedAtDescIdDesc("01000000077")).isEmpty();
        assertThat(diaryAnalysisRepository.count()).isZero();
    }
}

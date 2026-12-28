package com.maumbujeok.backend.domain.member.repository;

import com.maumbujeok.backend.domain.member.domain.Member;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface MemberRepository extends JpaRepository<Member, String> {
    Optional<Member> findByPhoneNumber(String phoneNumber);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Member m where m.phoneNumber = :phoneNumber")
    Optional<Member> findByPhoneNumberForUpdate(@Param("phoneNumber") String phoneNumber);

    /**
     * 회원 행만 잠그고 Member 엔티티는 영속성 컨텍스트에 올리지 않는다.
     * 같은 트랜잭션에서 회원을 지우는 탈퇴 흐름용이다. 엔티티를 올리면 함께 조회된 일기가
     * 삭제 예정인 그 회원을 참조하게 되어 flush 때 TransientPropertyValueException이 난다.
     */
    @Query(value = "select phone_number from members where phone_number = :phoneNumber for update",
            nativeQuery = true)
    Optional<String> lockRowByPhoneNumber(@Param("phoneNumber") String phoneNumber);

    Optional<Member> findByProviderAndProviderId(Member.Provider provider, String providerId);
    Page<Member> findAllByOnboardingCompletedAtIsNotNull(Pageable pageable);
}

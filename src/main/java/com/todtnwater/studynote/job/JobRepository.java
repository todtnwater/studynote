package com.todtnwater.studynote.job;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface JobRepository extends JpaRepository<Job, Long> {

    /**
     * 다음에 줄 작업 하나.
     * 실패 후 다시 대기 중인 작업(attempts >= 1)은 바로 주지 않고 attempts² 분이 지난 뒤에 준다 (1분, 4분, 9분 …).
     * GPU 메모리 부족처럼 잠깐 기다리면 풀리는 실패가 몇 초 만에 재시도 한도를 다 써버리지 않게 하려는 것이다.
     */
    @Query(value = "SELECT * FROM job "
            + "WHERE (status = 'PENDING' AND (attempts = 0 "
            + "        OR updated_at <= DATE_SUB(:now, INTERVAL (attempts * attempts) MINUTE))) "
            + "   OR (status = 'RUNNING' AND locked_at < :leaseCutoff) "
            + "ORDER BY priority DESC, created_at ASC, id ASC "
            + "LIMIT 1 "
            + "FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<Job> findNextClaimable(@Param("leaseCutoff") LocalDateTime leaseCutoff, @Param("now") LocalDateTime now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    Optional<Job> findByIdForUpdate(@Param("id") Long id);

    @Modifying(flushAutomatically = true)
    @Query("delete from Job j where j.type = :type and j.refId in :refIds")
    int deleteByTypeAndRefIds(@Param("type") String type, @Param("refIds") Collection<Long> refIds);

    @Modifying(flushAutomatically = true)
    @Query("delete from Job j where j.type = :type and j.refId = :refId")
    int deleteByTypeAndRefId(@Param("type") String type, @Param("refId") Long refId);
}

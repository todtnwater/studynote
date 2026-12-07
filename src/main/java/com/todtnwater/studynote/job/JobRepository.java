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

    @Query(value = "SELECT * FROM job "
            + "WHERE status = 'PENDING' "
            + "   OR (status = 'RUNNING' AND locked_at < :leaseCutoff) "
            + "ORDER BY priority DESC, created_at ASC, id ASC "
            + "LIMIT 1 "
            + "FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<Job> findNextClaimable(@Param("leaseCutoff") LocalDateTime leaseCutoff);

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

package com.todtnwater.studynote.recording;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface RecordingRepository extends JpaRepository<Recording, Long> {

    Optional<Recording> findByIdAndUserId(Long id, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Recording r where r.id = :id")
    Optional<Recording> findByIdForUpdate(@Param("id") Long id);

    List<Recording> findByUserIdOrderByStartedAtDescIdDesc(Long userId);

    List<Recording> findByUserIdAndStatusOrderByStartedAtDescIdDesc(Long userId, String status);

    List<Recording> findByUserIdAndPageIdOrderByStartedAtDescIdDesc(Long userId, Long pageId);

    @Query("select r.id from Recording r where r.status = :status")
    List<Long> findIdsByStatus(@Param("status") String status);

    @Query(value = "SELECT COUNT(*) FROM page WHERE id = :pageId AND user_id = :userId", nativeQuery = true)
    long countOwnedPage(@Param("pageId") Long pageId, @Param("userId") Long userId);
}

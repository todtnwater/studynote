package com.todtnwater.studynote.share;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageShareRepository extends JpaRepository<PageShare, Long> {

    Optional<PageShare> findByPageIdAndUserId(Long pageId, Long userId);

    Optional<PageShare> findByToken(String token);

    @Modifying
    @Query(value = "DELETE FROM page_share WHERE user_id = :userId AND page_id IN (:ids)", nativeQuery = true)
    int deleteByUserIdAndPageIds(@Param("userId") Long userId, @Param("ids") Collection<Long> ids);

    // 공개 화면용 녹음 요약: 받아쓰기 전문(transcript)은 읽지 않는다
    @Query("select new com.todtnwater.studynote.share.SharedRecording(r.id, r.title, r.startedAt, r.summary) "
            + "from Recording r "
            + "where r.userId = :userId and r.pageId = :pageId and r.status = 'DONE' and r.summary is not null "
            + "order by r.startedAt desc, r.id desc")
    List<SharedRecording> findSharedRecordings(@Param("userId") Long userId, @Param("pageId") Long pageId);
}

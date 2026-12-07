package com.todtnwater.studynote.page;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageRepository extends JpaRepository<Page, Long> {

    List<Page> findByUserIdOrderBySortOrderAscIdAsc(Long userId);

    Optional<Page> findByIdAndUserId(Long id, Long userId);

    // 낙관적 잠금: 클라이언트가 읽은 version과 같을 때만 저장하고 version + 1. 바뀐 행 수(0이면 충돌)를 돌려준다
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Page p set p.title = :title, p.content = :content, p.updatedAt = :now, p.version = p.version + 1 "
            + "where p.id = :id and p.version = :version")
    int updateIfVersion(@Param("id") Long id, @Param("title") String title, @Param("content") String content,
                        @Param("now") LocalDateTime now, @Param("version") int version);

    // version을 보내지 않은 예전 화면(배포 직전에 열어 둔 탭)용
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Page p set p.title = :title, p.content = :content, p.updatedAt = :now, p.version = p.version + 1 "
            + "where p.id = :id")
    int updateUnchecked(@Param("id") Long id, @Param("title") String title, @Param("content") String content,
                        @Param("now") LocalDateTime now);

    @Modifying
    @Query(value = "UPDATE recording SET page_id = NULL WHERE user_id = :userId AND page_id IN (:ids)", nativeQuery = true)
    int detachRecordings(@Param("userId") Long userId, @Param("ids") Collection<Long> ids);
}

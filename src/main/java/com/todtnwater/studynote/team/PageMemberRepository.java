package com.todtnwater.studynote.team;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageMemberRepository extends JpaRepository<PageMember, Long> {

    List<PageMember> findByUserIdAndStatus(Long userId, String status);

    List<PageMember> findByUserIdOrderByCreatedAtAsc(Long userId);

    Optional<PageMember> findByPageIdAndUserId(Long pageId, Long userId);

    List<PageMember> findByPageIdOrderByCreatedAtAscIdAsc(Long pageId);

    long countByUserIdAndStatus(Long userId, String status);

    // 내 페이지들에 걸린 팀원 행 (요청 포함)
    @Query("select m from PageMember m, Page p where p.id = m.pageId and p.userId = :ownerId "
            + "order by m.createdAt asc, m.id asc")
    List<PageMember> findForOwner(@Param("ownerId") Long ownerId);

    @Modifying
    @Query(value = "DELETE FROM page_member WHERE page_id IN (:ids)", nativeQuery = true)
    int deleteByPageIds(@Param("ids") Collection<Long> ids);
}

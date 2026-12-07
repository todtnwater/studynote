package com.todtnwater.studynote.team;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PageInviteRepository extends JpaRepository<PageInvite, Long> {

    Optional<PageInvite> findByPageId(Long pageId);

    Optional<PageInvite> findByToken(String token);

    List<PageInvite> findByOwnerId(Long ownerId);

    @Modifying
    @Query(value = "DELETE FROM page_invite WHERE page_id IN (:ids)", nativeQuery = true)
    int deleteByPageIds(@Param("ids") Collection<Long> ids);
}

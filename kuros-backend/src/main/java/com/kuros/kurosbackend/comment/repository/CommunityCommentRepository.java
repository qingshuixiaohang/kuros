package com.kuros.kurosbackend.comment.repository;

import com.kuros.kurosbackend.comment.domain.CommunityComment;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;

public interface CommunityCommentRepository extends JpaRepository<CommunityComment, String> {

    Page<CommunityComment> findByPostId(String postId, Pageable pageable);

    Page<CommunityComment> findByAuthorId(String authorId, Pageable pageable);

    @Modifying
    @Query("""
            update CommunityComment c set c.status = DELETED, c.updatedAt = :now
            where c.id = :commentId and c.status = NORMAL
            """)
    int markDeleted(String commentId, LocalDateTime now);
}

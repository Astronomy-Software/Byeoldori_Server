package com.project.byeoldori.community.comment.domain

import com.project.byeoldori.community.like.domain.CommentLike
import com.project.byeoldori.community.post.domain.CommunityPost
import com.project.byeoldori.user.entity.User
import jakarta.persistence.*
import java.time.LocalDateTime
import org.hibernate.annotations.DynamicUpdate
import org.hibernate.annotations.OnDelete
import org.hibernate.annotations.OnDeleteAction

// 바뀐 컬럼만 UPDATE 한다 — 댓글 수정·삭제가 옛 좋아요 수로 덮어쓰지 않도록
@DynamicUpdate
@Entity
// 댓글 목록(where post_id = ? order by created_at, id)용 인덱스. V10 마이그레이션과 이름·컬럼을 맞춘다
@Table(name = "comment", indexes = [Index(name = "idx_comment_post_created", columnList = "post_id,created_at")])
class Comment(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "post_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    var post: CommunityPost,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "author_id", nullable = false)
    var author: User,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parent_id")
    var parent: Comment? = null,

    // 예전엔 기본 255 라 긴 댓글이 500 을 냈다. 운영 컬럼은 기동 시 1회 ALTER(LegacyEducationMigration)로 늘린다.
    @Column(nullable = false, length = 1000)
    var content: String,

    @Column(nullable = false)
    var likeCount: Long = 0,

    @Column(nullable = false)
    var depth: Int = 0, // 0=댓글, 1=대댓글

    @Column(nullable = false)
    var deleted: Boolean = false,

    @Column(name = "created_at", updatable = false)
    val createdAt: LocalDateTime = LocalDateTime.now(),

    @OneToMany(mappedBy = "comment", cascade = [CascadeType.ALL], orphanRemoval = true)
    val likes: MutableList<CommentLike> = mutableListOf()
)
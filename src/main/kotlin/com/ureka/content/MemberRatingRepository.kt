package com.ureka.content

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class StoredRating(val contentId: UUID, val halfSteps: Int, val reviewText: String?, val createdAt: Instant, val updatedAt: Instant)
data class RatedContent(val rating: StoredRating, val card: RatingCard)

enum class RatingSort(val param: String, val orderBy: String) {
    CREATED_DESC("created-desc", "r.created_at desc, r.content_id asc"),
    RATING_DESC("rating-desc", "r.rating_half_steps desc, r.created_at desc, r.content_id asc"),
    RATING_ASC("rating-asc", "r.rating_half_steps asc, r.created_at desc, r.content_id asc"),
    RELEASE_DESC("release-desc", "c.initial_release_date desc nulls last, r.created_at desc, r.content_id asc"),
}

/**
 * 회원별 작품 별점·한줄평(catalog.member_content_ratings)을 읽고 쓴다.
 * 저장은 `on conflict`가, 정렬은 `nulls last`가 필요해서 네이티브 SQL로 쓴다.
 */
@Repository
class MemberRatingRepository(private val jdbc: JdbcClient, private val contents: ContentRepository) {
    /** 같은 회원의 별점 저장과 탈퇴 정리를 한 줄로 세운다. 트랜잭션이 끝나면 풀린다. */
    fun lockMember(userId: UUID) = contents.lock("member-rating:$userId")

    /** 탈퇴 정리가 시작됐거나 끝난 회원이다. 정리가 끝난 뒤에도 별점을 다시 만들 수 없다. */
    fun isBlocked(userId: UUID): Boolean = jdbc
        .sql("select exists (select 1 from catalog.subject_cleanup_receipts where subject_kind = 'MEMBER' and subject_id = ?)")
        .param(userId).query(Boolean::class.java).single()

    fun contentExists(contentId: UUID): Boolean =
        jdbc.sql("select exists (select 1 from catalog.contents where content_id = ?)").param(contentId).query(Boolean::class.java).single()

    /** 작품 행을 트랜잭션이 끝날 때까지 붙잡는다. 그동안 작품 삭제는 기다린다. 작품이 없으면 false다. */
    fun lockContent(contentId: UUID): Boolean =
        jdbc.sql("select 1 from catalog.contents where content_id = ? for key share").param(contentId).query { _, _ -> 1 }.list().isNotEmpty()

    fun exists(userId: UUID, contentId: UUID): Boolean = jdbc
        .sql("select exists (select 1 from catalog.member_content_ratings where user_id = ? and content_id = ?)")
        .params(userId, contentId).query(Boolean::class.java).single()

    /**
     * 한 문장으로 넣거나 고친다. keepReviewText면 기존 한줄평을 그대로 둔다(첫 저장이면 한줄평 없이 넣는다).
     * 별점과 한줄평이 모두 그대로면 updated_at을 바꾸지 않는다. created_at은 첫 저장 뒤로 바뀌지 않는다.
     */
    fun save(userId: UUID, contentId: UUID, halfSteps: Int, reviewText: String?, keepReviewText: Boolean, now: Instant): StoredRating = jdbc
        .sql(
            """
            insert into catalog.member_content_ratings as m (user_id, content_id, rating_half_steps, review_text, created_at, updated_at)
            values (:userId, :contentId, :halfSteps, cast(:reviewText as text), :now, :now)
            on conflict (user_id, content_id) do update set
                rating_half_steps = excluded.rating_half_steps,
                review_text = case when cast(:keep as boolean) then m.review_text else excluded.review_text end,
                updated_at = case
                    when m.rating_half_steps = excluded.rating_half_steps
                        and (cast(:keep as boolean) or m.review_text is not distinct from excluded.review_text) then m.updated_at
                    else excluded.updated_at
                end
            returning content_id, rating_half_steps, review_text, created_at, updated_at
            """.trimIndent(),
        )
        .param("userId", userId).param("contentId", contentId).param("halfSteps", halfSteps)
        .param("reviewText", reviewText).param("keep", keepReviewText).param("now", Timestamp.from(now))
        .query { rs, _ -> rating(rs) }.single()

    fun count(userId: UUID): Long = jdbc
        .sql("select count(*) from catalog.member_content_ratings where user_id = ?").param(userId).query(Long::class.java).single()

    fun page(userId: UUID, sort: RatingSort, limit: Int, offset: Long): List<RatedContent> = jdbc
        .sql(
            """
            select r.content_id, r.rating_half_steps, r.review_text, r.created_at, r.updated_at, c.title, c.poster_path, c.initial_release_date
            from catalog.member_content_ratings r join catalog.contents c on c.content_id = r.content_id
            where r.user_id = ?
            order by ${sort.orderBy}
            limit ? offset ?
            """.trimIndent(),
        )
        .params(userId, limit, offset)
        .query { rs, _ -> RatedContent(rating(rs), card(rs)) }.list()

    /** 후보 중에서 아직 있는 작품이면서 이 회원이 평가하지 않은 작품의 카드다. 한 문장이라 두 표를 같은 시점으로 읽는다. */
    fun unratedCards(userId: UUID, contentIds: Collection<UUID>): Map<UUID, RatingCard> {
        if (contentIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                select c.content_id, c.title, c.poster_path, c.initial_release_date
                from catalog.contents c
                where c.content_id in (:contentIds)
                  and not exists (select 1 from catalog.member_content_ratings r where r.user_id = :userId and r.content_id = c.content_id)
                """.trimIndent(),
            )
            .param("contentIds", contentIds.toSet()).param("userId", userId)
            .query { rs, _ -> rs.getObject("content_id", UUID::class.java) to card(rs) }.list().toMap()
    }

    fun deleteAll(userId: UUID) {
        jdbc.sql("delete from catalog.member_content_ratings where user_id = ?").param(userId).update()
    }

    private fun rating(rs: ResultSet) = StoredRating(
        rs.getObject("content_id", UUID::class.java), rs.getInt("rating_half_steps"), rs.getString("review_text"),
        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
    )

    /** 공개일은 영화와 TV 모두 initial_release_date만 쓴다. 옛 연도 칸으로 채우지 않는다. */
    private fun card(rs: ResultSet) = RatingCard(
        rs.getString("title"), contents.posterUrl(rs.getString("poster_path")),
        rs.getObject("initial_release_date", LocalDate::class.java)?.toString(),
    )
}

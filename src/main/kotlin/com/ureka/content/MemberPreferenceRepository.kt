package com.ureka.content

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

@Repository
class MemberPreferenceRepository(private val jdbc: JdbcClient, private val ratings: MemberRatingRepository) {
    fun lockMember(userId: UUID) = ratings.lockMember(userId)
    fun isBlocked(userId: UUID) = ratings.isBlocked(userId)
    fun lockContent(contentId: UUID) = ratings.lockContent(contentId)

    fun eventExists(userId: UUID, eventId: String): Boolean = jdbc
        .sql("select exists (select 1 from catalog.member_preference_events where user_id = ? and event_id = ?)")
        .params(userId, eventId).query(Boolean::class.java).single()

    fun hasIgnored(userId: UUID, contentId: UUID): Boolean = jdbc
        .sql("select exists (select 1 from catalog.member_preference_events where user_id = ? and content_id = ? and action = 'NOT_INTERESTED')")
        .params(userId, contentId).query(Boolean::class.java).single()

    fun deleteWatchClicks(userId: UUID, contentId: UUID) {
        jdbc.sql("delete from catalog.member_preference_events where user_id = ? and content_id = ? and action = 'WATCH_CLICK'")
            .params(userId, contentId).update()
    }

    fun insert(userId: UUID, eventId: String, contentId: UUID, action: String, screen: String, occurredAt: Instant) {
        jdbc.sql(
            """
            insert into catalog.member_preference_events (user_id, event_id, content_id, action, screen, occurred_at)
            values (:userId, :eventId, :contentId, :action, :screen, :occurredAt)
            on conflict (user_id, event_id) do nothing
            """.trimIndent(),
        ).param("userId", userId).param("eventId", eventId).param("contentId", contentId)
            .param("action", action).param("screen", screen).param("occurredAt", Timestamp.from(occurredAt)).update()
    }

    /** 같은 작품의 관심 없음은 계약대로 최초 행을 두고 행동 시각만 바꾼다. */
    fun upsertIgnored(userId: UUID, eventId: String, contentId: UUID, occurredAt: Instant) {
        jdbc.sql(
            """
            insert into catalog.member_preference_events as existing (user_id, event_id, content_id, action, screen, occurred_at)
            values (:userId, :eventId, :contentId, 'NOT_INTERESTED', 'RECOMMENDATION', :occurredAt)
            on conflict (user_id, content_id) where action = 'NOT_INTERESTED'
            do update set occurred_at = greatest(existing.occurred_at, excluded.occurred_at)
            """.trimIndent(),
        ).param("userId", userId).param("eventId", eventId).param("contentId", contentId)
            .param("occurredAt", Timestamp.from(occurredAt)).update()
    }

    fun clicks(userId: UUID, cutoff: Instant): List<PreferenceClick> = jdbc.sql(
        """
        with per_content as (
            select content_id,
                   bool_or(action = 'WATCH_CLICK') as watched,
                   bool_or(action = 'NOT_INTERESTED') as ignored,
                   bool_or(action in ('DETAIL_VIEW', 'WATCH_CLICK') and screen = 'RECOMMENDATION') as recommended,
                   max(case when action = 'WATCH_CLICK' and screen <> 'RECOMMENDATION' then 3
                            when action = 'DETAIL_VIEW' and screen <> 'RECOMMENDATION' then 1 else 0 end) as weight,
                   max(occurred_at) as last_at
            from catalog.member_preference_events
            where user_id = :userId and occurred_at >= :cutoff
            group by content_id
        )
        select content_id, weight from per_content
        where not ignored and not recommended and weight > 0
        order by last_at desc, content_id asc limit 30
        """.trimIndent(),
    ).param("userId", userId).param("cutoff", Timestamp.from(cutoff))
        .query { rs, _ -> PreferenceClick(rs.getObject("content_id", UUID::class.java).toString(), rs.getInt("weight")) }.list()

    fun ignored(userId: UUID, cutoff: Instant): List<String> = jdbc.sql(
        """
        select content_id from catalog.member_preference_events e
        where user_id = :userId and action = 'NOT_INTERESTED' and occurred_at >= :cutoff
        order by occurred_at desc, content_id asc limit 200
        """.trimIndent(),
    ).param("userId", userId).param("cutoff", Timestamp.from(cutoff))
        .query { rs, _ -> rs.getObject("content_id", UUID::class.java).toString() }.list()

    fun deleteAll(userId: UUID) {
        jdbc.sql("delete from catalog.member_preference_events where user_id = ?").param(userId).update()
    }

    /** 후보 조회는 잠금 밖에서 해도 된다. 실제 개수와 보호 대상은 회원 잠금 뒤 다시 계산한다. */
    fun membersToSweep(cutoff: Instant): List<UUID> = jdbc.sql(
        """
        select user_id from catalog.member_preference_events
        group by user_id
        having count(*) > 200 or bool_or(occurred_at < :cutoff)
        order by user_id
        """.trimIndent(),
    ).param("cutoff", Timestamp.from(cutoff)).query(UUID::class.java).list()

    fun deleteExpired(userId: UUID, cutoff: Instant): Int = jdbc
        .sql("delete from catalog.member_preference_events where user_id = ? and occurred_at < ?")
        .params(userId, Timestamp.from(cutoff)).update()

    /** 200줄을 넘은 회원에게서 오래된 비보호 줄만 지운다. 보호 줄은 200줄을 넘어도 남긴다. */
    fun trimExcess(userId: UUID, cutoff: Instant): Int = jdbc.sql(
        """
        with per_content as (
            select user_id, content_id,
                   bool_or(action = 'NOT_INTERESTED') as ignored,
                   bool_or(action in ('DETAIL_VIEW', 'WATCH_CLICK') and screen = 'RECOMMENDATION') as recommended,
                   max(case when action = 'WATCH_CLICK' and screen <> 'RECOMMENDATION' then 3
                            when action = 'DETAIL_VIEW' and screen <> 'RECOMMENDATION' then 1 else 0 end) as weight,
                   max(occurred_at) as last_at
            from catalog.member_preference_events
            where user_id = :userId and occurred_at >= :cutoff
            group by user_id, content_id
        ), protected_clicks as (
            select user_id, content_id from (
                select user_id, content_id,
                       row_number() over (partition by user_id order by last_at desc, content_id asc) as position
                from per_content where not ignored and not recommended and weight > 0
            ) ranked where position <= 30
        ), candidates as (
            select e.user_id, e.event_id,
                   count(*) over (partition by e.user_id) as total,
                   row_number() over (partition by e.user_id,
                       (e.action <> 'NOT_INTERESTED' and p.content_id is null)
                       order by e.occurred_at asc, e.event_id asc) as oldest_unprotected,
                   (e.action <> 'NOT_INTERESTED' and p.content_id is null) as unprotected
            from catalog.member_preference_events e
            left join protected_clicks p on p.user_id = e.user_id and p.content_id = e.content_id
            where e.user_id = :userId
        )
        delete from catalog.member_preference_events e using candidates c
        where e.user_id = c.user_id and e.event_id = c.event_id
          and c.unprotected and c.oldest_unprotected <= c.total - 200
        """.trimIndent(),
    ).param("userId", userId).param("cutoff", Timestamp.from(cutoff)).update()
}

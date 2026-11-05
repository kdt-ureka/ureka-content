package com.ureka.content

import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class SearchRow(val kind: String, val id: String)

@Repository
class ContentRepository(
    private val jdbc: JdbcClient,
    template: JdbcTemplate? = null,
    // 포스터·배경 경로는 TMDB 상대경로다. 이 주소를 앞에 붙여 완성한다.
    @Value("\${ureka.content.image-base-url:https://image.tmdb.org/t/p/w500}") private val imageBaseUrl: String = "",
) {
    /** 검색어 집계는 오래 기다리지 않는다. Spring 6의 JdbcClient에는 문장별 시간 제한이 없어 별도 템플릿으로 건다 */
    private val countJdbc = template?.dataSource
        ?.let { JdbcClient.create(JdbcTemplate(it).apply { queryTimeout = SEARCH_COUNT_TIMEOUT_SECONDS }) } ?: jdbc

    // 상영시간과 관람등급은 영화 상세에 있다. TV는 행이 없어 null이 된다.
    private val summarySql = """
        select c.content_id, c.title, c.original_title, t.option_id as content_type_id, m.runtime_minutes, c.overview, c.poster_path,
               c.release_year, coalesce(m.certification_kr_normalized, m.certification_kr_raw) as certification,
               array(select g.genre_id::text from catalog.content_genres g where g.content_id = c.content_id order by g.genre_id) as genre_ids
        from catalog.contents c
        join catalog.preference_options t on t.kind = c.content_type_kind and t.code = c.content_type
        left join catalog.movie_details m on m.content_id = c.content_id
    """.trimIndent()

    /** 상대경로면 이미지 주소를 앞에 붙인다. 이미 전체 주소인 값은 그대로 쓴다. */
    private fun imageUrl(path: String?) = when {
        path == null -> null
        path.startsWith("/") -> imageBaseUrl.trimEnd('/') + path
        else -> path
    }

    private fun summary(rs: ResultSet) = ContentSummary(
        contentId = rs.getString("content_id"),
        title = rs.getString("title"),
        originalTitle = rs.getString("original_title"),
        releaseYear = rs.getObject("release_year") as Int?,
        contentTypeId = rs.getString("content_type_id"),
        genreIds = (rs.getArray("genre_ids").array as Array<*>).map { it.toString() },
        runtimeMinutes = (rs.getObject("runtime_minutes") as Number?)?.toInt(),
        description = rs.getString("overview"),
        posterUrl = imageUrl(rs.getString("poster_path")),
        certification = rs.getString("certification"),
    )

    fun options(kind: String): List<Triple<String, String, String?>> = jdbc.sql(
        "select option_id::text, label, parent_option_id::text from catalog.preference_options where kind = ? and is_active order by sort_order, option_id",
    ).param(kind).query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) }.list()

    fun contentTypes(): List<ContentTypeOption> = jdbc.sql(
        "select option_id::text, label, is_available from catalog.preference_options where kind = 'CONTENT_TYPE' and is_active order by sort_order, option_id",
    ).query { rs, _ -> ContentTypeOption(rs.getString(1), rs.getString(2), rs.getBoolean(3)) }.list()

    fun activeOtts(): List<OttOption> = jdbc.sql("select ott_provider_id::text, name from catalog.ott_providers where is_active order by name")
        .query { rs, _ -> OttOption(rs.getString(1), rs.getString(2)) }.list()

    fun summaries(ids: Collection<UUID>): Map<String, ContentSummary> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc.sql("$summarySql where c.content_id in (:ids)").param("ids", ids)
            .query { rs, _ -> summary(rs) }.list().associateBy { it.contentId }
    }

    /** role은 ERD 표기(cast/director/creator)다. 이름이 없으면 원어 이름을 쓴다. */
    fun people(contentId: UUID, role: String): List<Person> = jdbc.sql(
        """
        select p.person_id::text, coalesce(p.name, p.original_name)
        from catalog.content_credits cp
        join catalog.people p on p.person_id = cp.person_id
        where cp.content_id = ? and cp.role = ?
        order by cp.billing_order nulls last, p.person_id
        """.trimIndent(),
    ).params(contentId, role).query { rs, _ -> Person(rs.getString(1), rs.getString(2)) }.list()

    fun persons(ids: Collection<Long>): Map<String, Person> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc.sql("select person_id::text, coalesce(name, original_name) from catalog.people where person_id in (:ids)").param("ids", ids)
            .query { rs, _ -> Person(rs.getString(1), rs.getString(2)) }.list().associateBy { it.personId }
    }

    fun personExists(id: Long): Boolean =
        jdbc.sql("select count(*) from catalog.people where person_id = ?").param(id).query(Long::class.java).single() > 0

    fun contentsOfPerson(id: Long, limit: Int, offset: Long): List<ContentSummary> = jdbc.sql(
        """
        $summarySql
        where c.content_id in (select content_id from catalog.content_credits where person_id = ?)
        order by c.release_year desc nulls last, c.content_id
        limit ? offset ?
        """.trimIndent(),
    ).params(id, limit, offset).query { rs, _ -> summary(rs) }.list()

    fun watchProviders(contentIds: Collection<UUID>): Map<String, List<WatchProvider>> {
        if (contentIds.isEmpty()) return emptyMap()
        return jdbc.sql(
            """
            select w.content_id::text, o.ott_provider_id::text, o.code, o.name, w.is_available
            from catalog.content_ott_availability w join catalog.ott_providers o on o.ott_provider_id = w.ott_provider_id
            where w.content_id in (:ids) order by o.name, o.ott_provider_id
            """.trimIndent(),
        ).param("ids", contentIds).query { rs, _ ->
            rs.getString(1) to WatchProvider(rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5))
        }.list().groupBy({ it.first }, { it.second })
    }

    /** 작품별 주소가 없으면 제공자 홈으로 보낸다(API 명세 INT-CONTENT-003). */
    fun availableLink(contentId: UUID, providerId: UUID): String? = jdbc.sql(
        """
        select coalesce(a.external_url, o.home_url)
        from catalog.content_ott_availability a join catalog.ott_providers o on o.ott_provider_id = a.ott_provider_id
        where a.content_id = ? and a.ott_provider_id = ? and a.is_available
        """.trimIndent(),
    ).params(contentId, providerId).query { rs, _ -> rs.getString(1) }.optional().orElse(null)

    /** 트랜잭션이 끝나면 풀린다. 같은 이름의 작업을 인스턴스 사이에서도 직렬화한다. */
    fun lock(name: String) {
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(?, 0))").param(name).query { _, _ -> 1 }.list()
    }

    fun search(query: String, kinds: List<String>, limit: Int, offset: Long): List<SearchRow> {
        val like = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        return jdbc.sql(
            """
            with hits as (
                select 'content' as kind, content_id::text as id, similarity(title, :q) as score
                -- 검색 제외된 작품은 빼고 찾는다. 성인물(is_adult)은 미결정이라 아직 걸러내지 않는다.
                from catalog.contents where title ilike :like and is_searchable and not manual_hidden and not policy_excluded
                union all
                -- ERD의 cast를 API의 actor로 바꾼다. creator는 API에 해당 종류가 없어 검색에 걸리지 않는다.
                select case cp.role when 'cast' then 'actor' else cp.role end, p.person_id::text, similarity(p.name, :q)
                from catalog.people p join catalog.content_credits cp on cp.person_id = p.person_id
                where p.name ilike :like
                group by cp.role, p.person_id, p.name
            )
            select kind, id from hits where kind in (:kinds) order by score desc, id, kind limit :limit offset :offset
            """.trimIndent(),
        ).param("q", query).param("like", like).param("kinds", kinds).param("limit", limit).param("offset", offset)
            .query { rs, _ -> SearchRow(rs.getString(1), rs.getString(2)) }.list()
    }

    fun incrementSearchCount(date: LocalDate, query: String) {
        countJdbc.sql(
            """
            insert into catalog.search_daily_counts as s (search_date, query, search_count) values (?, ?, 1)
            on conflict (search_date, query) do update set search_count = s.search_count + 1
            """.trimIndent(),
        ).params(date, query).update()
    }

    fun popularSearches(date: LocalDate, limit: Int): List<String> = jdbc.sql(
        "select query from catalog.search_daily_counts where search_date = ? order by search_count desc, query limit ?",
    ).params(date, limit).query { rs, _ -> rs.getString(1) }.list()

    fun deleteSearchCountsBefore(date: LocalDate): Int =
        jdbc.sql("delete from catalog.search_daily_counts where search_date < ?").param(date).update()

    fun recent(userId: UUID): List<RecentSearch> = jdbc.sql(
        "select recent_search_id::text, query, searched_at from catalog.recent_searches where user_id = ? order by searched_at desc, recent_search_id desc",
    ).param(userId).query { rs, _ -> RecentSearch(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()) }.list()

    fun saveRecent(id: UUID, userId: UUID, query: String, at: Instant) {
        jdbc.sql(
            """
            insert into catalog.recent_searches (recent_search_id, user_id, query, searched_at) values (?, ?, ?, ?)
            on conflict (user_id, query) do update set searched_at = excluded.searched_at
            """.trimIndent(),
        ).params(id, userId, query, Timestamp.from(at)).update()
        jdbc.sql(
            """
            delete from catalog.recent_searches where user_id = ? and recent_search_id not in
            (select recent_search_id from catalog.recent_searches where user_id = ? order by searched_at desc, recent_search_id desc limit 3)
            """.trimIndent(),
        ).params(userId, userId).update()
    }

    fun deleteRecent(userId: UUID, id: UUID): Int =
        jdbc.sql("delete from catalog.recent_searches where user_id = ? and recent_search_id = ?").params(userId, id).update()

    fun deleteAllRecent(userId: UUID) {
        jdbc.sql("delete from catalog.recent_searches where user_id = ?").param(userId).update()
    }

    /** 이미 끝난 정리 요청이면 요청 ID를 돌려준다. 같은 주체를 다른 요청 ID로 또 정리하지는 않는다. */
    fun completedCleanup(kind: String, subjectId: UUID): UUID? = jdbc
        .sql("select cleanup_request_id from catalog.subject_cleanup_receipts where subject_kind = ? and subject_id = ? and status = 'COMPLETED'")
        .params(kind, subjectId)
        .query(UUID::class.java)
        .optional()
        .orElse(null)

    /** 쓰기를 막고 정리를 시작한 사실을 남긴다. 같은 주체를 다시 부르면 요청 ID만 바꾼다. */
    fun blockSubject(requestId: UUID, kind: String, subjectId: UUID, at: Instant) {
        jdbc.sql(
            """
            insert into catalog.subject_cleanup_receipts (subject_id, subject_kind, cleanup_request_id, status, blocked_at)
            values (?, ?, ?, 'BLOCKED', ?)
            on conflict (subject_kind, subject_id)
            do update set cleanup_request_id = excluded.cleanup_request_id, status = 'BLOCKED', blocked_at = excluded.blocked_at, completed_at = null
            """.trimIndent(),
        ).params(subjectId, kind, requestId, Timestamp.from(at)).update()
    }

    fun completeCleanup(kind: String, subjectId: UUID, at: Instant) {
        jdbc.sql("update catalog.subject_cleanup_receipts set status = 'COMPLETED', completed_at = ? where subject_kind = ? and subject_id = ?")
            .params(Timestamp.from(at), kind, subjectId)
            .update()
    }

    private companion object {
        /** 막힌 쓰기가 집계 스레드와 DB 연결을 붙들고 있지 않게 한다. */
        const val SEARCH_COUNT_TIMEOUT_SECONDS = 2
    }
}

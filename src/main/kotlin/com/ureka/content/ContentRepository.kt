package com.ureka.content

import com.querydsl.jpa.impl.JPAQueryFactory
import com.ureka.content.jpa.QContentOttAvailabilityEntity
import com.ureka.content.jpa.QOttProviderEntity
import com.ureka.content.jpa.QPersonEntity
import com.ureka.content.jpa.QPreferenceOptionEntity
import com.ureka.content.jpa.QRecentSearchEntity
import com.ureka.content.jpa.QSearchDailyCountEntity
import com.ureka.content.jpa.QSubjectCleanupReceiptEntity
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class SearchRow(val kind: String, val id: String)

/**
 * 읽기와 지우기는 QueryDSL로 쓴다. 다음 셋은 JPQL로 표현할 수 없어 네이티브 SQL로 남겨 뒀다.
 *
 * - `on conflict ... do update` (검색어 집계, 최근 검색어, 정리 접수) — PostgreSQL 전용 문법이다
 * - `pg_advisory_xact_lock` — PostgreSQL 전용 함수다
 * - 통합 검색의 `union all` — JPQL에 집합 연산이 없다. 점수 순서와 커서를 한 번에 맞춰야 해서 나눌 수도 없다
 */
@Repository
class ContentRepository(
    private val query: JPAQueryFactory,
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

    fun options(kind: String): List<Triple<String, String, String?>> {
        val o = QPreferenceOptionEntity.preferenceOptionEntity
        return query.select(o.optionId, o.label, o.parentOptionId)
            .from(o)
            .where(o.kind.eq(kind), o.isActive.isTrue)
            .orderBy(o.sortOrder.asc(), o.optionId.asc())
            .fetch()
            .map { Triple(it.get(o.optionId).toString(), it.get(o.label)!!, it.get(o.parentOptionId)?.toString()) }
    }

    fun contentTypes(): List<ContentTypeOption> {
        val o = QPreferenceOptionEntity.preferenceOptionEntity
        return query.select(o.optionId, o.label, o.isAvailable)
            .from(o)
            .where(o.kind.eq("CONTENT_TYPE"), o.isActive.isTrue)
            .orderBy(o.sortOrder.asc(), o.optionId.asc())
            .fetch()
            .map { ContentTypeOption(it.get(o.optionId).toString(), it.get(o.label)!!, it.get(o.isAvailable)!!) }
    }

    fun activeOtts(): List<OttOption> {
        val o = QOttProviderEntity.ottProviderEntity
        return query.select(o.ottProviderId, o.name)
            .from(o)
            .where(o.isActive.isTrue)
            .orderBy(o.name.asc())
            .fetch()
            .map { OttOption(it.get(o.ottProviderId).toString(), it.get(o.name)!!) }
    }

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
        val p = QPersonEntity.personEntity
        return query.select(p.personId, p.name, p.originalName)
            .from(p)
            .where(p.personId.`in`(ids))
            .fetch()
            // 표에 name과 original_name 중 하나는 반드시 있다는 제약이 걸려 있다.
            .associate { it.get(p.personId).toString() to Person(it.get(p.personId).toString(), it.get(p.name) ?: it.get(p.originalName)!!) }
    }

    fun personExists(id: Long): Boolean {
        val p = QPersonEntity.personEntity
        return query.selectOne().from(p).where(p.personId.eq(id)).fetchFirst() != null
    }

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
    fun availableLink(contentId: UUID, providerId: UUID): String? {
        val a = QContentOttAvailabilityEntity.contentOttAvailabilityEntity
        val o = QOttProviderEntity.ottProviderEntity
        return query.select(a.externalUrl, o.homeUrl)
            .from(a)
            .join(o).on(o.ottProviderId.eq(a.ottProviderId))
            .where(a.contentId.eq(contentId), a.ottProviderId.eq(providerId), a.isAvailable.isTrue)
            .fetchFirst()
            ?.let { it.get(a.externalUrl) ?: it.get(o.homeUrl) }
    }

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

    fun popularSearches(date: LocalDate, limit: Int): List<String> {
        val s = QSearchDailyCountEntity.searchDailyCountEntity
        return query.select(s.query)
            .from(s)
            .where(s.searchDate.eq(date))
            .orderBy(s.searchCount.desc(), s.query.asc())
            .limit(limit.toLong())
            .fetch()
    }

    @Transactional
    fun deleteSearchCountsBefore(date: LocalDate): Int {
        val s = QSearchDailyCountEntity.searchDailyCountEntity
        return query.delete(s).where(s.searchDate.lt(date)).execute().toInt()
    }

    fun recent(userId: UUID): List<RecentSearch> {
        val r = QRecentSearchEntity.recentSearchEntity
        return query.select(r.recentSearchId, r.query, r.searchedAt)
            .from(r)
            .where(r.userId.eq(userId))
            .orderBy(r.searchedAt.desc(), r.recentSearchId.desc())
            .fetch()
            .map { RecentSearch(it.get(r.recentSearchId).toString(), it.get(r.query)!!, it.get(r.searchedAt)!!) }
    }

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

    @Transactional
    fun deleteRecent(userId: UUID, id: UUID): Int {
        val r = QRecentSearchEntity.recentSearchEntity
        return query.delete(r).where(r.userId.eq(userId), r.recentSearchId.eq(id)).execute().toInt()
    }

    @Transactional
    fun deleteAllRecent(userId: UUID) {
        val r = QRecentSearchEntity.recentSearchEntity
        query.delete(r).where(r.userId.eq(userId)).execute()
    }

    /** 이미 끝난 정리 요청이면 요청 ID를 돌려준다. 같은 주체를 다른 요청 ID로 또 정리하지는 않는다. */
    fun completedCleanup(kind: String, subjectId: UUID): UUID? {
        val r = QSubjectCleanupReceiptEntity.subjectCleanupReceiptEntity
        return query.select(r.cleanupRequestId)
            .from(r)
            .where(r.subjectKind.eq(kind), r.subjectId.eq(subjectId), r.status.eq("COMPLETED"))
            .fetchFirst()
    }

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

    @Transactional
    fun completeCleanup(kind: String, subjectId: UUID, at: Instant) {
        val r = QSubjectCleanupReceiptEntity.subjectCleanupReceiptEntity
        query.update(r)
            .set(r.status, "COMPLETED")
            .set(r.completedAt, at)
            .where(r.subjectKind.eq(kind), r.subjectId.eq(subjectId))
            .execute()
    }

    private companion object {
        /** 막힌 쓰기가 집계 스레드와 DB 연결을 붙들고 있지 않게 한다. */
        const val SEARCH_COUNT_TIMEOUT_SECONDS = 2
    }
}

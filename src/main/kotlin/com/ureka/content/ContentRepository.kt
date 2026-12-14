package com.ureka.content

import com.querydsl.core.Tuple
import com.querydsl.jpa.JPAExpressions
import com.querydsl.jpa.impl.JPAQuery
import com.querydsl.jpa.impl.JPAQueryFactory
import com.ureka.content.jpa.QContentCountryEntity
import com.ureka.content.jpa.QContentCreditEntity
import com.ureka.content.jpa.QContentEntity
import com.ureka.content.jpa.QContentGenreEntity
import com.ureka.content.jpa.QGenreEntity
import com.ureka.content.jpa.QPreferenceOptionGenreEntity
import com.ureka.content.jpa.QContentOttAvailabilityEntity
import com.ureka.content.jpa.QMovieDetailEntity
import com.ureka.content.jpa.QOttProviderEntity
import com.ureka.content.jpa.QPersonEntity
import com.ureka.content.jpa.QPreferenceOptionEntity
import com.ureka.content.jpa.QRecentSearchEntity
import com.ureka.content.jpa.QSearchDailyCountEntity
import com.ureka.content.jpa.QSubjectCleanupReceiptEntity
import com.ureka.content.jpa.QTvSeriesDetailEntity
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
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
    // 배경은 화면 폭을 채우는 가로 그림이라 포스터보다 큰 크기를 쓴다.
    @Value("\${ureka.content.backdrop-base-url:https://image.tmdb.org/t/p/w1280}") private val backdropBaseUrl: String = "",
    // 출연진 사진은 작은 동그라미로만 쓰여 작은 크기를 쓴다.
    @Value("\${ureka.content.profile-base-url:https://image.tmdb.org/t/p/w185}") private val profileBaseUrl: String = "",
) {
    /** 검색어 집계는 오래 기다리지 않는다. Spring 6의 JdbcClient에는 문장별 시간 제한이 없어 별도 템플릿으로 건다 */
    private val countJdbc = template?.dataSource
        ?.let { JdbcClient.create(JdbcTemplate(it).apply { queryTimeout = SEARCH_COUNT_TIMEOUT_SECONDS }) } ?: jdbc

    private val content = QContentEntity.contentEntity
    private val typeOption = QPreferenceOptionEntity.preferenceOptionEntity
    private val movie = QMovieDetailEntity.movieDetailEntity
    private val tv = QTvSeriesDetailEntity.tvSeriesDetailEntity

    /** 상대경로면 이미지 주소를 앞에 붙인다. 이미 전체 주소인 값은 그대로 쓴다. */
    private fun imageUrl(path: String?, baseUrl: String = imageBaseUrl) = when {
        path == null -> null
        path.startsWith("/") -> baseUrl.trimEnd('/') + path
        else -> path
    }

    /** 별점 목록의 작품 카드도 같은 포스터 주소를 쓴다. */
    fun posterUrl(path: String?): String? = imageUrl(path)

    /**
     * 작품 요약의 공통 조회다. 유형 옵션은 (kind, code)로 맞춰 반드시 있어야 하므로 inner join이고,
     * 상영시간은 영화에만 있어 left join이다. TV는 그 열이 null이 된다. 관람등급은 영화와 TV가 표가 달라 둘 다 붙인다.
     */
    private fun summaryRows(): JPAQuery<Tuple> = query
        .select(
            content.contentId, content.title, content.originalTitle, typeOption.optionId,
            movie.runtimeMinutes, content.overview, content.posterPath, content.releaseYear, content.initialReleaseDate,
            movie.certificationKrNormalized, movie.certificationKrRaw, tv.certificationNormalized, tv.certificationRaw,
        )
        .from(content)
        .join(typeOption).on(typeOption.kind.eq(content.contentTypeKind), typeOption.code.eq(content.contentType))
        .leftJoin(movie).on(movie.contentId.eq(content.contentId))
        .leftJoin(tv).on(tv.contentId.eq(content.contentId))

    /**
     * 장르는 한 작품에 여러 개라 따로 읽어 붙인다. 한 번에 모아 읽어 작품 수만큼 질의하지 않는다.
     * content_genres는 TMDB 정수 장르다(ERD v1.1). API의 genreIds는 화면 선택지 UUID라
     * preference_option_genres로 건너가 옵션 ID를 돌려준다. 한 옵션이 TMDB 장르 여러 개와
     * 묶이고 작품이 그 장르를 둘 다 가지면 같은 옵션 행이 두 번 나올 수 있어 distinct로 막는다.
     */
    private fun genreIdsOf(ids: List<UUID>): Map<UUID, List<String>> {
        if (ids.isEmpty()) return emptyMap()
        val genre = QContentGenreEntity.contentGenreEntity
        val optionGenre = QPreferenceOptionGenreEntity.preferenceOptionGenreEntity
        return query.select(genre.contentId, optionGenre.optionId)
            .distinct()
            .from(genre)
            .join(optionGenre).on(optionGenre.genreId.eq(genre.genreId))
            .where(genre.contentId.`in`(ids))
            .orderBy(optionGenre.optionId.asc())
            .fetch()
            .groupBy({ it.get(genre.contentId)!! }, { it.get(optionGenre.optionId)!!.toString() })
    }

    private fun toSummaries(rows: List<Tuple>): List<ContentSummary> {
        val genres = genreIdsOf(rows.map { it.get(content.contentId)!! })
        return rows.map { row ->
            val id = row.get(content.contentId)!!
            ContentSummary(
                contentId = id.toString(),
                title = row.get(content.title)!!,
                originalTitle = row.get(content.originalTitle),
                // 적재는 공개일만 채운다. 옛 연도 칸은 공개일이 없는 행에만 쓴다(추천 검색 함수와 같은 순서).
                releaseYear = row.get(content.initialReleaseDate)?.year ?: row.get(content.releaseYear),
                contentTypeId = row.get(typeOption.optionId)!!.toString(),
                genreIds = genres[id].orEmpty(),
                runtimeMinutes = row.get(movie.runtimeMinutes)?.toInt(),
                description = row.get(content.overview),
                posterUrl = imageUrl(row.get(content.posterPath)),
                certification = row.get(movie.certificationKrNormalized) ?: row.get(movie.certificationKrRaw)
                    ?: row.get(tv.certificationNormalized) ?: row.get(tv.certificationRaw),
            )
        }
    }

    fun options(kind: String): List<Triple<String, String, String?>> {
        val o = QPreferenceOptionEntity.preferenceOptionEntity
        return query.select(o.optionId, o.label, o.parentOptionId)
            .from(o)
            .where(o.kind.eq(kind), o.isActive.isTrue)
            .orderBy(o.sortOrder.asc(), o.optionId.asc())
            .fetch()
            .map { Triple(it.get(o.optionId).toString(), it.get(o.label)!!, it.get(o.parentOptionId)?.toString()) }
    }

    /** 선호 국가 선택지다. 다른 선택지와 달리 UUID가 아니라 ISO 국가 코드를 돌려준다(API-CONTENT-001 `countries`). */
    fun countryOptions(): List<CountryOption> {
        val o = QPreferenceOptionEntity.preferenceOptionEntity
        return query.select(o.code, o.label)
            .from(o)
            .where(o.kind.eq("COUNTRY"), o.isActive.isTrue)
            .orderBy(o.sortOrder.asc(), o.code.asc())
            .fetch()
            .map { CountryOption(it.get(o.code)!!, it.get(o.label)!!) }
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
            .fetch()
            .map { OttOption(it.get(o.ottProviderId).toString(), it.get(o.name)!!) }
            // DB 정렬(collation)은 환경마다 한글 순서가 달라 앱에서 가나다순으로 정렬한다. OTT는 최대 수십 개다.
            .sortedWith(compareBy<OttOption>({ it.label }, { it.ottProviderId }))
    }

    fun summaries(ids: Collection<UUID>): Map<String, ContentSummary> {
        if (ids.isEmpty()) return emptyMap()
        return toSummaries(summaryRows().where(content.contentId.`in`(ids)).fetch()).associateBy { it.contentId }
    }

    /** 상세에만 쓰는 부가 정보다. 작품이 없으면 null이다. 값이 없는 칸은 null로 둔다. */
    fun extras(id: UUID): ContentExtras? = query
        .select(
            content.backdropPath, content.tagline, content.voteAverage, content.voteCount,
            content.videoSite, content.videoKey, content.videoName, content.videoType, content.videoUrl,
            tv.numberOfSeasons, tv.numberOfEpisodes,
        )
        .from(content)
        .leftJoin(tv).on(tv.contentId.eq(content.contentId))
        .where(content.contentId.eq(id))
        .fetchFirst()
        ?.let { row ->
            // 투표가 0건인 평점은 의미가 없어 내보내지 않는다.
            val votes = row.get(content.voteCount)?.takeIf { it > 0 }
            ContentExtras(
                backdropUrl = imageUrl(row.get(content.backdropPath), backdropBaseUrl),
                tagline = row.get(content.tagline)?.takeIf { it.isNotBlank() },
                voteAverage = votes?.let { row.get(content.voteAverage)?.toDouble() },
                voteCount = votes,
                numberOfSeasons = row.get(tv.numberOfSeasons),
                numberOfEpisodes = row.get(tv.numberOfEpisodes),
                video = row.get(content.videoUrl)?.let { url ->
                    ContentVideo(
                        row.get(content.videoSite)!!, row.get(content.videoKey)!!,
                        row.get(content.videoName)!!, row.get(content.videoType)!!, url,
                    )
                },
            )
        }

    /**
     * TMDB 장르 이름 전체다. 화면 선택지에 없는 장르도 나온다.
     * 기준 데이터의 이름은 영어라 TMDB 한국어 이름으로 바꾸고, 모르는 장르는 DB 이름을 그대로 쓴다.
     */
    fun genreNames(id: UUID): List<String> {
        val link = QContentGenreEntity.contentGenreEntity
        val genre = QGenreEntity.genreEntity
        return query.select(genre.genreId, genre.name)
            .from(link)
            .join(genre).on(genre.genreId.eq(link.genreId))
            .where(link.contentId.eq(id))
            .orderBy(genre.genreId.asc())
            .fetch()
            .map { GENRE_NAMES_KO[it.get(genre.genreId)] ?: it.get(genre.name)!! }
    }

    /** 제작 국가 코드(ISO 3166-1, 예: KR)다. 나라 이름은 화면이 언어에 맞춰 바꾼다. */
    fun countryCodes(id: UUID): List<String> {
        val link = QContentCountryEntity.contentCountryEntity
        return query.select(link.countryCode).from(link).where(link.contentId.eq(id)).orderBy(link.countryCode.asc()).fetch()
    }

    /**
     * 그 작품을 보기 좋은 상황 문장이다(API-CONTENT-002, ureka-docs#133).
     * 생성이 끝난 검색 문서 가운데 가장 최신 판의 값을 고치지 않고 저장된 순서대로 준다. 없으면 빈 목록이다.
     * 표가 배열 안의 NULL 원소는 막지 않으므로, NULL 원소는 건너뛰고 나머지 순서는 그대로 둔다.
     */
    fun situations(id: UUID): List<String> = jdbc.sql(
        """
        select situations from rag.content_search_documents
        where content_id = ? and generation_status = 'completed'
        order by document_version desc limit 1
        """.trimIndent(),
    ).param(id)
        .query { rs, _ -> (rs.getArray(1).array as Array<*>).filterIsInstance<String>() }
        .optional()
        .orElse(emptyList())

    /**
     * 비슷한 작품의 임시 기준이다(API-CONTENT-011). TMDB 장르가 많이 겹치는 순, 같으면 인기도 순, ID 순이다.
     * 통합 검색과 같은 조건으로 검색 제외 작품을 빼고, 성인물(is_adult)도 뺀다. 추천의 "성인물은 항상 제외"와 같은 기준이다.
     */
    fun similarContents(id: UUID, limit: Int): List<ContentSummary> {
        val link = QContentGenreEntity.contentGenreEntity
        val mine = QContentGenreEntity("mine")
        val ids = query.select(link.contentId)
            .from(link)
            .join(content).on(content.contentId.eq(link.contentId))
            .where(
                link.genreId.`in`(JPAExpressions.select(mine.genreId).from(mine).where(mine.contentId.eq(id))),
                link.contentId.ne(id),
                content.isSearchable.isTrue, content.manualHidden.isFalse, content.policyExcluded.isFalse, content.isAdult.isFalse,
            )
            .groupBy(link.contentId, content.popularity)
            .orderBy(link.genreId.count().desc(), content.popularity.desc(), link.contentId.asc())
            .limit(limit.toLong())
            .fetch()
        val found = summaries(ids)
        return ids.mapNotNull { found[it.toString()] }
    }

    /**
     * 홈 TOP 10의 임시 기준이다(API-CONTENT-010). 수집한 인기도가 높은 순이고 같으면 ID 순이다.
     * 통합 검색과 같은 조건으로 검색 제외 작품을 빼고, 성인물(is_adult)도 뺀다. 로그인 없이 홈 첫 화면에 나오기 때문이다.
     */
    fun topContents(limit: Int): List<ContentSummary> = toSummaries(
        summaryRows()
            .where(content.isSearchable.isTrue, content.manualHidden.isFalse, content.policyExcluded.isFalse, content.isAdult.isFalse)
            .orderBy(content.popularity.desc(), content.contentId.asc())
            .limit(limit.toLong())
            .fetch(),
    )

    /** role은 ERD 표기(cast/director/creator)다. 이름이 없으면 원어 이름을 쓴다. */
    fun people(contentId: UUID, role: String): List<Person> {
        val credit = QContentCreditEntity.contentCreditEntity
        val person = QPersonEntity.personEntity
        return query.select(person.personId, person.name, person.originalName)
            .from(credit)
            .join(person).on(person.personId.eq(credit.personId))
            .where(credit.contentId.eq(contentId), credit.role.eq(role))
            .orderBy(credit.billingOrder.asc().nullsLast(), person.personId.asc())
            .fetch()
            .map { Person(it.get(person.personId)!!.toString(), it.get(person.name) ?: it.get(person.originalName)!!) }
    }

    /** 출연진은 배역과 사진까지 준다. 크레딧 순서(billing_order)대로이고, 주요 출연진 여부는 값으로만 내려준다. */
    fun cast(contentId: UUID): List<CastMember> {
        val credit = QContentCreditEntity.contentCreditEntity
        val person = QPersonEntity.personEntity
        return query.select(person.personId, person.name, person.originalName, person.profilePath, credit.characterName, credit.isMajorCast)
            .from(credit)
            .join(person).on(person.personId.eq(credit.personId))
            .where(credit.contentId.eq(contentId), credit.role.eq("cast"))
            .orderBy(credit.billingOrder.asc().nullsLast(), person.personId.asc())
            .fetch()
            .map {
                CastMember(
                    personId = it.get(person.personId)!!.toString(),
                    name = it.get(person.name) ?: it.get(person.originalName)!!,
                    characterName = it.get(credit.characterName)?.takeIf(String::isNotBlank),
                    profileUrl = imageUrl(it.get(person.profilePath), profileBaseUrl),
                    isMajorCast = it.get(credit.isMajorCast)!!,
                )
            }
    }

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

    /**
     * 출연자(cast)나 감독(director)으로 한 편 이상 등록된 인물이다. 감독은 영화에만 저장되고 TV를 만든 사람은 creator라서,
     * 이 조건이 "영화 감독·출연자, TV 출연자"와 같다(ureka-docs PR #177 리뷰에서 recommend 담당이 확인).
     */
    fun keywordEligible(ids: Collection<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val credit = QContentCreditEntity.contentCreditEntity
        return query.select(credit.personId).distinct()
            .from(credit)
            .where(credit.personId.`in`(ids), credit.role.`in`("cast", "director"))
            .fetch()
            .toSet()
    }

    /**
     * 인물별 영화 연출작 수다. 감독 작품이 없는 인물은 결과에 없다.
     * 검색 함수(rag.search_contents_v3)가 후보로 쓰는 범위에 맞춰 검색 제외 작품과 성인물을 뺀다.
     * 검색 함수는 같은 시리즈에서 한 편만 남기므로, 같은 시리즈는 1편으로 센다(ureka-docs PR #205).
     */
    fun directedMovieCounts(ids: Collection<Long>): Map<Long, Int> {
        if (ids.isEmpty()) return emptyMap()
        val credit = QContentCreditEntity.contentCreditEntity
        return query.select(credit.personId, content.contentId, movie.collectionId)
            .from(credit)
            .join(content).on(content.contentId.eq(credit.contentId))
            .leftJoin(movie).on(movie.contentId.eq(content.contentId))
            .where(
                credit.personId.`in`(ids), credit.role.eq("director"),
                content.mediaType.eq("movie"), content.isSearchable.isTrue, content.isAdult.isFalse,
            )
            .fetch()
            .groupBy { it.get(credit.personId)!! }
            .mapValues { (_, rows) -> rows.distinctBy { it.get(movie.collectionId) ?: it.get(content.contentId) }.size }
    }

    fun personExists(id: Long): Boolean {
        val p = QPersonEntity.personEntity
        return query.selectOne().from(p).where(p.personId.eq(id)).fetchFirst() != null
    }

    fun contentsOfPerson(id: Long, limit: Int, offset: Long): List<ContentSummary> {
        val credit = QContentCreditEntity.contentCreditEntity
        val rows = summaryRows()
            .where(content.contentId.`in`(JPAExpressions.select(credit.contentId).from(credit).where(credit.personId.eq(id))))
            .orderBy(content.releaseYear.desc().nullsLast(), content.contentId.asc())
            .limit(limit.toLong())
            .offset(offset)
            .fetch()
        return toSummaries(rows)
    }

    fun watchProviders(contentIds: Collection<UUID>): Map<String, List<WatchProvider>> {
        if (contentIds.isEmpty()) return emptyMap()
        val availability = QContentOttAvailabilityEntity.contentOttAvailabilityEntity
        val provider = QOttProviderEntity.ottProviderEntity
        return query.select(availability.contentId, provider.ottProviderId, provider.code, provider.name, availability.isAvailable)
            .from(availability)
            .join(provider).on(provider.ottProviderId.eq(availability.ottProviderId))
            .where(availability.contentId.`in`(contentIds))
            .fetch()
            .groupBy({ it.get(availability.contentId)!!.toString() }) {
                WatchProvider(
                    it.get(provider.ottProviderId)!!.toString(), it.get(provider.code)!!,
                    it.get(provider.name)!!, it.get(availability.isAvailable)!!,
                )
            }
            // DB 정렬(collation)에 따라 한글 순서가 달라지지 않도록 앱에서 이름 가나다순, 같으면 ID순으로 정렬한다.
            .mapValues { (_, providers) -> providers.sortedWith(compareBy<WatchProvider>({ it.name }, { it.ottProviderId })) }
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

        /** TMDB 장르 번호의 한국어 이름이다(TMDB language=ko 기준). */
        val GENRE_NAMES_KO = mapOf(
            28 to "액션", 12 to "모험", 16 to "애니메이션", 35 to "코미디", 80 to "범죄", 99 to "다큐멘터리", 18 to "드라마",
            10751 to "가족", 14 to "판타지", 36 to "역사", 27 to "공포", 10402 to "음악", 9648 to "미스터리", 10749 to "로맨스",
            878 to "SF", 10770 to "TV 영화", 53 to "스릴러", 10752 to "전쟁", 37 to "서부", 10759 to "액션 & 어드벤처",
            10762 to "키즈", 10763 to "뉴스", 10764 to "리얼리티", 10765 to "SF & 판타지", 10766 to "연속극", 10767 to "토크",
            10768 to "전쟁 & 정치",
        )
    }
}

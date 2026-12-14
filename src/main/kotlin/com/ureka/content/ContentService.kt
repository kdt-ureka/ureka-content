package com.ureka.content

import com.ureka.common.Actor
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.Page
import com.ureka.common.Paging
import com.ureka.common.Requests
import com.ureka.common.Secrets
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

data class ContentCard(val content: ContentSummary, val watchProviders: List<WatchProvider>, val externalRating: Any? = null)
data class WatchLink(val contentId: String, val ottProviderId: String, val targetUrl: String)

@Service
class ContentService(
    private val contents: ContentRepository,
    private val counts: SearchCountRecorder,
    private val clock: Clock,
    private val publicQueries: PublicQueryLimit,
    private val ratings: MemberRatingRepository,
    private val preferences: MemberPreferenceRepository,
) {
    fun catalogs(): Catalogs {
        fun items(kind: String) = contents.options(kind).map { CatalogItem(it.first, it.second) }
        val contentTypes = contents.contentTypes()
        val availableTypes = contentTypes.filter { it.available }.map { it.contentTypeId }.toSet()
        return Catalogs(
            contentTypes = contentTypes,
            genres = contents.options("GENRE")
                .map { Genre(it.first, it.second, checkNotNull(it.third) { "장르 ${it.first}에 콘텐츠 유형이 없다" }) }
                .filter { it.contentTypeId in availableTypes },
            otts = contents.activeOtts(),
            eras = items("ERA"),
            countries = contents.countryOptions(),
            situations = items("SITUATION"),
            moods = items("MOOD"),
        )
    }

    fun detail(rawId: String): ContentDetail {
        val id = Requests.pathId(rawId)
        val summary = contents.summaries(listOf(id))[id.toString()] ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        val extras = contents.extras(id) ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        return ContentDetail(
            summary.contentId, summary.title, summary.originalTitle, summary.releaseYear, summary.contentTypeId, summary.genreIds,
            summary.runtimeMinutes, summary.description, summary.posterUrl, extras.backdropUrl, summary.certification,
            directors = contents.people(id, "director"),
            cast = contents.cast(id),
            watchProviders = contents.watchProviders(listOf(id))[id.toString()].orEmpty(),
            tagline = extras.tagline,
            genreNames = contents.genreNames(id),
            countryCodes = contents.countryCodes(id),
            voteAverage = extras.voteAverage,
            voteCount = extras.voteCount,
            numberOfSeasons = extras.numberOfSeasons,
            numberOfEpisodes = extras.numberOfEpisodes,
            creators = contents.people(id, "creator"),
            video = extras.video,
            situations = contents.situations(id),
        )
    }

    /**
     * 없는 작품이면 404다. 비슷한 작품이 없거나 조회가 시간 제한을 넘으면 빈 목록이다.
     * 작품이 있는지 보는 조회도 같은 표를 읽으므로 제한 안에서 함께 실행한다.
     */
    fun similar(rawId: String): SimilarContents {
        val id = Requests.pathId(rawId)
        return SimilarContents(
            publicQueries.within("similar-contents", emptyList()) {
                if (contents.summaries(listOf(id)).isEmpty()) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
                contents.similarContents(id, SIMILAR_LIMIT)
            },
        )
    }

    fun topContents(): TopContents =
        TopContents(
            publicQueries.within("top-contents", emptyList()) { contents.topContents(TOP_LIMIT) }
                .mapIndexed { index, summary -> TopContent(index + 1, summary) },
        )

    fun cards(rawIds: List<String>, rawProviderIds: List<String>): List<ContentCard> {
        if (rawIds.isEmpty()) throw ApiException.invalid("contentIds", "REQUIRED")
        if (rawIds.size > MAX_CARD_IDS) throw ApiException.invalid("contentIds", "TOO_MANY")
        val ids = rawIds.map { Requests.bodyId(it, "contentIds") }
        val providerIds = rawProviderIds.map { Requests.bodyId(it, "ottProviderIds").toString() }.toSet()
        val summaries = contents.summaries(ids)
        val providers = contents.watchProviders(summaries.keys.map(UUID::fromString))
        return ids.mapNotNull { id ->
            summaries[id.toString()]?.let { summary ->
                val available = providers[id.toString()].orEmpty()
                ContentCard(summary, if (providerIds.isEmpty()) available else available.filter { it.ottProviderId in providerIds })
            }
        }
    }

    fun watchLink(rawContentId: String, rawProviderId: String): WatchLink {
        val contentId = Requests.pathId(rawContentId)
        val providerId = Requests.pathId(rawProviderId)
        val url = contents.availableLink(contentId, providerId) ?: throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        return WatchLink(contentId.toString(), providerId.toString(), url)
    }

    /** 없는 인물 ID는 결과에서 뺀다(INT-CONTENT-002와 같은 방식). 순서는 요청한 순서다. */
    fun people(rawIds: List<String>): List<PersonName> {
        if (rawIds.isEmpty()) throw ApiException.invalid("personIds", "REQUIRED")
        if (rawIds.size > MAX_PERSON_IDS) throw ApiException.invalid("personIds", "TOO_MANY")
        val ids = rawIds.map { it.toLongOrNull()?.takeIf { id -> id > 0 } ?: throw ApiException.invalid("personIds", "INVALID_FORMAT") }.distinct()
        val names = contents.persons(ids)
        val eligible = contents.keywordEligible(ids)
        val directed = contents.directedMovieCounts(ids)
        return ids.mapNotNull { id -> names[id.toString()]?.let { PersonName(it.personId, it.name, id in eligible, directed[id] ?: 0) } }
    }

    fun personContents(rawId: String, limit: String?, cursor: String?): Page<ContentSummary> {
        val id = Requests.personId(rawId)
        val paging = Paging.of(limit, cursor, "people:$id:contents")
        if (!contents.personExists(id)) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        return paging.page(contents.contentsOfPerson(id, paging.limit + 1, paging.offset))
    }

    fun search(rawQuery: String?, type: String?, limit: String?, cursor: String?): Page<SearchHit> {
        val query = Requests.text(rawQuery, "q", MAX_QUERY)
        val kinds = when (type ?: "all") {
            "all" -> listOf("content", "actor", "director")
            "content", "actor", "director" -> listOf(type!!)
            else -> throw ApiException.invalid("type", "INVALID_VALUE")
        }
        val paging = Paging.of(limit, cursor, "search:${kinds.joinToString(",")}:$query")
        val page = paging.page(contents.search(query, kinds, paging.limit + 1, paging.offset))
        val summaries = contents.summaries(page.items.filter { it.kind == "content" }.map { UUID.fromString(it.id) })
        val persons = contents.persons(page.items.filter { it.kind != "content" }.mapNotNull { it.id.toLongOrNull() })
        // ID를 읽은 뒤 삭제된 행은 빼고, 커서는 원래 행 기준으로 유지한다.
        val hits = page.items.mapNotNull { row ->
            if (row.kind == "content") summaries[row.id]?.let { ContentHit(row.id, it.title) }
            else persons[row.id]?.let { PersonHit(row.kind.uppercase(), row.id, it.name) }
        }
        // 화면이 작품을 찾으려고 부르는 유형별 검색과, 같은 검색의 다음 페이지(커서 요청)는 세지 않는다.
        if ((type ?: "all") == "all" && cursor == null) counts.record(query)
        return Page(hits, page.nextCursor)
    }

    fun popularSearches(): PopularSearches {
        val now = clock.instant()
        val queries = contents.popularSearches(now.atZone(KST).toLocalDate(), POPULAR_LIMIT)
        return PopularSearches(queries.mapIndexed { index, query -> PopularSearch(index + 1, query) }, now)
    }

    fun recent(actor: Actor): List<RecentSearch> = contents.recent(Requests.member(actor))

    @Transactional
    fun addRecent(actor: Actor, rawQuery: String?): List<RecentSearch> {
        val userId = Requests.member(actor)
        // 동시에 저장하면 서로의 새 행을 못 봐서 3개 제한이 깨진다. 사용자별로 줄을 세운다.
        contents.lock("recent:$userId")
        contents.saveRecent(Secrets.uuidV7(), userId, Requests.text(rawQuery, "query", MAX_QUERY), clock.instant())
        return contents.recent(userId)
    }

    fun deleteRecent(actor: Actor, rawId: String) {
        if (contents.deleteRecent(Requests.member(actor), Requests.pathId(rawId)) == 0) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
    }

    fun clearRecent(actor: Actor) = contents.deleteAllRecent(Requests.member(actor))

    /** 없는 주체여도 204다. 탈퇴 전파가 재시도해도 같은 결과가 되어야 한다. */
    fun deleteActor(actorId: UUID) = contents.deleteAllRecent(actorId)

    /**
     * INT-USER-001. 탈퇴·비회원 만료로 이 서비스의 사용자 데이터를 지운다.
     * 같은 요청 ID로 다시 불러도 결과가 같다. 지울 게 없어도 성공이다.
     */
    @Transactional
    fun cleanupSubject(cleanupRequestId: String, subjectKind: String?, subjectId: String?) {
        val requestId = Requests.pathId(cleanupRequestId)
        val kind = subjectKind?.takeIf { it in SUBJECT_KINDS } ?: throw ApiException.invalid("subjectKind", "INVALID_VALUE")
        val subject = Requests.bodyId(subjectId, "subjectId")
        // 별점 저장과 같은 줄에 선다. 저장이 차단 여부를 확인한 뒤에 정리가 끼어들면 지운 별점이 다시 생긴다.
        if (kind == MEMBER) ratings.lockMember(subject)
        if (contents.completedCleanup(kind, subject) == requestId) return
        val now = clock.instant()
        contents.blockSubject(requestId, kind, subject, now)
        contents.deleteAllRecent(subject)
        // 별점의 user_id는 회원 ID다. 비회원 정리로는 지우지 않는다.
        if (kind == MEMBER) {
            ratings.deleteAll(subject)
            preferences.deleteAll(subject)
        }
        contents.completeCleanup(kind, subject, now)
    }

    private companion object {
        const val MEMBER = "MEMBER"
        val SUBJECT_KINDS = setOf(MEMBER, "GUEST")
        const val MAX_QUERY = 100
        const val MAX_CARD_IDS = 20
        const val MAX_PERSON_IDS = 20
        const val POPULAR_LIMIT = 10
        const val TOP_LIMIT = 10
        const val SIMILAR_LIMIT = 6
    }
}

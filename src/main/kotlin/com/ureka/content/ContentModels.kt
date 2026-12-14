package com.ureka.content

import java.time.Instant
import java.time.ZoneId

val KST: ZoneId = ZoneId.of("Asia/Seoul")

data class CatalogItem(val id: String, val label: String)
data class ContentTypeOption(val contentTypeId: String, val name: String, val available: Boolean)
data class Genre(val id: String, val label: String, val contentTypeId: String)
data class OttOption(val ottProviderId: String, val label: String)
data class CountryOption(val code: String, val label: String)
data class Catalogs(
    val contentTypes: List<ContentTypeOption>,
    val genres: List<Genre>,
    val otts: List<OttOption>,
    val eras: List<CatalogItem>,
    val countries: List<CountryOption>,
    val situations: List<CatalogItem>,
    val moods: List<CatalogItem>,
)

data class ContentSummary(
    val contentId: String,
    val title: String,
    val originalTitle: String?,
    val releaseYear: Int?,
    val contentTypeId: String,
    val genreIds: List<String>,
    val runtimeMinutes: Int?,
    val description: String?,
    val posterUrl: String?,
    val certification: String?,
)

data class Person(val personId: String, val name: String)

/**
 * INT-CONTENT-006의 응답 항목. keywordEligible은 검색이 이름으로 찾을 수 있는 인물(영화 감독·출연자, TV 출연자)인지다.
 * directedMovieCount는 검색할 수 있는 영화 연출작 수이고, 같은 시리즈는 1편으로 센다. 없으면 0이다.
 */
data class PersonName(val personId: String, val name: String, val keywordEligible: Boolean, val directedMovieCount: Int)

/** 출연진 한 명. 배역과 사진은 수집된 작품에만 있다. */
data class CastMember(
    val personId: String,
    val name: String,
    val characterName: String?,
    val profileUrl: String?,
    val isMajorCast: Boolean,
)

/** 작품의 대표 영상(예고편 → 티저 → 클립 순으로 고른 1개). site가 YouTube면 key로 바로 재생한다. */
data class ContentVideo(val site: String, val key: String, val name: String, val type: String, val url: String)

/** 상세에만 쓰는 부가 정보다. 요약(ContentSummary)에는 넣지 않는다. */
data class ContentExtras(
    val backdropUrl: String?,
    val tagline: String?,
    val voteAverage: Double?,
    val voteCount: Int?,
    val numberOfSeasons: Int?,
    val numberOfEpisodes: Int?,
    val video: ContentVideo?,
)
data class WatchProvider(val ottProviderId: String, val code: String, val name: String, val available: Boolean)

data class ContentDetail(
    val contentId: String,
    val title: String,
    val originalTitle: String?,
    val releaseYear: Int?,
    val contentTypeId: String,
    val genreIds: List<String>,
    val runtimeMinutes: Int?,
    val description: String?,
    val posterUrl: String?,
    val backdropUrl: String?,
    val certification: String?,
    val directors: List<Person>,
    val cast: List<CastMember>,
    val watchProviders: List<WatchProvider>,
    val tagline: String?,
    /** TMDB 장르 이름 전체다. genreIds는 화면 선택지에 있는 장르만 담는다. */
    val genreNames: List<String>,
    /** 제작 국가 코드(ISO 3166-1). 나라 이름은 화면이 만든다. */
    val countryCodes: List<String>,
    /** 수집한 외부 평점(10점 만점). 투표가 없으면 둘 다 null이다. */
    val voteAverage: Double?,
    val voteCount: Int?,
    val numberOfSeasons: Int?,
    val numberOfEpisodes: Int?,
    val creators: List<Person>,
    val video: ContentVideo?,
    /** 그 작품을 보기 좋은 상황 문장. AI가 미리 만든 값이며, 몇 개를 보여 줄지는 화면이 정한다. 없으면 빈 배열이다. */
    val situations: List<String>,
)

/** type으로 구분하는 합집합이다. 분기마다 클래스를 나눠 다른 분기의 키가 응답에 나가지 않게 한다. */
sealed interface SearchHit {
    val type: String
    val id: String
}

data class ContentHit(override val id: String, val title: String) : SearchHit {
    override val type: String = "CONTENT"
}

data class PersonHit(override val type: String, override val id: String, val name: String) : SearchHit
data class RecentSearch(val recentSearchId: String, val query: String, val searchedAt: Instant)
data class PopularSearch(val rank: Int, val query: String)
data class TopContent(val rank: Int, val content: ContentSummary)
data class TopContents(val items: List<TopContent>)
data class SimilarContents(val items: List<ContentSummary>)
data class PopularSearches(val items: List<PopularSearch>, val updatedAt: Instant)

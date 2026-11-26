package com.ureka.content

import java.time.Instant
import java.time.ZoneId

val KST: ZoneId = ZoneId.of("Asia/Seoul")

data class CatalogItem(val id: String, val label: String)
data class ContentTypeOption(val contentTypeId: String, val name: String, val available: Boolean)
data class Genre(val id: String, val label: String, val contentTypeId: String)
data class OttOption(val ottProviderId: String, val label: String)
data class Catalogs(
    val contentTypes: List<ContentTypeOption>,
    val genres: List<Genre>,
    val otts: List<OttOption>,
    val eras: List<CatalogItem>,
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
    val cast: List<Person>,
    val watchProviders: List<WatchProvider>,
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
data class PopularSearches(val items: List<PopularSearch>, val updatedAt: Instant)

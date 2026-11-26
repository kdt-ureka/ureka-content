package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/** API-CONTENT-011 · 비슷한 작품. 임시 기준은 TMDB 장르가 많이 겹치는 순, 같으면 인기도 순이다. */
class SimilarContentsApiTest : IntegrationTest() {
    private fun similar(id: UUID) = call("GET", "/api/content/v1/contents/$id/similar")

    private fun titles(id: UUID) = similar(id).data.path("items").toList().map { it.path("title").asText() }

    private fun withGenres(n: Int, title: String, popularity: Double, vararg genres: Int): UUID {
        val contentId = id(n)
        content(contentId, title)
        jdbc.update("update catalog.contents set popularity = ? where content_id = ?", popularity, contentId)
        genres.forEach { jdbc.update("insert into catalog.content_genres values (?, ?)", contentId, it) }
        return contentId
    }

    @Test
    fun `장르가 겹치는 다른 작품을 돌려주고 토큰 없이 열린다`() {
        // 기생충은 18·53, 살인의 추억은 53이다. 장르가 없는 작품은 나오지 않는다.
        val result = similar(parasite)
        assertEquals(200, result.status)
        assertEquals(listOf("살인의 추억"), titles(parasite))
    }

    @Test
    fun `항목은 작품 요약의 키만 가진다`() {
        val item = similar(parasite).data.path("items").get(0)
        assertEquals(
            setOf(
                "contentId", "title", "originalTitle", "releaseYear", "contentTypeId", "genreIds", "runtimeMinutes", "description",
                "posterUrl", "certification",
            ),
            item.fieldNames().asSequence().toSet(),
        )
    }

    @Test
    fun `장르가 더 많이 겹치는 작품이 먼저고 같으면 인기도 순이다`() {
        withGenres(13, "둘 다 겹침", 1.0, 18, 53)
        withGenres(14, "하나 겹침 인기", 99.0, 18)
        assertEquals(listOf("둘 다 겹침", "하나 겹침 인기", "살인의 추억"), titles(parasite))
    }

    @Test
    fun `자기 자신과 검색에서 제외한 작품은 넣지 않는다`() {
        val hidden = withGenres(13, "숨긴 작품", 999.0, 18, 53)
        // DB 제약(contents_search_flags)상 숨긴 작품은 검색 대상(is_searchable)일 수 없다.
        jdbc.update("update catalog.contents set is_searchable = false, search_excluded_at = now(), manual_hidden = true where content_id = ?", hidden)
        assertEquals(listOf("살인의 추억"), titles(parasite))
    }

    @Test
    fun `성인물은 장르가 겹쳐도 넣지 않는다`() {
        val adult = withGenres(13, "성인물", 999.0, 18, 53)
        jdbc.update("update catalog.contents set is_adult = true where content_id = ?", adult)
        assertEquals(listOf("살인의 추억"), titles(parasite))
    }

    @Test
    fun `최대 6편까지만 돌려준다`() {
        (13..20).forEach { withGenres(it, "작품 $it", it.toDouble(), 18) }
        assertEquals(6, similar(parasite).data.path("items").size())
    }

    @Test
    fun `장르가 없는 작품은 빈 배열이다`() {
        val result = similar(noRuntime)
        assertEquals(200, result.status)
        assertEquals(0, result.data.path("items").size())
    }

    @Test
    fun `없는 작품은 404다`() {
        assertEquals(404, similar(id(999)).status)
    }
}

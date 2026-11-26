package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** API-CONTENT-010 · 홈 인기 TOP 10. 임시 기준은 수집한 인기도(popularity)가 높은 순이다. */
class TopContentsApiTest : IntegrationTest() {
    private fun popularity(contentId: java.util.UUID, value: Double) =
        jdbc.update("update catalog.contents set popularity = ? where content_id = ?", value, contentId)

    private fun top() = call("GET", "/api/content/v1/top-contents")

    private fun titles() = top().data.path("items").toList().map { it.path("content").path("title").asText() }

    @Test
    fun `인기도가 높은 순으로 순위를 붙여 돌려주고 토큰 없이 열린다`() {
        popularity(memories, 90.0)
        popularity(parasite, 50.0)
        popularity(noRuntime, 10.0)
        val result = top()
        assertEquals(200, result.status)
        val items = result.data.path("items").toList()
        assertEquals(listOf("살인의 추억", "기생충", "러닝타임 없는 작품"), items.map { it.path("content").path("title").asText() })
        assertEquals(listOf(1, 2, 3), items.map { it.path("rank").asInt() })
    }

    @Test
    fun `항목은 순위와 작품 요약의 키만 가진다`() {
        popularity(parasite, 50.0)
        jdbc.update("update catalog.contents set poster_path = '/parasite.jpg' where content_id = ?", parasite)
        val item = top().data.path("items").get(0)
        assertEquals(setOf("rank", "content"), item.fieldNames().asSequence().toSet())
        val content = item.path("content")
        assertEquals(
            setOf(
                "contentId", "title", "originalTitle", "releaseYear", "contentTypeId", "genreIds", "runtimeMinutes", "description",
                "posterUrl", "certification",
            ),
            content.fieldNames().asSequence().toSet(),
        )
        assertEquals(parasite.toString(), content.path("contentId").asText())
        assertEquals(2019, content.path("releaseYear").asInt())
        assertEquals("https://image.tmdb.org/t/p/w500/parasite.jpg", content.path("posterUrl").asText())
    }

    @Test
    fun `성인물은 인기도가 높아도 넣지 않는다`() {
        popularity(parasite, 999.0)
        jdbc.update("update catalog.contents set is_adult = true where content_id = ?", parasite)
        assertEquals(listOf("살인의 추억", "러닝타임 없는 작품"), titles())
    }

    @Test
    fun `인기도가 같으면 작품 ID 순이다`() {
        assertEquals(listOf("기생충", "살인의 추억", "러닝타임 없는 작품"), titles())
    }

    @Test
    fun `검색에서 제외한 작품은 순위에 넣지 않는다`() {
        content(id(13), "검색 꺼진 작품")
        content(id(14), "직접 숨긴 작품")
        content(id(15), "정책 제외 작품")
        listOf(id(13), id(14), id(15)).forEach { popularity(it, 999.0) }
        // DB 제약(contents_search_flags)상 숨김·정책 제외 작품은 검색 대상(is_searchable)일 수 없다.
        val off = "update catalog.contents set is_searchable = false, search_excluded_at = now()"
        jdbc.update("$off where content_id = ?", id(13))
        jdbc.update("$off, manual_hidden = true where content_id = ?", id(14))
        jdbc.update("$off, policy_excluded = true where content_id = ?", id(15))
        assertEquals(listOf("기생충", "살인의 추억", "러닝타임 없는 작품"), titles())
    }

    @Test
    fun `작품이 많아도 10편까지만 돌려준다`() {
        (1..12).forEach { n ->
            content(id(100 + n), "인기작 $n")
            popularity(id(100 + n), 1000.0 - n)
        }
        val items = top().data.path("items").toList()
        assertEquals(10, items.size)
        assertEquals("인기작 1", items.first().path("content").path("title").asText())
        assertEquals("인기작 10", items.last().path("content").path("title").asText())
        assertEquals(10, items.last().path("rank").asInt())
    }

    @Test
    fun `작품이 없으면 200과 빈 목록이다`() {
        jdbc.execute("TRUNCATE catalog.contents CASCADE")
        val result = top()
        assertEquals(200, result.status)
        assertEquals(0, result.data.path("items").size())
    }
}

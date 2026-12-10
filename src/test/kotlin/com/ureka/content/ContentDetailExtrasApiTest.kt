package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** API-CONTENT-002 · 작품 상세의 부가 정보. DB에 수집돼 있는 값을 그대로 내려주고, 없으면 비운다. */
class ContentDetailExtrasApiTest : IntegrationTest() {
    private fun detail(id: UUID): JsonNode = call("GET", "/api/content/v1/contents/$id").data.path("content")

    @Test
    fun `대표 영상이 있으면 사이트와 키와 주소를 돌려준다`() {
        jdbc.update(
            "update catalog.contents set video_key = 'abc123', video_name = '메인 예고편', video_type = 'Trailer', video_site = 'YouTube', " +
                "video_official = true, video_language = 'ko', video_published_at = now(), video_url = 'https://www.youtube.com/watch?v=abc123' " +
                "where content_id = ?",
            parasite,
        )
        val video = detail(parasite).path("video")
        assertEquals(setOf("site", "key", "name", "type", "url"), video.fieldNames().asSequence().toSet())
        assertEquals("YouTube", video.path("site").asText())
        assertEquals("abc123", video.path("key").asText())
        assertEquals("Trailer", video.path("type").asText())
        assertEquals("https://www.youtube.com/watch?v=abc123", video.path("url").asText())
    }

    @Test
    fun `대표 영상이 없으면 video는 null이다`() {
        val content = detail(parasite)
        assertTrue(content.has("video"))
        assertTrue(content.path("video").isNull)
    }

    @Test
    fun `출연진은 배역과 사진과 주요 출연 여부를 돌려준다`() {
        jdbc.update("update catalog.people set profile_path = '/song.jpg' where person_id = ?", songKangHo)
        jdbc.update(
            "update catalog.content_credits set character_name = '기택', is_major_cast = true where content_id = ? and person_id = ? and role = 'cast'",
            parasite, songKangHo,
        )
        val cast = detail(parasite).path("cast").get(0)
        assertEquals("송강호", cast.path("name").asText())
        assertEquals("기택", cast.path("characterName").asText())
        assertEquals("https://image.tmdb.org/t/p/w185/song.jpg", cast.path("profileUrl").asText())
        assertTrue(cast.path("isMajorCast").asBoolean())
    }

    @Test
    fun `배역과 사진이 없는 출연진은 그 칸만 null이다`() {
        val cast = detail(parasite).path("cast").get(0)
        assertEquals("송강호", cast.path("name").asText())
        assertTrue(cast.path("characterName").isNull)
        assertTrue(cast.path("profileUrl").isNull)
        assertFalse(cast.path("isMajorCast").asBoolean())
    }

    @Test
    fun `장르 이름은 화면 선택지에 없는 장르까지 한국어로 돌려준다`() {
        // 80(범죄)은 화면 선택지와 다리를 놓지 않았다. genreIds에는 빠지고 genreNames에는 나와야 한다.
        jdbc.update("insert into catalog.content_genres values (?, 80)", parasite)
        val content = detail(parasite)
        assertEquals(listOf("드라마", "스릴러", "범죄"), content.path("genreNames").toList().map { it.asText() })
        assertEquals(2, content.path("genreIds").size())
    }

    @Test
    fun `장르가 없는 작품의 장르 이름은 빈 배열이다`() {
        assertEquals(0, detail(noRuntime).path("genreNames").size())
    }

    @Test
    fun `한 줄 소개와 제작 국가를 돌려준다`() {
        jdbc.update("update catalog.contents set tagline = '행복은 나눌수록 커지잖아요' where content_id = ?", parasite)
        jdbc.update("insert into catalog.countries (country_code) values ('KR') on conflict do nothing")
        jdbc.update("insert into catalog.content_countries (content_id, country_code) values (?, 'KR')", parasite)
        val content = detail(parasite)
        assertEquals("행복은 나눌수록 커지잖아요", content.path("tagline").asText())
        assertEquals(listOf("KR"), content.path("countryCodes").toList().map { it.asText() })
    }

    @Test
    fun `한 줄 소개와 제작 국가가 없으면 null과 빈 배열이다`() {
        val content = detail(parasite)
        assertTrue(content.path("tagline").isNull)
        assertEquals(0, content.path("countryCodes").size())
    }

    @Test
    fun `평점은 투표가 있을 때만 돌려준다`() {
        jdbc.update("update catalog.contents set vote_average = 8.5, vote_count = 1200 where content_id = ?", parasite)
        jdbc.update("update catalog.contents set vote_average = 7.0, vote_count = 0 where content_id = ?", memories)
        val voted = detail(parasite)
        assertEquals(8.5, voted.path("voteAverage").asDouble())
        assertEquals(1200, voted.path("voteCount").asInt())
        val unvoted = detail(memories)
        assertTrue(unvoted.path("voteAverage").isNull)
        assertTrue(unvoted.path("voteCount").isNull)
    }

    @Test
    fun `TV는 시즌 수와 회차 수와 관람등급과 제작자를 돌려준다`() {
        val series = id(20)
        jdbc.update("insert into catalog.preference_options (option_id, kind, code, label, sort_order) values (?, 'CONTENT_TYPE', 'tv', 'TV', 1)", id(7))
        jdbc.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, media_type, fetched_at_utc, is_searchable, search_excluded_at) " +
                "values (?, 'tv', '오징어 게임', 'Squid Game', '설명', 'tv', now(), true, null)",
            series,
        )
        jdbc.update(
            "insert into catalog.tv_series_details (content_id, media_type, number_of_seasons, number_of_episodes, certification_normalized) values (?, 'tv', 2, 16, '19')",
            series,
        )
        jdbc.update("insert into catalog.people (person_id, name) values (900003, '황동혁')")
        jdbc.update("insert into catalog.content_credits (content_id, person_id, role) values (?, 900003, 'creator')", series)
        val content = detail(series)
        assertEquals(2, content.path("numberOfSeasons").asInt())
        assertEquals(16, content.path("numberOfEpisodes").asInt())
        assertEquals("19", content.path("certification").asText())
        assertTrue(content.path("runtimeMinutes").isNull)
        assertEquals("황동혁", content.path("creators").get(0).path("name").asText())
    }

    /** 검색 문서 한 판을 넣는다. 실패한 판은 표의 CHECK 때문에 실패 사유가 있어야 하고, 생성이 끝난 판은 생성 시각이 있어야 한다. */
    private fun document(content: UUID, version: Int, status: String, vararg situations: String) {
        jdbc.update(
            "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, " +
                "generation_status, failure_reason, generated_at, situations) " +
                "values (?, ?, 'title', repeat('a', 64), repeat('b', 64), ?, " +
                "case when ? = 'failed' then 'test' end, case when ? = 'completed' then now() end, ?::text[])",
            content, version, status, status, status, "{" + situations.joinToString(",") { "\"$it\"" } + "}",
        )
    }

    private fun situations(id: UUID): List<String> = detail(id).path("situations").toList().map { it.asText() }

    @Test
    fun `보기 좋은 상황은 저장된 값을 순서대로 모두 돌려준다`() {
        document(parasite, 1, "completed", "가족과 함께 볼 때", "반전이 있는 영화가 당길 때", "비 오는 밤")
        assertEquals(listOf("가족과 함께 볼 때", "반전이 있는 영화가 당길 때", "비 오는 밤"), situations(parasite))
    }

    @Test
    fun `보기 좋은 상황의 NULL 원소는 건너뛰고 나머지는 저장된 순서대로 돌려준다`() {
        document(parasite, 1, "completed")
        jdbc.update(
            "update rag.content_search_documents set situations = array[null, '비 오는 밤', null, '가족과 함께 볼 때', null]::text[] " +
                "where content_id = ?",
            parasite,
        )
        assertEquals(listOf("비 오는 밤", "가족과 함께 볼 때"), situations(parasite))
    }

    @Test
    fun `보기 좋은 상황의 원소가 모두 NULL이면 빈 배열이다`() {
        document(parasite, 1, "completed")
        jdbc.update("update rag.content_search_documents set situations = array[null, null]::text[] where content_id = ?", parasite)
        val content = detail(parasite)
        assertTrue(content.path("situations").isArray)
        assertEquals(0, content.path("situations").size())
    }

    @Test
    fun `판이 여럿이면 생성이 끝난 가장 최신 판의 값을 돌려준다`() {
        document(parasite, 1, "completed", "첫 판")
        document(parasite, 2, "completed", "둘째 판")
        document(parasite, 3, "processing", "생성 중인 판")
        document(parasite, 4, "failed", "실패한 판")
        document(parasite, 5, "pending", "기다리는 판")
        assertEquals(listOf("둘째 판"), situations(parasite))
    }

    @Test
    fun `생성이 끝난 문서가 없으면 보기 좋은 상황은 null이 아니라 빈 배열이다`() {
        document(parasite, 1, "pending", "기다리는 판")
        document(memories, 1, "completed")
        listOf(parasite, memories, noRuntime).forEach { id ->
            val content = detail(id)
            assertTrue(content.path("situations").isArray, "$id")
            assertEquals(0, content.path("situations").size(), "$id")
        }
    }

    @Test
    fun `영화는 시즌 수와 회차 수가 null이고 제작자는 빈 배열이다`() {
        val content = detail(parasite)
        assertTrue(content.path("numberOfSeasons").isNull)
        assertTrue(content.path("numberOfEpisodes").isNull)
        assertEquals(0, content.path("creators").size())
    }
}

package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CatalogAndContentApiTest : IntegrationTest() {
    private fun keys(node: com.fasterxml.jackson.databind.JsonNode) = node.fieldNames().asSequence().toSet()

    private fun addContentType(id: java.util.UUID, code: String, active: Boolean, available: Boolean, order: Int) = jdbc.update(
        "insert into catalog.preference_options (option_id, kind, code, label, sort_order, is_active, is_available) values (?, 'CONTENT_TYPE', ?, ?, ?, ?, ?)",
        id, code, code, order, active, available,
    )

    private fun addGenre(id: java.util.UUID, code: String, parent: java.util.UUID) = jdbc.update(
        "insert into catalog.preference_options (option_id, kind, code, label, parent_option_id) values (?, 'GENRE', ?, ?, ?)", id, code, code, parent,
    )

    @Test
    fun `카탈로그는 활성 선택지만 정렬해 돌려주고 미제공 항목은 빈 배열이다`() {
        val data = call("GET", "/api/content/v1/catalogs").data
        assertEquals(listOf("드라마", "스릴러"), data.path("genres").toList().map { it.path("label").asText() })
        assertEquals(movie.toString(), data.path("genres").get(0).path("contentTypeId").asText())
        assertEquals(2, data.path("otts").size())
        assertEquals(1, data.path("contentTypes").size())
        assertEquals(0, data.path("eras").size())
        assertEquals(0, data.path("countries").size())
    }

    private fun addCountry(n: Int, code: String, label: String, order: Int, active: Boolean = true) = jdbc.update(
        "insert into catalog.preference_options (option_id, kind, code, label, sort_order, is_active) values (?, 'COUNTRY', ?, ?, ?, ?)",
        id(n), code, label, order, active,
    )

    @Test
    fun `선호 국가는 활성 선택지만 화면 순서대로 코드와 이름으로 돌려준다`() {
        // 넣는 순서와 코드 순서를 화면 순서와 다르게 둬서, 정렬 기준이 sort_order임을 확인한다.
        addCountry(70, "US", "미국", 2)
        addCountry(71, "KR", "한국", 1)
        addCountry(72, "HK", "홍콩", 3)
        addCountry(73, "JP", "일본", 4, active = false)
        val countries = call("GET", "/api/content/v1/catalogs").data.path("countries").toList()
        assertEquals(listOf("KR", "US", "HK"), countries.map { it.path("code").asText() })
        assertEquals(listOf("한국", "미국", "홍콩"), countries.map { it.path("label").asText() })
        assertTrue(countries.all { keys(it) == setOf("code", "label") })
    }

    @Test
    fun `카탈로그 항목은 명세의 키만 가진다`() {
        jdbc.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'ERA', 'e', '2000년대')", id(60))
        val data = call("GET", "/api/content/v1/catalogs").data
        val type = data.path("contentTypes").get(0)
        assertEquals(setOf("contentTypeId", "name", "available"), keys(type))
        assertEquals(movie.toString(), type.path("contentTypeId").asText())
        assertEquals("영화", type.path("name").asText())
        assertTrue(type.path("available").asBoolean())
        assertEquals(setOf("id", "label", "contentTypeId"), keys(data.path("genres").get(0)))
        assertEquals(setOf("ottProviderId", "label"), keys(data.path("otts").get(0)))
        assertEquals("넷플릭스", data.path("otts").get(0).path("label").asText())
        assertEquals(setOf("id", "label"), keys(data.path("eras").get(0)))
    }

    @Test
    fun `준비 중 유형은 available false로 보이고 그 장르는 나오지 않는다`() {
        addContentType(id(61), "series", active = true, available = false, order = 1)
        addGenre(id(62), "sitcom", id(61))
        val data = call("GET", "/api/content/v1/catalogs").data
        val series = data.path("contentTypes").toList().single { it.path("contentTypeId").asText() == id(61).toString() }
        assertFalse(series.path("available").asBoolean())
        assertFalse(data.path("genres").toList().any { it.path("id").asText() == id(62).toString() })
    }

    @Test
    fun `비활성 유형은 available이어도 유형과 장르 모두 나오지 않는다`() {
        addContentType(id(63), "short", active = false, available = true, order = 1)
        addGenre(id(64), "clip", id(63))
        val data = call("GET", "/api/content/v1/catalogs").data
        assertEquals(listOf(movie.toString()), data.path("contentTypes").toList().map { it.path("contentTypeId").asText() })
        assertFalse(data.path("genres").toList().any { it.path("id").asText() == id(64).toString() })
    }

    @Test
    fun `작품 상세는 명세의 필드만 돌려준다`() {
        jdbc.update("update catalog.contents set original_title = 'Parasite' where content_id = ?", parasite)
        jdbc.update("update catalog.movie_details set certification_kr_normalized = '15' where content_id = ?", parasite)
        val content = call("GET", "/api/content/v1/contents/$parasite").data.path("content")
        assertEquals(
            setOf(
                "contentId", "title", "originalTitle", "releaseYear", "contentTypeId", "genreIds", "runtimeMinutes", "description",
                "posterUrl", "backdropUrl", "certification", "directors", "cast", "watchProviders",
                "tagline", "genreNames", "countryCodes", "voteAverage", "voteCount", "numberOfSeasons", "numberOfEpisodes",
                "creators", "video", "situations",
            ),
            keys(content),
        )
        assertEquals("기생충", content.path("title").asText())
        assertEquals("Parasite", content.path("originalTitle").asText())
        assertEquals("15", content.path("certification").asText())
        assertEquals(132, content.path("runtimeMinutes").asInt())
        assertEquals(movie.toString(), content.path("contentTypeId").asText())
        assertEquals(setOf(drama.toString(), thriller.toString()), content.path("genreIds").toList().map { it.asText() }.toSet())
        assertEquals(2019, content.path("releaseYear").asInt())
        assertEquals(setOf("personId", "name", "characterName", "profileUrl", "isMajorCast"), keys(content.path("cast").get(0)))
        assertEquals("송강호", content.path("cast").get(0).path("name").asText())
        assertEquals(setOf("personId", "name"), keys(content.path("directors").get(0)))
        assertEquals("봉준호", content.path("directors").get(0).path("name").asText())
        assertEquals(setOf("ottProviderId", "code", "name", "available"), keys(content.path("watchProviders").get(0)))
        assertEquals(2, content.path("watchProviders").size())
    }

    /** 옵션 하나가 TMDB 장르 둘과 묶이고 작품이 그 둘을 모두 가지면 genreIds에 옵션이 두 번 나오면 안 된다. */
    @Test
    fun `genreIds는 옵션이 TMDB 장르 여러 개와 묶여도 중복되지 않는다`() {
        jdbc.update("insert into catalog.preference_option_genres (option_id, genre_id) values (?, 99)", drama)
        jdbc.update("insert into catalog.content_genres values (?, 99)", parasite)
        val content = call("GET", "/api/content/v1/contents/$parasite").data.path("content")
        val genreIds = content.path("genreIds").toList().map { it.asText() }
        assertEquals(setOf(drama.toString(), thriller.toString()), genreIds.toSet())
        assertEquals(2, genreIds.size, "같은 옵션이 중복으로 나왔습니다: $genreIds")
    }

    @Test
    fun `값이 없는 상세 필드는 null로 유지한다`() {
        val content = call("GET", "/api/content/v1/contents/$noRuntime").data.path("content")
        for (field in listOf("runtimeMinutes", "releaseYear", "certification")) {
            assertTrue(content.has(field), field)
            assertTrue(content.path(field).isNull, field)
        }
        // originalTitle은 ERD v1.0에서 필수라 원어 제목이 없으면 제목과 같은 값이 온다.
        assertEquals("러닝타임 없는 작품", content.path("originalTitle").asText())
    }

    @Test
    fun `배경 그림 경로가 있으면 전체 주소로, 없으면 null로 돌려준다`() {
        jdbc.update("update catalog.contents set backdrop_path = '/parasite-backdrop.jpg' where content_id = ?", parasite)
        val withBackdrop = call("GET", "/api/content/v1/contents/$parasite").data.path("content")
        assertEquals("https://image.tmdb.org/t/p/w1280/parasite-backdrop.jpg", withBackdrop.path("backdropUrl").asText())
        val without = call("GET", "/api/content/v1/contents/$memories").data.path("content")
        assertTrue(without.has("backdropUrl"))
        assertTrue(without.path("backdropUrl").isNull)
    }

    /** 적재 데이터는 공개일(initial_release_date)만 채우고 옛 release_year 칸은 비워 둔다. */
    @Test
    fun `개봉 연도는 공개일에서 먼저 읽고 공개일이 없으면 옛 연도 칸을 쓴다`() {
        jdbc.update("update catalog.contents set release_year = null, initial_release_date = date '2019-05-30' where content_id = ?", parasite)
        assertEquals(2019, call("GET", "/api/content/v1/contents/$parasite").data.path("content").path("releaseYear").asInt())
        jdbc.update("update catalog.contents set release_year = 2003, initial_release_date = null where content_id = ?", memories)
        assertEquals(2003, call("GET", "/api/content/v1/contents/$memories").data.path("content").path("releaseYear").asInt())
    }

    @Test
    fun `인물별 작품 요약에 개봉 연도가 있고 시청처에 로고용 코드가 있다`() {
        val summary = call("GET", "/api/content/v1/people/$songKangHo/contents").data.path("items").get(0)
        assertEquals(2019, summary.path("releaseYear").asInt())
        val providers = call("GET", "/api/content/v1/contents/$parasite").data.path("content").path("watchProviders")
        assertEquals(setOf("netflix", "watcha"), providers.toList().map { it.path("code").asText() }.toSet())
    }

    @Test
    fun `예전 경로는 없어졌고 공개 경로는 토큰 없이 열린다`() {
        assertEquals(404, call("GET", "/api/v1/catalogs", bearer = memberToken()).status)
        assertEquals(404, call("GET", "/api/v1/search?q=a", bearer = memberToken()).status)
        assertEquals(200, call("GET", "/api/content/v1/catalogs").status)
        assertEquals(200, call("GET", "/api/content/v1/search?q=a").status)
    }

    @Test
    fun `없는 작품과 형식이 틀린 ID는 404다`() {
        assertEquals("COMMON_NOT_FOUND", call("GET", "/api/content/v1/contents/${id(99)}").errorCode())
        assertEquals(404, call("GET", "/api/content/v1/contents/not-a-uuid").status)
    }

    @Test
    fun `보러 가기와 관심 없음은 콘텐츠 서비스 외부 API에서 없어졌다`() {
        val click = call("POST", "/api/content/v1/contents/$parasite/watch-clicks", """{"ottProviderId":"$netflix"}""", memberToken(), mapOf("Idempotency-Key" to "0190b5a0-0000-7000-8000-000000000001"))
        assertEquals(404, click.status)
        assertEquals(404, call("PUT", "/api/content/v1/users/me/ignored-contents/$parasite", bearer = memberToken()).status)
    }
}

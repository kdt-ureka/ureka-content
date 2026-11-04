package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SearchApiTest : IntegrationTest() {
    private fun search(query: String) = call("GET", "/api/content/v1/search?$query")

    @Test
    fun `작품 결과는 type, id, title만 돌려준다`() {
        val hit = search("q=${q("기생충")}").data.path("items").get(0)
        assertEquals(setOf("type", "id", "title"), hit.fieldNames().asSequence().toSet())
        assertEquals("CONTENT", hit.path("type").asText())
        assertEquals(parasite.toString(), hit.path("id").asText())
        assertEquals("기생충", hit.path("title").asText())
    }

    @Test
    fun `인물 결과는 type, id, name만 돌려준다`() {
        val hit = search("q=${q("송강호")}&type=actor").data.path("items").get(0)
        assertEquals(setOf("type", "id", "name"), hit.fieldNames().asSequence().toSet())
        assertEquals("ACTOR", hit.path("type").asText())
        assertEquals(songKangHo.toString(), hit.path("id").asText())
        assertEquals("송강호", hit.path("name").asText())
    }

    @Test
    fun `배우와 감독을 구분해 검색한다`() {
        assertEquals("DIRECTOR", search("q=${q("봉준호")}&type=director").data.path("items").get(0).path("type").asText())
        assertEquals(0, search("q=${q("송강호")}&type=director").data.path("items").size())
        assertEquals("CONTENT", search("q=${q("기생충")}&type=content").data.path("items").get(0).path("type").asText())
        assertEquals(0, search("q=${q("송강호")}&type=content").data.path("items").size())
    }

    @Test
    fun `쿼리의 type은 소문자 값만 받는다`() {
        assertEquals(400, search("q=a&type=ACTOR").status)
    }

    @Test
    fun `결과 0건은 200과 빈 목록이다`() {
        val r = search("q=${q("없는검색어")}")
        assertEquals(200, r.status)
        assertEquals(0, r.data.path("items").size())
        assertTrue(r.data.path("nextCursor").isNull)
    }

    @Test
    fun `검색어와 파라미터 경계값을 검증한다`() {
        assertEquals(400, search("q=${q("   ")}").status)
        assertEquals(400, search("").status)
        assertEquals(200, search("q=${"가".repeat(100)}").status)
        assertEquals(400, search("q=${"가".repeat(101)}").status)
        assertEquals(400, search("q=${q("가\n나")}").status)
        assertEquals(400, search("q=a&type=nope").status)
        assertEquals(400, search("q=a&limit=0").status)
        assertEquals(400, search("q=a&limit=101").status)
        assertEquals(400, search("q=a&limit=abc").status)
        assertEquals(200, search("q=a&limit=1").status)
        assertEquals(200, search("q=a&limit=100").status)
    }

    @Test
    fun `커서로 다음 페이지를 읽고 잘못된 커서는 400이다`() {
        val first = search("q=${q("의")}&limit=1")
        assertEquals(1, first.data.path("items").size())
        jdbc.update("insert into catalog.contents (content_id, catalog_source, content_type, external_work_id, title) values (?, 'test', 'movie', '9', '추억의 작품')", id(13))
        val page = search("q=${q("추억")}&limit=1")
        val cursor = page.data.path("nextCursor").asText()
        val next = search("q=${q("추억")}&limit=1&cursor=$cursor")
        assertEquals(1, next.data.path("items").size())
        assertFalse(page.data.path("items").get(0).path("id") == next.data.path("items").get(0).path("id"))
        assertEquals("COMMON_INVALID_CURSOR", search("q=a&cursor=nope").errorCode())
    }

    @Test
    fun `다른 검색어나 유형, 다른 인물의 커서는 400이다`() {
        val first = search("q=${q("의")}&limit=1")
        val cursor = first.data.path("nextCursor").asText()
        assertEquals("COMMON_INVALID_CURSOR", search("q=${q("다른")}&limit=1&cursor=$cursor").errorCode())
        assertEquals("COMMON_INVALID_CURSOR", search("q=${q("의")}&type=content&limit=1&cursor=$cursor").errorCode())
        assertEquals("COMMON_INVALID_CURSOR", call("GET", "/api/content/v1/people/$songKangHo/contents?cursor=$cursor").errorCode())
        val person = call("GET", "/api/content/v1/people/$songKangHo/contents?limit=1").data.path("nextCursor").asText()
        assertEquals("COMMON_INVALID_CURSOR", search("q=${q("의")}&limit=1&cursor=$person").errorCode())
    }

    @Test
    fun `인물의 참여 작품을 페이지로 돌려준다`() {
        val data = call("GET", "/api/content/v1/people/$songKangHo/contents?limit=1").data
        assertEquals(1, data.path("items").size())
        assertFalse(data.path("nextCursor").isNull)
        assertEquals(404, call("GET", "/api/content/v1/people/${id(99)}/contents").status)
    }

    @Test
    fun `최근 검색어는 최신순 3개를 유지하고 중복은 맨 위로 옮긴다`() {
        val token = memberToken()
        fun add(q: String) = call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"$q"}""", token)
        add("하나"); clock.advance(java.time.Duration.ofSeconds(1))
        add("둘"); clock.advance(java.time.Duration.ofSeconds(1))
        add("셋"); clock.advance(java.time.Duration.ofSeconds(1))
        add(" 하나 "); clock.advance(java.time.Duration.ofSeconds(1))
        val r = add("넷")
        assertEquals(200, r.status)
        assertEquals(listOf("넷", "하나", "셋"), r.data.path("items").toList().map { it.path("query").asText() })
    }

    @Test
    fun `최근 검색어를 개별 삭제와 전체 삭제할 수 있고 회원 전용이다`() {
        val token = memberToken()
        call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"하나"}""", token)
        val id = call("GET", "/api/content/v1/users/me/recent-searches", bearer = token).data.path("items").get(0).path("recentSearchId").asText()
        assertEquals(204, call("DELETE", "/api/content/v1/users/me/recent-searches/$id", bearer = token).status)
        assertEquals(404, call("DELETE", "/api/content/v1/users/me/recent-searches/$id", bearer = token).status)
        call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"둘"}""", token)
        assertEquals(204, call("DELETE", "/api/content/v1/users/me/recent-searches", bearer = token).status)
        assertEquals(0, call("GET", "/api/content/v1/users/me/recent-searches", bearer = token).data.path("items").size())
        assertEquals("AUTH_UNAUTHORIZED", call("GET", "/api/content/v1/users/me/recent-searches", bearer = guestToken()).errorCode())
    }

    @Test
    fun `다른 회원의 최근 검색어는 삭제할 수 없다`() {
        val token = memberToken()
        call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"하나"}""", token)
        val id = call("GET", "/api/content/v1/users/me/recent-searches", bearer = token).data.path("items").get(0).path("recentSearchId").asText()
        assertEquals(404, call("DELETE", "/api/content/v1/users/me/recent-searches/$id", bearer = memberToken(id(31))).status)
    }

    @Test
    fun `문자열 필드에 숫자나 불리언을 보내면 400이다`() {
        for (value in listOf("123", "1.5", "true")) {
            val r = call("POST", "/api/content/v1/users/me/recent-searches", """{"query":$value}""", memberToken())
            assertEquals("COMMON_INVALID_INPUT", r.errorCode(), value)
        }
    }

    @Test
    fun `쿼리 문자열에 NUL을 보내면 400이다`() {
        assertEquals("COMMON_INVALID_INPUT", search("q=a%00b").errorCode())
        assertEquals("COMMON_INVALID_INPUT", call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"a\u0000b"}""", memberToken()).errorCode())
    }

    @Test
    fun `최근 검색어를 동시에 저장해도 3개를 넘지 않는다`() {
        val token = memberToken()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(12)
        try {
            repeat(5) { round ->
                val start = java.util.concurrent.CountDownLatch(1)
                val jobs = (0 until 12).map { n ->
                    pool.submit { start.await(); call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"검색$round-$n"}""", token) }
                }
                start.countDown()
                jobs.forEach { it.get() }
                assertEquals(3, jdbc.queryForObject("select count(*) from catalog.recent_searches where user_id = ?", Int::class.java, member))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}

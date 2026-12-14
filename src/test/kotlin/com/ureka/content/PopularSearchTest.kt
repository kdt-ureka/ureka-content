package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class PopularSearchTest : IntegrationTest() {
    private val today = LocalDate.parse("2026-11-04")

    private fun search(query: String) = call("GET", "/api/content/v1/search?$query")

    private fun count(query: String, date: LocalDate = today): Long = jdbc.queryForList(
        "select search_count from catalog.search_daily_counts where search_date = ? and query = ?", Long::class.java, date, query,
    ).singleOrNull() ?: 0

    private fun rows() = jdbc.queryForObject("select count(*) from catalog.search_daily_counts", Int::class.java)

    private fun addCount(date: LocalDate, query: String, count: Long) =
        jdbc.update("insert into catalog.search_daily_counts (search_date, query, search_count) values (?, ?, ?)", date, query, count)

    private fun popular() = call("GET", "/api/content/v1/popular-searches")

    private fun popularQueries() = popular().data.path("items").toList().map { it.path("query").asText() }

    /** 다른 연결에서 집계 행을 잠근 채 block을 실행한다. 쓰기가 동기였다면 block 안의 검색이 여기서 막힌다. */
    private fun <T> withLockedRow(query: String, block: () -> T): T {
        addCount(today, query, 5)
        return jdbc.dataSource!!.connection.use { connection: Connection ->
            connection.autoCommit = false
            connection.prepareStatement("select 1 from catalog.search_daily_counts where query = ? for update").use {
                it.setString(1, query)
                it.executeQuery()
            }
            try {
                block()
            } finally {
                connection.rollback()
            }
        }
    }

    private fun searchWithin(duration: Duration, query: String) =
        CompletableFuture.supplyAsync { search(query) }.get(duration.toMillis(), TimeUnit.MILLISECONDS)

    @Test
    fun `type이 all이거나 없는 검색마다 오늘 집계가 1씩 늘어난다`() {
        search("q=${q("기생충")}")
        awaitSearchCounts()
        assertEquals(1, count("기생충"))
        search("q=${q("기생충")}&type=all")
        awaitSearchCounts()
        assertEquals(2, count("기생충"))
    }

    @Test
    fun `유형을 하나만 고른 검색은 결과를 주지만 세지 않는다`() {
        listOf("content" to "기생충", "actor" to "송강호", "director" to "봉준호").forEach { (type, query) ->
            val r = search("q=${q(query)}&type=$type")
            assertEquals(200, r.status, type)
            assertEquals(1, r.data.path("items").size(), type)
        }
        awaitSearchCounts()
        assertEquals(0, rows())
    }

    @Test
    fun `결과가 없는 검색도 성공이므로 센다`() {
        assertEquals(200, search("q=${q("없는검색어")}").status)
        awaitSearchCounts()
        assertEquals(1, count("없는검색어"))
    }

    @Test
    fun `검색과 같은 NFC와 trim 값으로 세어 표기가 달라도 한 행이다`() {
        val decomposed = Normalizer.normalize("기생충", Normalizer.Form.NFD)
        assertFalse(decomposed == "기생충")
        assertEquals("기생충", search("q=${q("  $decomposed\t")}").data.path("items").get(0).path("title").asText())
        search("q=${q("기생충")}")
        awaitSearchCounts()
        assertEquals(2, count("기생충"))
        assertEquals(1, rows())
    }

    @Test
    fun `입력이 틀려 실패한 검색은 세지 않는다`() {
        assertEquals(400, search("q=${q("   ")}").status)
        assertEquals(400, search("q=a&type=nope").status)
        assertEquals(400, search("q=a&limit=0").status)
        assertEquals(400, search("q=a&cursor=nope").status)
        awaitSearchCounts()
        assertEquals(0, rows())
    }

    @Test
    fun `커서로 다음 페이지를 읽는 것은 새 검색이 아니다`() {
        content(id(13), "추억의 작품")
        val first = search("q=${q("추억")}&type=all&limit=1")
        assertEquals(200, search("q=${q("추억")}&type=all&limit=1&cursor=${first.data.path("nextCursor").asText()}").status)
        awaitSearchCounts()
        assertEquals(1, count("추억"))
    }

    @Test
    fun `날짜 경계는 KST 자정이다`() {
        clock.set(Instant.parse("2026-11-04T14:59:59Z"))
        search("q=a")
        clock.set(Instant.parse("2026-11-04T15:00:00Z"))
        search("q=a")
        awaitSearchCounts()
        assertEquals(1, count("a", today))
        assertEquals(1, count("a", today.plusDays(1)))
    }

    @Test
    fun `집계 쓰기가 실패해도 검색은 200이다`() {
        jdbc.execute(
            """
            create function catalog.fail_count() returns trigger language plpgsql as ${'$'}${'$'}
            begin raise exception 'blocked'; end ${'$'}${'$'}
            """.trimIndent(),
        )
        jdbc.execute("create trigger fail_count before insert on catalog.search_daily_counts for each row execute function catalog.fail_count()")
        try {
            val r = search("q=${q("기생충")}")
            assertEquals(200, r.status)
            assertEquals(1, r.data.path("items").size())
            awaitSearchCounts()
        } finally {
            jdbc.execute("drop trigger fail_count on catalog.search_daily_counts")
            jdbc.execute("drop function catalog.fail_count")
        }
        assertEquals(0, rows())
        search("q=${q("기생충")}")
        awaitSearchCounts()
        assertEquals(1, count("기생충"), "쓰기 실패 뒤에도 집계는 계속된다")
    }

    @Test
    fun `집계 행이 잠겨 쓰기가 막혀도 검색은 기다리지 않고 잠금이 풀리면 반영된다`() {
        val r = withLockedRow("기생충") { searchWithin(Duration.ofSeconds(1), "q=${q("기생충")}") }
        assertEquals(200, r.status)
        awaitSearchCounts()
        assertEquals(6, count("기생충"))
    }

    @Test
    fun `막힌 쓰기는 제한 시간에 끝나고 다음 집계가 이어진다`() {
        withLockedRow("기생충") {
            search("q=${q("기생충")}")
            awaitSearchCounts(Duration.ofSeconds(4))
        }
        search("q=${q("추억")}")
        awaitSearchCounts()
        assertEquals(1, count("추억"))
    }

    @Test
    fun `대기 중에 날짜가 바뀌어도 검색한 날짜로 센다`() {
        clock.set(Instant.parse("2026-11-04T14:59:59Z"))
        withLockedRow("기생충") {
            search("q=${q("기생충")}")
            search("q=${q("추억")}")
            clock.set(Instant.parse("2026-11-04T15:00:01Z"))
        }
        awaitSearchCounts()
        assertEquals(1, count("추억", today))
        assertEquals(0, count("추억", today.plusDays(1)))
    }

    @Test
    fun `인기 검색어는 오늘 집계 상위 10개를 순위와 함께 돌려준다`() {
        (1..11).forEach { addCount(today, "검색%02d".format(it), it.toLong()) }
        val data = popular().data
        assertEquals((1..10).toList(), data.path("items").toList().map { it.path("rank").asInt() })
        assertEquals((11 downTo 2).map { "검색%02d".format(it) }, data.path("items").toList().map { it.path("query").asText() })
        assertEquals(setOf("rank", "query"), data.path("items").get(0).fieldNames().asSequence().toSet())
    }

    @Test
    fun `같은 횟수는 검색어 순으로 정렬해 순서가 고정된다`() {
        addCount(today, "나", 3)
        addCount(today, "가", 3)
        addCount(today, "다", 4)
        assertEquals(listOf("다", "가", "나"), popularQueries())
    }

    @Test
    fun `인기 검색어는 어제 집계를 넣지 않고 KST 날짜로 고른다`() {
        addCount(today.minusDays(1), "어제", 100)
        addCount(today, "오늘", 1)
        addCount(today.plusDays(1), "내일", 1)
        assertEquals(listOf("오늘"), popularQueries())
        clock.set(Instant.parse("2026-11-04T15:00:00Z"))
        assertEquals(listOf("내일"), popularQueries())
    }

    @Test
    fun `updatedAt은 +09시 ISO 8601이고 집계가 없으면 빈 목록이다`() {
        val r = popular()
        assertEquals(200, r.status)
        assertEquals(0, r.data.path("items").size())
        assertTrue(r.data.path("items").isArray)
        val updatedAt = r.data.path("updatedAt").asText()
        assertEquals("2026-11-04T09:00:00+09:00", updatedAt)
        assertEquals(clock.instant(), OffsetDateTime.parse(updatedAt).toInstant())
    }
}

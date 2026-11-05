package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.time.LocalDate

class SearchCountSweepTest : IntegrationTest() {
    @Autowired private lateinit var maintenance: ContentMaintenance

    private fun add(date: String) =
        jdbc.update("insert into catalog.search_daily_counts (search_date, query, search_count) values (?, '기생충', 1)", LocalDate.parse(date))

    private fun dates() = jdbc.queryForList("select search_date::text from catalog.search_daily_counts order by search_date", String::class.java)

    @Test
    fun `7일이 지난 집계만 지운다`() {
        listOf("2026-10-27", "2026-10-28", "2026-11-04").forEach(::add)
        maintenance.sweep()
        assertEquals(listOf("2026-10-28", "2026-11-04"), dates())
    }

    @Test
    fun `기준 날짜는 KST다`() {
        listOf("2026-10-28", "2026-10-29").forEach(::add)
        clock.set(Instant.parse("2026-11-04T14:59:59Z"))
        maintenance.sweep()
        assertEquals(listOf("2026-10-28", "2026-10-29"), dates())
        clock.set(Instant.parse("2026-11-04T15:00:00Z"))
        maintenance.sweep()
        assertEquals(listOf("2026-10-29"), dates())
    }
}

/** 스케줄 등록까지 확인한다. 다른 테스트에 영향을 주지 않게 컨텍스트를 닫는다. */
@TestPropertySource(properties = ["ureka.content.sweep-interval=PT0.1S"])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SearchCountScheduledSweepTest : IntegrationTest() {
    @Test
    fun `스케줄이 오래된 집계를 스스로 지운다`() {
        jdbc.update("insert into catalog.search_daily_counts (search_date, query, search_count) values ('2026-10-01', '기생충', 1)")
        val deadline = System.nanoTime() + 5_000_000_000
        while (jdbc.queryForObject("select count(*) from catalog.search_daily_counts", Int::class.java) != 0) {
            check(System.nanoTime() < deadline) { "스케줄이 집계를 지우지 않았다" }
            Thread.sleep(10)
        }
    }
}

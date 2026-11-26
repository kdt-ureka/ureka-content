package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException

/** 로그인 없이 열리는 무거운 조회의 DB 실행 시간 제한. 넘으면 오류 대신 fallback을 돌려준다. */
class PublicQueryLimitTest : IntegrationTest() {
    @Autowired private lateinit var limit: PublicQueryLimit

    @Test
    fun `제한 안에 끝나면 조회 결과를 돌려준다`() {
        val result = limit.within("test", -1, 2000) { jdbc.queryForObject("select 7", Int::class.java)!! }
        assertEquals(7, result)
    }

    @Test
    fun `제한 시간을 넘으면 조회를 끊고 fallback을 돌려준다`() {
        val started = System.nanoTime()
        val result = limit.within("test", emptyList<String>(), 100) {
            jdbc.queryForList("select pg_sleep(5)::text", String::class.java)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(emptyList<String>(), result)
        assert(elapsedMs < 3000) { "조회가 끊기지 않았다: ${elapsedMs}ms" }
    }

    @Test
    fun `제한은 그 조회에만 걸리고 끝나면 풀린다`() {
        limit.within("test", 0, 100) { jdbc.queryForObject("select 1", Int::class.java)!! }
        // 풀려 있지 않으면 이 조회가 100ms에 끊긴다.
        assertEquals("ok", jdbc.queryForObject("select 'ok' from pg_sleep(0.3)", String::class.java))
    }

    @Test
    fun `시간 초과가 아닌 오류는 숨기지 않는다`() {
        assertThrows(DataAccessException::class.java) {
            limit.within("test", 0, 2000) { jdbc.queryForObject("select 1 from no_such_table", Int::class.java)!! }
        }
    }

    @Test
    fun `TOP 10은 제한을 넘으면 빈 목록으로 200을 준다`() {
        whileContentsLocked {
            val top = call("GET", "/api/content/v1/top-contents")
            assertEquals(200, top.status)
            assertEquals(0, top.data.path("items").size())
        }
    }

    // 작품 확인이 제한 밖으로 나가면 잠금을 끝없이 기다린다. 그때 멈추지 않고 실패하게 한다.
    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `비슷한 작품은 작품 확인부터 제한 안에서 하고 넘으면 빈 목록으로 200을 준다`() {
        whileContentsLocked {
            val started = System.nanoTime()
            val similar = call("GET", "/api/content/v1/contents/$parasite/similar")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(200, similar.status)
            assertEquals(0, similar.data.path("items").size())
            assert(elapsedMs < 4000) { "조회가 끊기지 않았다: ${elapsedMs}ms" }
        }
    }

    @Test
    fun `비슷한 작품은 제한 안에서 확인해도 없는 작품이면 404다`() {
        assertEquals(404, call("GET", "/api/content/v1/contents/${java.util.UUID.randomUUID()}/similar").status)
    }

    /** 제한을 넘는 상황을 만들려고 작품 표를 다른 연결에서 잠근다. 조회는 잠금을 기다리다 제한에 걸린다. */
    private fun whileContentsLocked(block: () -> Unit) {
        jdbc.dataSource!!.connection.use { locker ->
            locker.autoCommit = false
            locker.createStatement().use { it.execute("lock table catalog.contents in access exclusive mode") }
            try {
                block()
            } finally {
                locker.rollback()
            }
        }
    }
}

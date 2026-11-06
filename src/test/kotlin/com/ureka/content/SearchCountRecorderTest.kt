package com.ureka.content

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import com.querydsl.jpa.impl.JPAQueryFactory
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class SearchCountRecorderTest {
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1))
    private val recorder = SearchCountRecorder(ContentRepository(mock(JPAQueryFactory::class.java), mock(JdbcClient::class.java)), Clock.systemUTC(), worker)

    @Test
    fun `대기열이 차면 기다리지 않고 버린다`() {
        val release = CountDownLatch(1)
        worker.execute { release.await() }
        worker.execute { }
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(1)) { repeat(100) { recorder.record("검색어") } }
        } finally {
            release.countDown()
            worker.shutdown()
        }
    }

    @Test
    fun `종료 중이어도 예외를 내지 않는다`() {
        worker.shutdown()
        recorder.record("검색어")
    }
}

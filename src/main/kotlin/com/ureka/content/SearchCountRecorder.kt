package com.ureka.content

import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 인기 검색어 집계를 검색 응답과 분리한다. 집계는 부가 기능이라 일부를 잃어도 되고, 검색을 늦추거나 실패시키면 안 된다.
 * 작업 스레드를 하나만 두어 쓰기가 막혀도 DB 연결을 하나만 쓴다. 대기열이 차면 기다리지 않고 버린다.
 */
@Component
class SearchCountRecorder internal constructor(
    private val contents: ContentRepository,
    private val clock: Clock,
    internal val worker: ThreadPoolExecutor,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Autowired constructor(contents: ContentRepository, clock: Clock) : this(
        contents,
        clock,
        ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(QUEUE_SIZE)) { task ->
            Thread(task, "search-count").apply { isDaemon = true }
        },
    )

    /** 날짜는 쓰는 시점이 아니라 검색한 시점의 KST 날짜다. */
    fun record(query: String) {
        val date = clock.instant().atZone(KST).toLocalDate()
        try {
            worker.execute {
                try {
                    contents.incrementSearchCount(date, query)
                } catch (e: RuntimeException) {
                    log.warn("검색 집계 쓰기 실패: {}", e.message)
                }
            }
        } catch (e: RejectedExecutionException) {
            log.warn("검색 집계 대기열이 가득 차 버렸다")
        }
    }

    @PreDestroy
    fun stop() = worker.shutdown()

    private companion object {
        const val QUEUE_SIZE = 1000
    }
}

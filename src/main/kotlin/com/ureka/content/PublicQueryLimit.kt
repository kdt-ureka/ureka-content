package com.ureka.content

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException

/**
 * 로그인 없이 열리는 무거운 조회(홈 TOP 10, 비슷한 작품)에 DB 실행 시간 제한을 건다.
 *
 * 이 조회들은 조인·집계·정렬을 다 한 뒤에야 LIMIT이 걸린다. 제한이 없으면 느린 조회 몇 개가
 * 연결 풀을 붙잡아 검색·상세까지 멈춘다. 제한은 이 조회의 트랜잭션에만 걸리고(set local) 다른 조회에는 영향이 없다.
 * 시간이 넘으면 오류 대신 fallback을 돌려준다. 화면은 빈 목록이면 그 구역만 숨긴다.
 */
@Component
class PublicQueryLimit(
    transactions: PlatformTransactionManager,
    private val jdbc: JdbcClient,
    @Value("\${ureka.content.public-query-timeout-ms:2000}") private val timeoutMs: Long = 2000,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val readOnly = TransactionTemplate(transactions).apply { isReadOnly = true }

    fun <T> within(name: String, fallback: T, block: () -> T): T = within(name, fallback, timeoutMs, block)

    fun <T> within(name: String, fallback: T, limitMs: Long, block: () -> T): T =
        try {
            readOnly.execute {
                // set_config(..., true)는 set local과 같다. 트랜잭션이 끝나면 원래 값으로 돌아간다.
                jdbc.sql("select set_config('statement_timeout', :limit, true)").param("limit", "${limitMs}ms").query(String::class.java).single()
                block()
            } ?: fallback
        } catch (e: RuntimeException) {
            if (!isCanceled(e)) throw e
            log.warn("public query timed out name={} limitMs={}", name, limitMs)
            fallback
        }

    /** PostgreSQL은 statement_timeout으로 끊은 조회를 SQLSTATE 57014(query_canceled)로 알린다 */
    private fun isCanceled(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is SQLException && it.sqlState == QUERY_CANCELED }

    private companion object {
        const val QUERY_CANCELED = "57014"
        const val MAX_CAUSE_DEPTH = 10
    }
}

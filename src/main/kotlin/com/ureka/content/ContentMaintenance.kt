package com.ureka.content

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

@Configuration
@EnableScheduling
class SchedulingConfig

/** 인기 검색어는 오늘 집계만 읽는다. 지난 집계는 보존 기간이 지나면 지워 표가 계속 자라지 않게 한다. */
@Component
class ContentMaintenance(
    private val contents: ContentRepository,
    private val preferences: MemberPreferenceRepository,
    private val clock: Clock,
    transactions: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val preferenceWrite = TransactionTemplate(transactions)

    @Scheduled(fixedDelayString = "\${ureka.content.sweep-interval}", initialDelayString = "\${ureka.content.sweep-interval}")
    fun sweep() {
        try {
            contents.deleteSearchCountsBefore(clock.instant().atZone(KST).toLocalDate().minusDays(SEARCH_COUNT_RETENTION_DAYS))
        } catch (e: RuntimeException) {
            log.error("콘텐츠 정리 작업 실패", e)
        }
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "UTC")
    fun sweepPreferences() {
        try {
            val cutoff = clock.instant().atZone(java.time.ZoneOffset.UTC).minusMonths(3).toInstant()
            for (userId in preferences.membersToSweep(cutoff)) {
                try {
                    // 저장·탈퇴와 같은 회원 잠금을 잡은 뒤 이 회원의 개수와 보호 대상을 다시 계산한다.
                    // 회원마다 별도 트랜잭션이므로 여러 회원의 잠금을 동시에 쌓지 않는다.
                    preferenceWrite.executeWithoutResult {
                        preferences.lockMember(userId)
                        preferences.deleteExpired(userId, cutoff)
                        preferences.trimExcess(userId, cutoff)
                    }
                } catch (e: RuntimeException) {
                    log.error("회원별 클릭 취향 정리 실패", e)
                }
            }
        } catch (e: RuntimeException) {
            log.error("클릭 취향 정리 작업 실패", e)
        }
    }

    private companion object {
        const val SEARCH_COUNT_RETENTION_DAYS = 7L
    }
}

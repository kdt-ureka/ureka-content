package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class MemberPreferenceApiTest : IntegrationTest() {
    @Autowired private lateinit var maintenance: ContentMaintenance
    @Autowired private lateinit var preferences: MemberPreferenceRepository
    @Autowired private lateinit var transactions: PlatformTransactionManager
    private fun detail(body: String, bearer: String? = memberToken(), contentId: String = parasite.toString()) =
        call("POST", "/api/content/v1/contents/$contentId/detail-views", body, bearer)

    private fun notify(eventId: String, action: String = "WATCH_CLICK", screen: String = "CONTENT_DETAIL", contentId: UUID = parasite,
                       occurredAt: String = "2026-12-07T09:00:00Z") =
        internal("POST", "/internal/v1/users/$member/preference-events", """{"eventId":"$eventId","contentId":"$contentId","action":"$action","screen":"$screen","occurredAt":"$occurredAt"}""")

    private fun rows() = jdbc.queryForObject("select count(*) from catalog.member_preference_events where user_id = ?", Int::class.java, member)!!

    private fun event(contentId: UUID, action: String, screen: String, at: String, userId: UUID = member) {
        jdbc.update(
            "insert into catalog.member_preference_events (user_id, event_id, content_id, action, screen, occurred_at) values (?, ?, ?, ?, ?, ?::timestamptz)",
            userId, UUID.randomUUID().toString(), contentId, action, screen, at,
        )
    }

    @Test
    fun `상세 보기는 회원만 기록하고 열 때마다 한 줄을 만든다`() {
        val token = memberToken()
        assertEquals(401, detail("""{"screen":"HOME"}""", null).status)
        assertEquals("AUTH_FORBIDDEN", detail("""{"screen":"HOME"}""", guestToken()).errorCode())
        assertEquals(204, detail("""{"screen":"HOME"}""", token).status)
        assertEquals(204, detail("""{"screen":"DIRECT"}""", token).status)
        assertEquals(2, rows())
        assertEquals(listOf("DIRECT", "HOME"), jdbc.queryForList("select screen from catalog.member_preference_events where user_id = ? order by screen", String::class.java, member))
    }

    @Test
    fun `상세 보기는 계약의 화면 값 8개를 모두 받는다`() {
        val token = memberToken()
        val screens = listOf("ARTICLE", "CONTENT_DETAIL", "DIRECT", "DISCOVER", "HOME", "RECOMMENDATION", "SEARCH", "SHORTS")
        for (screen in screens) assertEquals(204, detail("""{"screen":"$screen"}""", token).status, screen)
        assertEquals(screens, jdbc.queryForList("select screen from catalog.member_preference_events where user_id = ?", String::class.java, member).sorted())
    }

    @Test
    fun `발견과 아티클과 숏츠에서 연 상세 보기는 1점이고 알림에는 쓸 수 없다`() {
        for ((contentId, screen) in listOf(parasite to "DISCOVER", memories to "ARTICLE", noRuntime to "SHORTS")) {
            assertEquals(204, detail("""{"screen":"$screen"}""", memberToken(), contentId.toString()).status)
            assertEquals("COMMON_INVALID_INPUT", notify("watch-$screen", screen = screen, contentId = contentId).errorCode())
        }
        val clicks = internal("GET", "/internal/v1/users/$member/click-preference").body.path("clicks")
        assertEquals(setOf(parasite, memories, noRuntime).map { it.toString() }.toSet(), clicks.map { it.path("contentId").asText() }.toSet())
        assertEquals(listOf(1, 1, 1), clicks.map { it.path("weight").asInt() })
    }

    @Test
    fun `상세 보기 입력과 없는 작품을 거절한다`() {
        val token = memberToken()
        for (body in listOf("{}", """{"screen":null}""", """{"screen":"OTHER"}""", """{"screen":"HOME","extra":1}""")) {
            assertEquals("COMMON_INVALID_INPUT", detail(body, token).errorCode())
        }
        assertEquals("COMMON_INVALID_INPUT", detail("""{"screen":"HOME"}""", token, "bad-id").errorCode())
        assertEquals("COMMON_NOT_FOUND", detail("""{"screen":"HOME"}""", token, UUID.randomUUID().toString()).errorCode())
        assertEquals(0, rows())
    }

    @Test
    fun `알림은 같은 이벤트를 중복 저장하지 않고 관심 없음은 작품당 한 줄이다`() {
        assertEquals(204, notify("watch-1").status)
        assertEquals(204, notify("watch-1").status)
        assertEquals(1, rows())
        assertEquals(204, notify("ignore-1", "NOT_INTERESTED", "RECOMMENDATION").status)
        assertEquals(204, notify("ignore-2", "NOT_INTERESTED", "RECOMMENDATION").status)
        assertEquals(1, rows())
        assertEquals("ignore-1", jdbc.queryForObject("select event_id from catalog.member_preference_events where user_id = ? and action = 'NOT_INTERESTED'", String::class.java, member))
        assertNotEquals(null, jdbc.queryForObject("select occurred_at from catalog.member_preference_events where user_id = ? and action = 'NOT_INTERESTED'", java.sql.Timestamp::class.java, member))
    }

    @Test
    fun `관심 없음 알림이 역순으로 도착해도 실제로 늦게 누른 시각을 유지한다`() {
        assertEquals(204, notify("ignore-new", "NOT_INTERESTED", "RECOMMENDATION", occurredAt = "2026-12-07T10:05:00Z").status)
        assertEquals(204, notify("ignore-old", "NOT_INTERESTED", "RECOMMENDATION", occurredAt = "2026-12-07T10:00:00Z").status)
        assertEquals(1, rows())
        assertEquals("2026-12-07T10:05:00Z", jdbc.queryForObject(
            "select occurred_at from catalog.member_preference_events where user_id = ? and content_id = ? and action = 'NOT_INTERESTED'",
            java.sql.Timestamp::class.java, member, parasite,
        )!!.toInstant().toString())
    }

    @Test
    fun `탈퇴 차단된 회원의 공개 쓰기는 403이고 내부 알림은 204로 무시한다`() {
        jdbc.update("insert into catalog.subject_cleanup_receipts (cleanup_request_id, subject_kind, subject_id) values (?, 'MEMBER', ?)", UUID.randomUUID(), member)
        assertEquals("AUTH_FORBIDDEN", detail("""{"screen":"HOME"}""", memberToken()).errorCode())
        assertEquals(204, notify("watch-1").status)
        assertEquals(0, rows())
    }

    @Test
    fun `요약은 추천 결과를 0으로 세고 관심 없음을 보러 가기보다 우선한다`() {
        clock.set(Instant.parse("2026-12-09T12:34:56.789Z"))
        event(parasite, "DETAIL_VIEW", "HOME", "2026-12-01T00:00:00Z")
        event(parasite, "NOT_INTERESTED", "RECOMMENDATION", "2026-12-02T00:00:00Z")
        event(memories, "WATCH_CLICK", "CONTENT_DETAIL", "2026-12-03T00:00:00Z")
        event(memories, "NOT_INTERESTED", "RECOMMENDATION", "2026-12-04T00:00:00Z")
        event(noRuntime, "DETAIL_VIEW", "HOME", "2026-12-05T00:00:00Z")
        event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-12-06T00:00:00Z")

        val summary = internal("GET", "/internal/v1/users/$member/click-preference")
        assertEquals(200, summary.status)
        assertEquals("click-pref-v1", summary.body.path("version").asText())
        assertEquals(0, summary.body.path("clicks").size())
        assertEquals(listOf(memories.toString(), parasite.toString()), summary.body.path("ignoredContentIds").map { it.asText() })
        assertEquals("2026-12-09T12:34:56Z", summary.body.path("computedAt").asText())
    }

    @Test
    fun `관심 없음 뒤의 보러 가기는 저장하지 않고 먼저 저장한 보러 가기는 지운다`() {
        assertEquals(204, notify("ignore-a", "NOT_INTERESTED", "RECOMMENDATION").status)
        assertEquals(204, notify("watch-a").status)
        assertEquals(0, jdbc.queryForObject("select count(*) from catalog.member_preference_events where content_id = ? and action = 'WATCH_CLICK'", Int::class.java, parasite))

        assertEquals(204, notify("watch-b", contentId = memories).status)
        assertEquals(204, notify("ignore-b", "NOT_INTERESTED", "RECOMMENDATION", memories).status)
        assertEquals(0, jdbc.queryForObject("select count(*) from catalog.member_preference_events where content_id = ? and action = 'WATCH_CLICK'", Int::class.java, memories))
        assertEquals(listOf(parasite.toString(), memories.toString()),
            internal("GET", "/internal/v1/users/$member/click-preference").body.path("ignoredContentIds").map { it.asText() })
    }

    @Test
    fun `요약은 가장 강한 행동을 쓰고 3개월 밖의 기록을 제외한다`() {
        clock.set(Instant.parse("2026-12-09T00:00:00Z"))
        event(parasite, "DETAIL_VIEW", "DIRECT", "2026-12-01T00:00:00Z")
        event(parasite, "WATCH_CLICK", "CONTENT_DETAIL", "2026-12-02T00:00:00Z")
        event(memories, "DETAIL_VIEW", "SEARCH", "2026-11-01T00:00:00Z")
        event(noRuntime, "DETAIL_VIEW", "HOME", "2026-08-01T00:00:00Z")

        val clicks = internal("GET", "/internal/v1/users/$member/click-preference").body.path("clicks")
        assertEquals(listOf(parasite.toString(), memories.toString()), clicks.map { it.path("contentId").asText() })
        assertEquals(listOf(3, 1), clicks.map { it.path("weight").asInt() })
    }

    @Test
    fun `요약은 최신 클릭 30편과 관심 없음 200편까지만 돌려준다`() {
        clock.set(Instant.parse("2026-12-09T00:00:00Z"))
        repeat(32) { n ->
            val contentId = id(1_000 + n)
            content(contentId, "click-$n", 90, 2020)
            event(contentId, "DETAIL_VIEW", "HOME", "2026-12-01T00:${"%02d".format(n)}:00Z")
        }
        repeat(202) { n ->
            val contentId = id(2_000 + n)
            content(contentId, "ignore-$n", 90, 2020)
            event(contentId, "NOT_INTERESTED", "RECOMMENDATION", "2026-12-02T00:${"%02d".format(n / 60)}:${"%02d".format(n % 60)}Z")
        }
        val result = internal("GET", "/internal/v1/users/$member/click-preference").body
        assertEquals(30, result.path("clicks").size())
        assertEquals(id(1_031).toString(), result.path("clicks").first().path("contentId").asText())
        assertEquals(200, result.path("ignoredContentIds").size())
        assertEquals(id(2_201).toString(), result.path("ignoredContentIds").first().asText())
    }

    @Test
    fun `정리는 오래된 줄과 상한 초과 줄을 지우되 관심 없음과 최근 클릭 작품을 지킨다`() {
        clock.set(Instant.parse("2026-12-09T00:00:00Z"))
        event(parasite, "WATCH_CLICK", "CONTENT_DETAIL", "2026-09-11T00:00:00Z")
        event(memories, "NOT_INTERESTED", "RECOMMENDATION", "2026-09-12T00:00:00Z")
        event(noRuntime, "DETAIL_VIEW", "HOME", "2026-08-01T00:00:00Z")
        repeat(205) { event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-10-01T00:00:00Z") }
        maintenance.sweepPreferences()
        assertEquals(200, rows())
        assertEquals(0, jdbc.queryForObject("select count(*) from catalog.member_preference_events where content_id = ? and occurred_at < '2026-09-09'", Int::class.java, noRuntime))
        assertEquals(1, jdbc.queryForObject("select count(*) from catalog.member_preference_events where action = 'NOT_INTERESTED'", Int::class.java))
        assertEquals(1, jdbc.queryForObject("select count(*) from catalog.member_preference_events where action = 'WATCH_CLICK'", Int::class.java))
    }

    @Test
    fun `정리는 200줄을 그대로 두고 201줄인 다른 회원만 한 줄 지운다`() {
        clock.set(Instant.parse("2026-12-09T00:00:00Z"))
        val other = id(31)
        repeat(200) { event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-10-01T00:00:00Z") }
        repeat(201) { event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-10-01T00:00:00Z", other) }
        maintenance.sweepPreferences()
        assertEquals(200, rows())
        assertEquals(200, jdbc.queryForObject("select count(*) from catalog.member_preference_events where user_id = ?", Int::class.java, other))
    }

    @Test
    fun `두 정리와 새 클릭이 겹쳐도 회원 잠금 뒤 다시 세고 보호할 클릭을 남긴다`() {
        clock.set(Instant.parse("2026-12-09T00:00:00Z"))
        val other = id(31)
        repeat(201) { event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-10-01T00:00:00Z") }
        repeat(201) { event(noRuntime, "DETAIL_VIEW", "RECOMMENDATION", "2026-10-01T00:00:00Z", other) }
        val workers = Executors.newFixedThreadPool(3)
        val started = CountDownLatch(3)
        var jobs = emptyList<Future<*>>()
        try {
            // 세 작업이 같은 회원 잠금에 대기하도록 한 트랜잭션에서 잠금을 먼저 잡는다.
            TransactionTemplate(transactions).executeWithoutResult {
                preferences.lockMember(member)
                jobs = listOf(
                    workers.submit { started.countDown(); maintenance.sweepPreferences() },
                    workers.submit { started.countDown(); maintenance.sweepPreferences() },
                    workers.submit { started.countDown(); assertEquals(204, notify("concurrent-watch").status) },
                )
                assertEquals(true, started.await(5, TimeUnit.SECONDS))
                assertEquals(true, jobs.all { !it.isDone })
            }
            // 잠금이 풀린 뒤 세 작업이 끝난다. 클릭이 두 정리 뒤에 저장되면 잠시 201줄일 수 있다.
            jobs.forEach { it.get(15, TimeUnit.SECONDS) }
            assertEquals(true, rows() in 200..201)
            assertEquals(200, jdbc.queryForObject("select count(*) from catalog.member_preference_events where user_id = ?", Int::class.java, other))
            maintenance.sweepPreferences()
            assertEquals(200, rows())
            assertEquals(1, jdbc.queryForObject("select count(*) from catalog.member_preference_events where user_id = ? and action = 'WATCH_CLICK'", Int::class.java, member))
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `MEMBER 탈퇴는 취향 기록을 지우고 GUEST 정리는 지우지 않는다`() {
        event(parasite, "DETAIL_VIEW", "HOME", "2026-12-01T00:00:00Z")
        val guestCleanup = """{"subjectKind":"GUEST","subjectId":"$member"}"""
        assertEquals(204, internal("PUT", "/internal/v1/subject-cleanups/${UUID.randomUUID()}", guestCleanup).status)
        assertEquals(1, rows())
        val memberCleanup = """{"subjectKind":"MEMBER","subjectId":"$member"}"""
        assertEquals(204, internal("PUT", "/internal/v1/subject-cleanups/${UUID.randomUUID()}", memberCleanup).status)
        assertEquals(0, rows())
    }
}

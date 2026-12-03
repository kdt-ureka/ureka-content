package com.ureka.content

import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.ureka.content.support.ApiResult
import com.ureka.content.support.INTERNAL_TOKEN
import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/** chat의 내부 API를 흉내 내는 HTTP 서버다. 시험마다 답할 내용을 바꾼다. */
private object FakeChat {
    class Call(val path: String, val query: String?, val internalToken: String?, val requestId: String?)

    val calls = CopyOnWriteArrayList<Call>()
    /** "actorId/contentId" 형태로 추천 클릭 증명이 있는 조합을 넣는다. */
    val proofs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile var status = 200
    @Volatile var rawBody: String? = null
    @Volatile var delay: Duration = Duration.ZERO
    /** true면 요청을 받고도 답하지 않고 연결을 끊는다. */
    @Volatile var dropConnection = false
    @Volatile var clicksBody = """{"items":[],"nextCursor":null}"""

    private val eligibility = Regex("^/internal/v1/actors/([^/]+)/contents/([^/]+)/rating-eligibility$")
    private val workers = Executors.newCachedThreadPool()
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> runCatching { handle(exchange) }; exchange.close() }
        executor = workers
        start()
    }

    fun reset() {
        calls.clear(); proofs.clear(); status = 200; rawBody = null; delay = Duration.ZERO; dropConnection = false
        clicksBody = """{"items":[],"nextCursor":null}"""
    }

    fun stop() {
        server.stop(0)
        workers.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        calls += Call(path, exchange.requestURI.rawQuery, exchange.requestHeaders.getFirst("X-Internal-Token"), exchange.requestHeaders.getFirst("X-Request-Id"))
        if (!delay.isZero) Thread.sleep(delay.toMillis())
        if (dropConnection) return
        val match = eligibility.matchEntire(path)
        val body = rawBody ?: if (match != null) """{"eligible":${"${match.groupValues[1]}/${match.groupValues[2]}" in proofs}}""" else clicksBody
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}

class MemberRatingApiTest : IntegrationTest() {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun chatAddress(registry: DynamicPropertyRegistry) {
            registry.add("ureka.content.chat-base-url") { "http://127.0.0.1:${FakeChat.server.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stopChat() = FakeChat.stop()
    }

    private val other: UUID = id(31)
    private lateinit var token: String
    private lateinit var actorId: String

    @BeforeEach
    fun resetChat() {
        FakeChat.reset()
        token = memberToken()
        actorId = actorOf(token)
    }

    private fun actorOf(token: String): String = SignedJWT.parse(token).jwtClaimsSet.getStringClaim("actor_id")

    /** 이 회원이 추천 카드에서 이 작품을 보러 간 것으로 만든다. */
    private fun clicked(contentId: UUID, token: String = this.token) { FakeChat.proofs += "${actorOf(token)}/$contentId" }

    private fun put(contentId: Any, body: String, bearer: String? = token): ApiResult =
        call("PUT", "/api/content/v1/contents/$contentId/my-rating", body, bearer)

    private fun ratings(query: String = "", bearer: String? = token): ApiResult =
        call("GET", "/api/content/v1/users/me/ratings$query", bearer = bearer)

    private fun eligible(query: String = "", bearer: String? = token): ApiResult =
        call("GET", "/api/content/v1/users/me/rating-eligible-contents$query", bearer = bearer)

    private fun rate(contentId: UUID, rating: String, token: String = this.token) {
        clicked(contentId, token)
        assertEquals(200, put(contentId, """{"rating":$rating}""", token).status)
    }

    private fun rowCount(userId: UUID = member): Int =
        jdbc.queryForObject("select count(*) from catalog.member_content_ratings where user_id = ?", Int::class.java, userId)!!

    private fun storedReview(contentId: UUID = parasite): String? =
        jdbc.queryForObject("select review_text from catalog.member_content_ratings where user_id = ? and content_id = ?", String::class.java, member, contentId)

    private fun ids(result: ApiResult): List<String> = result.data.path("items").map { it.path("contentId").asText() }

    private fun eligibilityCalls() = FakeChat.calls.count { it.path.endsWith("/rating-eligibility") }

    @Test
    fun `토큰이 없으면 401이고 비회원은 403이다`() {
        val guest = guestToken()
        val requests = listOf<(String?) -> ApiResult>(
            { put(parasite, """{"rating":4}""", it) }, { ratings(bearer = it) }, { eligible(bearer = it) },
        )
        for (request in requests) {
            assertEquals("AUTH_UNAUTHORIZED", request(null).errorCode())
            val forbidden = request(guest)
            assertEquals(403, forbidden.status)
            assertEquals("AUTH_FORBIDDEN", forbidden.errorCode())
        }
        assertTrue(FakeChat.calls.isEmpty())
    }

    @Test
    fun `첫 저장은 본인의 추천 클릭이 있을 때만 된다`() {
        // 클릭 기록이 없다.
        val denied = put(parasite, """{"rating":4.5}""")
        assertEquals(403, denied.status)
        assertEquals("CONTENT_RATING_NOT_ELIGIBLE", denied.errorCode())
        // 다른 회원의 추천 클릭은 내 자격이 아니다.
        val otherToken = memberToken(other)
        clicked(parasite, otherToken)
        assertEquals("CONTENT_RATING_NOT_ELIGIBLE", put(parasite, """{"rating":4.5}""").errorCode())
        assertEquals(0, rowCount())

        clicked(parasite)
        val saved = put(parasite, """{"rating":4.5,"reviewText":"퇴근 후 가볍게 보기 좋아요."}""")
        assertEquals(200, saved.status)
        assertEquals(parasite.toString(), saved.data.path("contentId").asText())
        assertEquals(4.5, saved.data.path("rating").asDouble())
        assertEquals("퇴근 후 가볍게 보기 좋아요.", saved.data.path("reviewText").asText())
        assertEquals(saved.data.path("createdAt").asText(), saved.data.path("updatedAt").asText())
        assertEquals(9, jdbc.queryForObject("select rating_half_steps from catalog.member_content_ratings where user_id = ?", Int::class.java, member))

        val call = FakeChat.calls.last()
        assertEquals("/internal/v1/actors/$actorId/contents/$parasite/rating-eligibility", call.path)
        assertEquals(INTERNAL_TOKEN, call.internalToken)
        assertTrue(!call.requestId.isNullOrBlank())
    }

    @Test
    fun `수정은 자격을 다시 묻지 않고 생략은 한줄평을 두며 null은 한줄평만 지운다`() {
        clicked(parasite)
        val first = put(parasite, """{"rating":4,"reviewText":"처음 쓴 글"}""")
        val asked = eligibilityCalls()
        FakeChat.proofs.clear()
        FakeChat.status = 500

        clock.advance(Duration.ofMinutes(1))
        val kept = put(parasite, """{"rating":3}""")
        assertEquals(200, kept.status)
        assertEquals(3.0, kept.data.path("rating").asDouble())
        assertEquals("처음 쓴 글", kept.data.path("reviewText").asText())
        assertEquals(first.data.path("createdAt").asText(), kept.data.path("createdAt").asText())
        assertNotEquals(first.data.path("updatedAt").asText(), kept.data.path("updatedAt").asText())

        val replaced = put(parasite, """{"rating":3,"reviewText":"고쳐 쓴 글"}""")
        assertEquals("고쳐 쓴 글", replaced.data.path("reviewText").asText())

        val removed = put(parasite, """{"rating":3,"reviewText":null}""")
        assertEquals(200, removed.status)
        assertTrue(removed.data.has("reviewText") && removed.data.path("reviewText").isNull)
        assertEquals(3.0, removed.data.path("rating").asDouble())
        assertEquals(null, storedReview())
        assertEquals(asked, eligibilityCalls())
        assertEquals(1, rowCount())
    }

    @Test
    fun `첫 저장에서 한줄평을 생략하거나 null로 보내면 한줄평 없이 저장한다`() {
        clicked(parasite)
        clicked(memories)
        val omitted = put(parasite, """{"rating":0.5}""")
        assertTrue(omitted.data.has("reviewText") && omitted.data.path("reviewText").isNull)
        val explicit = put(memories, """{"rating":5,"reviewText":null}""")
        assertTrue(explicit.data.path("reviewText").isNull)
        assertEquals(5.0, explicit.data.path("rating").asDouble())
    }

    @Test
    fun `같은 값을 다시 저장하면 수정 시각이 그대로다`() {
        clicked(parasite)
        val first = put(parasite, """{"rating":4,"reviewText":"좋아요"}""")
        clock.advance(Duration.ofMinutes(5))
        // 양끝 공백은 지운 뒤에 비교한다.
        val same = put(parasite, """{"rating":4.0,"reviewText":"  좋아요 "}""")
        assertEquals(first.data.path("updatedAt").asText(), same.data.path("updatedAt").asText())
        val omitted = put(parasite, """{"rating":4}""")
        assertEquals(first.data.path("updatedAt").asText(), omitted.data.path("updatedAt").asText())

        val changed = put(parasite, """{"rating":4,"reviewText":"좋아요!"}""")
        assertNotEquals(first.data.path("updatedAt").asText(), changed.data.path("updatedAt").asText())
        assertEquals(first.data.path("createdAt").asText(), changed.data.path("createdAt").asText())
    }

    @Test
    fun `별점은 0점5 단위의 JSON 숫자만 받는다`() {
        clicked(parasite)
        for (value in listOf("0.5", "1", "1.5", "2", "2.5", "3", "3.5", "4", "4.5", "5")) {
            assertEquals(200, put(parasite, """{"rating":$value}""").status, value)
        }
        val before = put(parasite, """{"rating":2,"reviewText":"그대로"}""")
        val invalid = listOf(
            """{"rating":0}""", """{"rating":5.5}""", """{"rating":4.3}""", """{"rating":-1}""", """{"rating":1e400}""",
            """{"rating":"4.5"}""", """{"rating":null}""", """{"rating":true}""", """{}""", """{"reviewText":"별점 없음"}""",
            """{"rating":4,"memo":"모르는 필드"}""", """[4]""", """4""", """{"rating":""",
        )
        for (body in invalid) {
            val result = put(parasite, body)
            assertEquals(400, result.status, body)
            assertEquals("COMMON_INVALID_INPUT", result.errorCode(), body)
        }
        assertEquals(400, put(parasite, "").status)
        // 입력 오류는 별점도 한줄평도 바꾸지 않는다.
        val after = ratings().data.path("items").single()
        assertEquals(2.0, after.path("rating").asDouble())
        assertEquals("그대로", after.path("reviewText").asText())
        assertEquals(before.data.path("updatedAt").asText(), after.path("updatedAt").asText())
    }

    @Test
    fun `한줄평은 금지 문자 검사와 NFC 변환과 양끝 공백 제거를 거친 뒤 1자에서 200자다`() {
        clicked(parasite)
        assertEquals(200, put(parasite, """{"rating":4,"reviewText":"${"가".repeat(200)}"}""").status)
        // 풀어 쓴 한글 200자는 NFC로 바꾸면 200자다. 저장되는 값도 NFC다.
        assertEquals(200, put(parasite, """{"rating":4,"reviewText":"${"\u1100\u1161".repeat(200)}"}""").status)
        assertEquals("가".repeat(200), storedReview())
        val trimmed = put(parasite, """{"rating":4,"reviewText":"\u00a0 첫 줄\n둘째 줄 \u3000"}""")
        assertEquals("첫 줄\n둘째 줄", trimmed.data.path("reviewText").asText())

        val invalid = listOf(
            "\"${"가".repeat(201)}\"", "\"\"", "\"   \"", "\"\\n \\u3000\"", "\"\\t좋아요\"", "\"좋아요\\t\"", "\"좋\\u0000아요\"",
            "\"좋아요\\ud83d\"", "123", "true", "[\"좋아요\"]", "{}",
        )
        for (value in invalid) {
            val result = put(parasite, """{"rating":1,"reviewText":$value}""")
            assertEquals(400, result.status, value)
            assertEquals("COMMON_INVALID_INPUT", result.errorCode(), value)
        }
        assertEquals("첫 줄\n둘째 줄", storedReview())
        assertEquals(4.0, ratings().data.path("items").single().path("rating").asDouble())
    }

    @Test
    fun `형식이 틀린 작품 ID는 400이고 없는 작품은 404다`() {
        assertEquals("COMMON_INVALID_INPUT", put("not-a-uuid", """{"rating":4}""").errorCode())
        assertEquals("COMMON_INVALID_INPUT", put("1-1-1-1-1", """{"rating":4}""").errorCode())
        val missing = put(id(99), """{"rating":4}""")
        assertEquals(404, missing.status)
        assertEquals("COMMON_NOT_FOUND", missing.errorCode())
        assertTrue(FakeChat.calls.isEmpty())
    }

    @Test
    fun `chat이 오류이거나 느리거나 형식이 다르면 503이고 저장하지 않는다`() {
        clicked(parasite)
        FakeChat.status = 500
        assertEquals("COMMON_SERVICE_UNAVAILABLE", put(parasite, """{"rating":4}""").errorCode())
        FakeChat.status = 401
        assertEquals(503, put(parasite, """{"rating":4}""").status)
        FakeChat.status = 400
        assertEquals(503, put(parasite, """{"rating":4}""").status)
        FakeChat.status = 200
        for (body in listOf("""{"eligible":"true"}""", """{"eligible":null}""", """{}""", """[true]""", "not json")) {
            FakeChat.rawBody = body
            assertEquals(503, put(parasite, """{"rating":4}""").status, body)
        }
        FakeChat.rawBody = null
        FakeChat.delay = Duration.ofMillis(2600)
        val started = System.nanoTime()
        assertEquals("COMMON_SERVICE_UNAVAILABLE", put(parasite, """{"rating":4}""").errorCode())
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(elapsed < Duration.ofMillis(2500), "2초 제한을 넘겨 기다렸다: $elapsed")
        assertEquals(0, rowCount())
    }

    @Test
    fun `chat이 답하지 않고 연결을 끊어도 다시 보내지 않고 503이다`() {
        clicked(parasite)
        FakeChat.dropConnection = true
        assertEquals("COMMON_SERVICE_UNAVAILABLE", put(parasite, """{"rating":4}""").errorCode())
        assertEquals(1, FakeChat.calls.size, "chat에 요청을 한 번만 보내야 한다")
        FakeChat.calls.clear()
        assertEquals(503, eligible().status)
        assertEquals(1, FakeChat.calls.size, "chat에 요청을 한 번만 보내야 한다")
        assertEquals(0, rowCount())
    }

    @Test
    fun `내 평가 목록은 5건씩이고 다른 회원의 평가는 보이지 않는다`() {
        val extra = (50..52).map { id(it) }
        extra.forEachIndexed { index, contentId -> content(contentId, "추가 작품 $index", 100, 2010 + index) }
        val all = listOf(parasite, memories, noRuntime) + extra
        for (contentId in all) {
            rate(contentId, "3")
            clock.advance(Duration.ofMinutes(1))
        }
        rate(parasite, "5", memberToken(other))

        val first = ratings()
        assertEquals(200, first.status)
        assertEquals(all.reversed().take(5).map(UUID::toString), ids(first))
        assertEquals(1, first.data.path("page").asInt())
        assertEquals(5, first.data.path("pageSize").asInt())
        assertEquals(6, first.data.path("totalCount").asInt())
        val second = ratings("?page=2")
        assertEquals(listOf(parasite.toString()), ids(second))
        assertEquals(2, second.data.path("page").asInt())
        val beyond = ratings("?page=3")
        assertEquals(200, beyond.status)
        assertTrue(ids(beyond).isEmpty())
        assertEquals(6, beyond.data.path("totalCount").asInt())

        val item = second.data.path("items").single()
        assertEquals("기생충", item.path("content").path("title").asText())
        assertEquals("2019-01-01", item.path("content").path("releaseDate").asText())
        assertTrue(item.path("content").has("posterUrl") && item.path("content").path("posterUrl").isNull)
        assertTrue(item.has("reviewText") && item.path("reviewText").isNull)
        assertEquals(3.0, item.path("rating").asDouble())

        val none = ratings(bearer = memberToken(id(32)))
        assertTrue(ids(none).isEmpty())
        assertEquals(0, none.data.path("totalCount").asInt())
    }

    @Test
    fun `정렬은 네 가지이고 동률은 최초 등록 시각과 작품 ID로 가른다`() {
        val sameTimeA = id(50)
        val sameTimeB = id(51)
        content(sameTimeA, "같은 시각 A", 100, 2019)
        content(sameTimeB, "같은 시각 B", 100, 2021)
        rate(memories, "5")
        clock.advance(Duration.ofMinutes(1))
        rate(parasite, "2")
        clock.advance(Duration.ofMinutes(1))
        rate(noRuntime, "5")
        clock.advance(Duration.ofMinutes(1))
        // 두 작품은 등록 시각과 별점이 같다. 작품 ID 오름차순으로 갈린다.
        rate(sameTimeB, "2")
        rate(sameTimeA, "2")

        fun order(sort: String) = ids(ratings("?sort=$sort"))
        fun expect(vararg contentIds: UUID) = contentIds.map(UUID::toString)
        assertEquals(expect(sameTimeA, sameTimeB, noRuntime, parasite, memories), order("created-desc"))
        assertEquals(order("created-desc"), ids(ratings()))
        assertEquals(expect(noRuntime, memories, sameTimeA, sameTimeB, parasite), order("rating-desc"))
        assertEquals(expect(sameTimeA, sameTimeB, parasite, noRuntime, memories), order("rating-asc"))
        // 공개일: sameTimeB 2021, sameTimeA·기생충 2019(등록이 늦은 쪽이 먼저), 살인의 추억 2003, 날짜 없는 작품은 마지막.
        assertEquals(expect(sameTimeB, sameTimeA, parasite, memories, noRuntime), order("release-desc"))
        assertTrue(ratings("?sort=release-desc").data.path("items").last().path("content").path("releaseDate").isNull)
    }

    @Test
    fun `정의하지 않은 정렬과 잘못된 페이지는 400이다`() {
        for (query in listOf("?sort=title", "?sort=", "?sort=CREATED-DESC", "?page=0", "?page=-1", "?page=abc", "?page=1.5", "?page=", "?page=99999999999")) {
            val result = ratings(query)
            assertEquals(400, result.status, query)
            assertEquals("COMMON_INVALID_INPUT", result.errorCode(), query)
        }
        assertEquals(200, ratings("?page=2147483647").status)
    }

    @Test
    fun `작품을 영구 삭제하면 그 평가도 목록과 건수에서 빠진다`() {
        rate(parasite, "4")
        rate(memories, "3")
        jdbc.update("delete from catalog.contents where content_id = ?", parasite)
        val result = ratings()
        assertEquals(listOf(memories.toString()), ids(result))
        assertEquals(1, result.data.path("totalCount").asInt())
        // 지워진 작품에는 다시 저장할 수 없다.
        assertEquals(404, put(parasite, """{"rating":4}""").status)
    }

    @Test
    fun `평가 가능 목록은 chat의 순서를 지키고 지워진 작품과 평가한 작품을 뺀다`() {
        rate(memories, "4")
        val deleted = id(60)
        FakeChat.clicksBody = """
            {"items":[
              {"contentId":"$noRuntime","firstClickedAt":"2026-12-02T03:00:00+00:00"},
              {"contentId":"$memories","firstClickedAt":"2026-12-02T02:00:00Z"},
              {"contentId":"$deleted","firstClickedAt":"2026-12-02T01:00:00Z"},
              {"contentId":"$parasite","firstClickedAt":"2026-12-02T00:00:00Z"}
            ],"nextCursor":"next-cursor_1"}
        """.trimIndent()
        val result = eligible()
        assertEquals(200, result.status)
        assertEquals(listOf(noRuntime.toString(), parasite.toString()), ids(result))
        assertEquals("next-cursor_1", result.data.path("nextCursor").asText())
        val first = result.data.path("items").first()
        assertEquals(OffsetDateTime.parse("2026-12-02T03:00:00Z").toInstant(), OffsetDateTime.parse(first.path("firstClickedAt").asText()).toInstant())
        assertEquals("러닝타임 없는 작품", first.path("content").path("title").asText())
        assertTrue(first.path("content").path("releaseDate").isNull)
        assertEquals("2019-01-01", result.data.path("items").last().path("content").path("releaseDate").asText())

        val call = FakeChat.calls.last()
        assertEquals("/internal/v1/actors/$actorId/rating-eligible-contents", call.path)
        assertEquals(null, call.query)
        assertEquals(INTERNAL_TOKEN, call.internalToken)

        // 저장하면 평가 가능 목록에서 빠지고 평가 완료 목록에 나온다.
        rate(parasite, "5")
        assertEquals(listOf(noRuntime.toString()), ids(eligible()))
        assertTrue(parasite.toString() in ids(ratings()))
    }

    @Test
    fun `후보가 모두 걸러져도 다음 커서를 넘기고 받은 커서는 chat에 그대로 보낸다`() {
        rate(parasite, "4")
        FakeChat.clicksBody = """{"items":[{"contentId":"$parasite","firstClickedAt":"2026-12-02T00:00:00Z"}],"nextCursor":"abc-DEF_123"}"""
        val filtered = eligible()
        assertTrue(ids(filtered).isEmpty())
        assertEquals("abc-DEF_123", filtered.data.path("nextCursor").asText())

        FakeChat.clicksBody = """{"items":[],"nextCursor":null}"""
        val last = eligible("?cursor=${q("abc-DEF_123")}")
        assertEquals(200, last.status)
        assertTrue(last.data.has("nextCursor") && last.data.path("nextCursor").isNull)
        assertEquals("abc-DEF_123", URLDecoder.decode(FakeChat.calls.last().query!!.removePrefix("cursor="), Charsets.UTF_8))
    }

    @Test
    fun `chat이 커서를 거절하면 400이고 그 밖의 실패는 503이다`() {
        FakeChat.status = 400
        FakeChat.rawBody = """{"error":{"code":"COMMON_INVALID_INPUT"}}"""
        val rejected = eligible("?cursor=other-actor")
        assertEquals(400, rejected.status)
        assertEquals("COMMON_INVALID_INPUT", rejected.errorCode())
        assertEquals(400, eligible("?cursor=").status)
        // 커서 없이 400이면 content가 보낸 값이 틀린 것이라 503이다.
        assertEquals("COMMON_SERVICE_UNAVAILABLE", eligible().errorCode())
        FakeChat.status = 500
        assertEquals(503, eligible("?cursor=abc").status)

        FakeChat.status = 200
        val broken = listOf(
            """{"items":[]}""", """{"nextCursor":null}""", """{"items":{},"nextCursor":null}""", """{"items":[],"nextCursor":1}""",
            """{"items":[{"contentId":"x","firstClickedAt":"2026-12-02T00:00:00Z"}],"nextCursor":null}""",
            """{"items":[{"contentId":"$parasite","firstClickedAt":"어제"}],"nextCursor":null}""",
            """{"items":[{"contentId":"$parasite"}],"nextCursor":null}""",
            """{"items":[${(1..21).joinToString(",") { """{"contentId":"${id(100 + it)}","firstClickedAt":"2026-12-02T00:00:00Z"}""" }}],"nextCursor":null}""",
            "not json",
        )
        for (body in broken) {
            FakeChat.rawBody = body
            assertEquals(503, eligible().status, body)
        }
    }

    @Test
    fun `회원 탈퇴 정리는 그 회원의 별점만 지우고 그 뒤의 저장을 막는다`() {
        val otherToken = memberToken(other)
        rate(parasite, "4")
        rate(parasite, "2", otherToken)
        val cleanup = """{"subjectKind":"MEMBER","subjectId":"$member","actorId":"$actorId"}"""
        assertEquals(204, internal("PUT", "/internal/v1/subject-cleanups/${id(90)}", cleanup).status)
        assertEquals(0, rowCount())
        assertEquals(1, rowCount(other))
        // 재시도해도 같은 결과다.
        assertEquals(204, internal("PUT", "/internal/v1/subject-cleanups/${id(90)}", cleanup).status)

        // 기존 평가가 없으니 첫 저장 경로지만, 자격을 묻기 전에 차단으로 끝난다.
        val asked = eligibilityCalls()
        val blocked = put(parasite, """{"rating":5}""")
        assertEquals(403, blocked.status)
        assertEquals("AUTH_FORBIDDEN", blocked.errorCode())
        assertEquals(asked, eligibilityCalls())
        assertEquals(0, rowCount())
        assertEquals(200, put(parasite, """{"rating":3}""", otherToken).status)
    }

    @Test
    fun `비회원 정리는 같은 ID의 회원 별점을 지우지 않는다`() {
        rate(parasite, "4")
        val cleanup = """{"subjectKind":"GUEST","subjectId":"$member","actorId":"$member"}"""
        assertEquals(204, internal("PUT", "/internal/v1/subject-cleanups/${id(91)}", cleanup).status)
        assertEquals(1, rowCount())
        assertEquals(200, put(parasite, """{"rating":1}""").status)
    }

    @Test
    fun `같은 작품에 동시에 저장해도 평가는 한 건이다`() {
        clicked(parasite)
        val workers = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val results = (1..8).map { n ->
                workers.submit<Int> {
                    start.await()
                    put(parasite, """{"rating":${n % 5 + 1},"reviewText":"동시 저장 $n"}""").status
                }
            }
            start.countDown()
            assertEquals(List(8) { 200 }, results.map { it.get() })
        } finally {
            workers.shutdownNow()
        }
        assertEquals(1, rowCount())
        // 남은 한 건은 어느 한 요청의 별점과 한줄평이 짝을 이룬 값이다. 두 요청의 값이 섞이지 않는다.
        val stored = ratings().data.path("items").single()
        val winner = stored.path("reviewText").asText().removePrefix("동시 저장 ").toInt()
        assertEquals((winner % 5 + 1).toDouble(), stored.path("rating").asDouble())
    }

    @Test
    fun `표의 CHECK가 범위 밖의 별점과 빈 한줄평과 201자를 막는다`() {
        fun insert(steps: Int, review: String?) = jdbc.update(
            "insert into catalog.member_content_ratings (user_id, content_id, rating_half_steps, review_text, created_at, updated_at) values (?, ?, ?, ?, now(), now())",
            member, parasite, steps, review,
        )
        assertThrows(DataIntegrityViolationException::class.java) { insert(0, null) }
        assertThrows(DataIntegrityViolationException::class.java) { insert(11, null) }
        assertThrows(DataIntegrityViolationException::class.java) { insert(5, "") }
        assertThrows(DataIntegrityViolationException::class.java) { insert(5, "가".repeat(201)) }
        assertThrows(DataIntegrityViolationException::class.java) {
            jdbc.update(
                "insert into catalog.member_content_ratings (user_id, content_id, rating_half_steps, created_at, updated_at) values (?, ?, 5, now(), now())",
                member, id(99),
            )
        }
        assertEquals(1, insert(10, "😀".repeat(200)))
    }
}

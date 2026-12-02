package com.ureka.content.support

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.ureka.common.Pem
import com.ureka.content.SearchCountRecorder
import org.hibernate.cfg.AvailableSettings
import org.hibernate.resource.jdbc.spi.StatementInspector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class MutableClock(private var now: Instant = START) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
    fun advance(duration: Duration) { now = now.plus(duration) }
    fun set(instant: Instant) { now = instant }
    fun reset() { now = START }

    companion object {
        val START: Instant = Instant.parse("2026-11-04T00:00:00Z")
    }
}

/**
 * 하이버네이트가 실제로 보낸 SQL을 모아 둔다. "한 번의 쿼리로 읽는다" 같은 보장을
 * 결과가 아니라 쿼리 횟수로 확인하기 위한 것이다.
 */
class SqlRecorder : StatementInspector {
    private val statements = CopyOnWriteArrayList<String>()

    override fun inspect(sql: String): String {
        statements += sql
        return sql
    }

    fun clear() = statements.clear()

    fun countContaining(part: String): Int = statements.count { it.contains(part) }
}

@TestConfiguration
class TestBeans {
    @Bean @Primary fun testClock(): MutableClock = MutableClock()

    @Bean fun sqlRecorder(): SqlRecorder = SqlRecorder()

    @Bean fun recordHibernateSql(recorder: SqlRecorder) = HibernatePropertiesCustomizer { properties ->
        properties[AvailableSettings.STATEMENT_INSPECTOR] = recorder
    }
}

const val INTERNAL_TOKEN = "test-internal-token"

class ApiResult(val status: Int, val body: JsonNode) {
    fun errorCode(): String = body.path("error").path("code").asText()
    val data: JsonNode get() = body.path("data")
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestBeans::class)
abstract class IntegrationTest {
    @LocalServerPort private var port: Int = 0
    @Autowired protected lateinit var jdbc: JdbcTemplate
    @Autowired protected lateinit var redis: StringRedisTemplate
    @Autowired protected lateinit var clock: MutableClock
    @Autowired protected lateinit var searchCounts: SearchCountRecorder

    private val json = JsonMapper.builder().build()
    private val client = HttpClient.newHttpClient()
    private val signer = RSASSASigner(
        Pem.privateKey(javaClass.getResource("/test-private-key.pem")!!.readText()),
    )

    protected val movie: UUID = id(1)
    protected val drama: UUID = id(2)
    protected val thriller: UUID = id(3)
    protected val netflix: UUID = id(4)
    protected val watcha: UUID = id(5)
    protected val parasite: UUID = id(10)
    protected val memories: UUID = id(11)
    protected val noRuntime: UUID = id(12)
    // 인물 ID는 TMDB 인물 번호다. 실제 번호는 백필에서 들어오므로 테스트는 겹치지 않을 임시 번호를 쓴다.
    protected val songKangHo: Long = 900_001
    protected val bongJoonHo: Long = 900_002
    protected val member: UUID = id(30)

    protected fun id(n: Int): UUID = UUID.fromString("00000000-0000-7000-8000-%012d".format(n))

    /** 앞 테스트의 집계 쓰기가 TRUNCATE 뒤에 들어와 다음 테스트를 오염시키지 않게 비운다. */
    @AfterEach
    fun drainSearchCounts() = awaitSearchCounts()

    protected fun awaitSearchCounts(timeout: Duration = Duration.ofSeconds(10)) {
        val worker = searchCounts.worker
        val deadline = System.nanoTime() + timeout.toNanos()
        while (worker.taskCount != worker.completedTaskCount) {
            check(System.nanoTime() < deadline) { "검색 집계 쓰기가 끝나지 않았다" }
            Thread.sleep(10)
        }
    }

    /**
     * 작품 한 편을 ERD v1.0 구조로 넣는다. 상영시간은 영화 상세에 들어간다.
     * 지금 있는 작품은 모두 검색 대상이라 is_searchable을 켜고 제외 시각을 비운다.
     */
    protected fun content(id: UUID, title: String, runtime: Int? = null, year: Int? = null, description: String = "설명") {
        jdbc.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at) " +
                "values (?, 'movie', ?, ?, ?, ?, make_date(?, 1, 1), 'movie', now(), true, null)",
            id, title, title, description, year, year,
        )
        jdbc.update("insert into catalog.movie_details (content_id, runtime_minutes) values (?, ?)", id, runtime)
    }

    @BeforeEach
    fun seed() {
        jdbc.execute(
            "TRUNCATE catalog.recent_searches, catalog.subject_cleanup_receipts, catalog.content_ott_availability, " +
                "catalog.search_daily_counts, catalog.content_credits, catalog.people, catalog.content_genres, catalog.contents, catalog.preference_options, catalog.ott_providers CASCADE",
        )
        redis.execute { c -> c.serverCommands().flushDb(); null }
        clock.reset()
        fun option(id: UUID, kind: String, code: String, label: String, parent: UUID?, order: Int) =
            jdbc.update("insert into catalog.preference_options (option_id, kind, code, label, parent_option_id, sort_order) values (?,?,?,?,?,?)", id, kind, code, label, parent, order)
        option(movie, "CONTENT_TYPE", "movie", "영화", null, 0)
        option(drama, "GENRE", "drama", "드라마", movie, 0)
        option(thriller, "GENRE", "thriller", "스릴러", movie, 1)
        option(id(6), "GENRE", "hidden", "숨김", movie, 2)
        jdbc.update("update catalog.preference_options set is_active = false where option_id = ?", id(6))
        jdbc.update("insert into catalog.ott_providers (ott_provider_id, code, name) values (?, 'netflix', '넷플릭스'), (?, 'watcha', '왓챠')", netflix, watcha)
        content(parasite, "기생충", 132, 2019)
        content(memories, "살인의 추억", 131, 2003)
        content(noRuntime, "러닝타임 없는 작품", null, null)
        // content_genres는 TMDB 정수 장르다(ERD v1.1, V13). 18=Drama/53=Thriller는 V13이 catalog.genres에 심은 기준 데이터다.
        // preference_option_genres로 화면 선택지(drama/thriller)와 다리를 놓아야 genreIds API가 그 옵션 ID를 돌려준다.
        jdbc.update("insert into catalog.content_genres values (?, 18), (?, 53), (?, 53)", parasite, parasite, memories)
        jdbc.update("insert into catalog.preference_option_genres (option_id, genre_id) values (?, 18), (?, 53)", drama, thriller)
        jdbc.update("insert into catalog.people (person_id, name) values (?, '송강호'), (?, '봉준호')", songKangHo, bongJoonHo)
        jdbc.update(
            "insert into catalog.content_credits (content_id, person_id, role, billing_order) values " +
                "(?, ?, 'cast', 0), (?, ?, 'director', null), (?, ?, 'cast', 0), (?, ?, 'director', null)",
            parasite, songKangHo, parasite, bongJoonHo, memories, songKangHo, memories, bongJoonHo,
        )
        jdbc.update(
            "insert into catalog.content_ott_availability (content_id, ott_provider_id, external_url, is_available, first_seen_at, last_seen_at, last_changed_at) values " +
                "(?, ?, 'https://netflix.test/1', true, now(), now(), now()), (?, ?, 'https://watcha.test/1', false, now(), now(), now())",
            parasite, netflix, parasite, watcha,
        )
    }

    private fun sign(subject: UUID, type: String, family: UUID?, ttl: Duration): String {
        val builder = JWTClaimsSet.Builder().issuer("ureka-auth").subject(subject.toString()).claim("typ", type)
            .issueTime(Date.from(clock.instant())).expirationTime(Date.from(clock.instant().plus(ttl)))
        // JWT·actor 계약: 비회원은 actor_id가 sub와 같고 roles와 fid가 없다. 회원은 actor_id가 따로 있고 roles가 있다.
        if (type == "guest") {
            builder.claim("actor_id", subject.toString())
        } else {
            builder.claim("actor_id", UUID.randomUUID().toString()).claim("roles", listOf("USER"))
        }
        family?.let { builder.claim("fid", it.toString()) }
        return SignedJWT(JWSHeader(JWSAlgorithm.RS256), builder.build()).apply { sign(signer) }.serialize()
    }

    protected fun memberToken(userId: UUID = member): String {
        val family = UUID.randomUUID()
        redis.opsForValue().set("auth:family:$family", userId.toString())
        return sign(userId, "access", family, Duration.ofMinutes(15))
    }

    protected fun guestToken(actorId: UUID = id(40)): String = sign(actorId, "guest", null, Duration.ofDays(7))

    protected fun q(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    protected fun internal(method: String, path: String, body: String? = null): ApiResult =
        call(method, path, body, headers = mapOf("X-Internal-Token" to INTERNAL_TOKEN))

    protected fun page(path: String): Pair<Int, String> {
        val response = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to response.body()
    }

    protected fun call(method: String, path: String, body: String? = null, bearer: String? = null, headers: Map<String, String> = emptyMap()): ApiResult {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) builder.header("Content-Type", "application/json")
        bearer?.let { builder.header("Authorization", "Bearer $it") }
        headers.forEach(builder::header)
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return ApiResult(response.statusCode(), json.readTree(response.body().ifBlank { "{}" }))
    }
}

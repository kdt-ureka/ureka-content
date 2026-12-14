package com.ureka.content

import com.ureka.content.support.ApiResult
import com.ureka.content.support.INTERNAL_TOKEN
import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.ureka.content.support.SqlRecorder
import org.springframework.beans.factory.annotation.Autowired
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

class InternalApiTest : IntegrationTest() {
    @Autowired private lateinit var recordedSql: SqlRecorder

    // 메서드, 경로, 본문. 본문이 필요한 경로는 같이 적는다.
    private val routes = listOf(
        Triple("GET", "/internal/v1/contents?contentIds=$parasite", null),
        Triple("GET", "/internal/v1/contents/$parasite/watch-links/$netflix", null),
        Triple("GET", "/internal/v1/people?personIds=$songKangHo", null),
        Triple("DELETE", "/internal/v1/actors/${id(98)}", null),
        Triple("PUT", "/internal/v1/subject-cleanups/${id(97)}", """{"subjectKind":"MEMBER","subjectId":"${id(96)}","actorId":"${id(95)}"}"""),
    )

    private fun recentCount(actor: UUID = member) =
        jdbc.queryForObject("select count(*) from catalog.recent_searches where user_id = ?", Int::class.java, actor)

    private fun addRecent(actor: UUID) = call("POST", "/api/content/v1/users/me/recent-searches", """{"query":"기생충"}""", memberToken(actor))

    @Test
    fun `퍼센트 인코딩한 내부 경로는 토큰 없이 데이터를 지우지 못한다`() {
        addRecent(member)
        assertEquals(401, call("DELETE", "/%69nternal/v1/actors/$member").status)
        assertEquals(1, recentCount())
    }

    @Test
    fun `주체 삭제는 해당 주체의 최근 검색어만 지우고 다시 호출해도 204다`() {
        val other = id(31)
        addRecent(member)
        addRecent(other)
        assertEquals(204, internal("DELETE", "/internal/v1/actors/$member").status)
        assertEquals(0, recentCount())
        assertEquals(1, recentCount(other))
        assertEquals(204, internal("DELETE", "/internal/v1/actors/$member").status)
        assertEquals(204, internal("DELETE", "/internal/v1/actors/${id(98)}").status)
    }

    @Test
    fun `주체 삭제가 실패하면 데이터를 유지하고 503이다`() {
        addRecent(member)
        jdbc.execute(
            """
            create function catalog.fail_delete() returns trigger language plpgsql as ${'$'}${'$'}
            begin raise exception 'blocked'; end ${'$'}${'$'}
            """.trimIndent(),
        )
        jdbc.execute("create trigger fail_delete before delete on catalog.recent_searches for each row execute function catalog.fail_delete()")
        try {
            assertEquals("COMMON_SERVICE_UNAVAILABLE", internal("DELETE", "/internal/v1/actors/$member").errorCode())
            assertEquals(1, recentCount())
        } finally {
            jdbc.execute("drop trigger fail_delete on catalog.recent_searches")
            jdbc.execute("drop function catalog.fail_delete")
        }
    }

    @Test
    fun `인물 이름 조회는 요청한 순서로 이름과 키워드 가능 여부를 주고 없는 ID는 뺀다`() {
        val creator = 9001L
        val uncredited = 9002L
        jdbc.update("insert into catalog.people (person_id, name, original_name) values (?, '제작자', null), (?, null, 'No Credit')", creator, uncredited)
        jdbc.update("insert into catalog.content_credits (content_id, person_id, role, billing_order) values (?, ?, 'creator', null)", parasite, creator)

        val result = internal("GET", "/internal/v1/people?personIds=$bongJoonHo,$creator,999999,$songKangHo,$uncredited,$bongJoonHo")
        assertEquals(200, result.status)
        val items = result.body.path("items").map { Triple(it.path("personId").asText(), it.path("name").asText(), it.path("keywordEligible").asBoolean()) }
        assertEquals(
            listOf(
                Triple("$bongJoonHo", "봉준호", true),
                Triple("$creator", "제작자", false),
                Triple("$songKangHo", "송강호", true),
                Triple("$uncredited", "No Credit", false),
            ),
            items,
        )
        // 응답 항목은 명세의 네 필드만 담는다.
        assertEquals(setOf("personId", "name", "keywordEligible", "directedMovieCount"), result.body.path("items")[0].fieldNames().asSequence().toSet())
        assertEquals(setOf("items"), result.body.fieldNames().asSequence().toSet())
    }

    private fun directedCounts(vararg ids: Long): Map<Long, Int?> =
        internal("GET", "/internal/v1/people?personIds=${ids.joinToString(",")}").body.path("items")
            .associate { it.path("personId").asLong() to it.path("directedMovieCount").takeIf(JsonNode::isInt)?.asInt() }

    private fun direct(person: Long, vararg contents: UUID) = contents.forEach {
        jdbc.update("insert into catalog.content_credits (content_id, person_id, role, billing_order) values (?, ?, 'director', null)", it, person)
    }

    @Test
    fun `연출작 수는 같은 시리즈를 1편으로 세고 감독 작품이 없으면 0이다`() {
        val series = 9101L
        val mixed = 9102L
        jdbc.update("insert into catalog.people (person_id, name) values (?, '시리즈 감독'), (?, '섞인 감독')", series, mixed)
        jdbc.update("insert into catalog.collections (collection_id, name) values (9201, '시리즈 1'), (9202, '시리즈 2')")
        try {
            val movies = (50..54).map(::id)
            movies.forEach { content(it, "연출작 $it") }
            jdbc.update("update catalog.movie_details set collection_id = 9201 where content_id in (?, ?, ?)", movies[0], movies[1], movies[2])
            jdbc.update("update catalog.movie_details set collection_id = 9202 where content_id = ?", movies[3])
            direct(series, movies[0], movies[1], movies[2])
            // 시리즈 1의 두 편(1) + 시리즈 2의 한 편(1) + 시리즈가 아닌 세 편(3)
            direct(mixed, movies[0], movies[1], movies[3], movies[4], parasite, memories)

            // 봉준호는 시리즈가 아닌 영화 두 편을 연출했고, 송강호는 출연만 했다.
            assertEquals(
                mapOf(series to 1, mixed to 5, bongJoonHo to 2, songKangHo to 0),
                directedCounts(series, mixed, bongJoonHo, songKangHo),
            )
            direct(bongJoonHo, noRuntime)
            assertEquals(mapOf(bongJoonHo to 3), directedCounts(bongJoonHo))
        } finally {
            // 시리즈 표는 공통 초기화가 비우지 않으므로 여기서 지운다. 영화의 시리즈 번호는 null로 바뀐다.
            jdbc.update("delete from catalog.collections where collection_id in (9201, 9202)")
        }
    }

    @Test
    fun `연출작 수는 검색할 수 없는 영화와 성인 영화와 TV 작품을 세지 않는다`() {
        direct(bongJoonHo, noRuntime)
        assertEquals(3, directedCounts(bongJoonHo)[bongJoonHo])

        jdbc.update("update catalog.contents set is_searchable = false, search_excluded_at = now() where content_id = ?", parasite)
        assertEquals(2, directedCounts(bongJoonHo)[bongJoonHo])

        jdbc.update("update catalog.contents set is_adult = true where content_id = ?", memories)
        assertEquals(1, directedCounts(bongJoonHo)[bongJoonHo])

        jdbc.update("delete from catalog.movie_details where content_id = ?", noRuntime)
        assertEquals(1, directedCounts(bongJoonHo)[bongJoonHo], "영화 상세가 없어도 영화이면 센다")
        jdbc.update("update catalog.contents set media_type = 'tv' where content_id = ?", noRuntime)
        assertEquals(0, directedCounts(bongJoonHo)[bongJoonHo])
    }

    @Test
    fun `인물 이름 조회는 ID가 없거나 20개를 넘거나 형식이 틀리면 400이다`() {
        assertEquals(400, internal("GET", "/internal/v1/people").status)
        assertEquals(400, internal("GET", "/internal/v1/people?personIds=").status)
        assertEquals(400, internal("GET", "/internal/v1/people?personIds=${(1..21).joinToString(",")}").status)
        assertEquals(200, internal("GET", "/internal/v1/people?personIds=${(1..20).joinToString(",")}").status)
        for (bad in listOf("abc", "0", "-1", "1.5", parasite.toString())) {
            assertEquals(400, internal("GET", "/internal/v1/people?personIds=$bad").status, bad)
        }
    }

    @Test
    fun `제외 작품 내부 API는 없어졌다`() {
        assertEquals(404, internal("GET", "/internal/v1/actors/$member/excluded-contents").status)
    }

    @Test
    fun `내부 토큰이 없거나 틀리면 401이고 맞으면 통과한다`() {
        for ((method, path, body) in routes) {
            assertEquals("AUTH_UNAUTHORIZED", call(method, path, body).errorCode(), path)
            assertEquals(401, call(method, path, body, headers = mapOf("X-Internal-Token" to "wrong")).status, path)
            assertTrue(internal(method, path, body).status in 200..204, path)
        }
    }

    @Test
    fun `회원 토큰으로는 내부 API를 호출할 수 없다`() {
        assertEquals(401, call("GET", "/internal/v1/contents?contentIds=$parasite", bearer = memberToken()).status)
    }

    private fun contents(query: String) = internal("GET", "/internal/v1/contents?$query")

    private fun titles(result: ApiResult) = result.body.path("items").toList().map { it.path("content").path("title").asText() }

    private fun providerCodes(item: JsonNode) = item.path("watchProviders").toList().map { it.path("code").asText() }

    @Test
    fun `필수 쿼리 파라미터가 없으면 봉투 있는 400이다`() {
        val missing = contents("")
        assertEquals("COMMON_INVALID_INPUT", missing.errorCode())
        assertTrue(missing.body.has("meta"))
        assertEquals("COMMON_INVALID_INPUT", contents("contentIds=").errorCode())
        assertEquals("COMMON_INVALID_INPUT", contents("ids=$parasite").errorCode())
    }

    @Test
    fun `작품 내부 조회는 봉투 없이 명세의 키만 돌려주고 없는 ID는 뺀다`() {
        jdbc.update("update catalog.contents set original_title = 'Parasite' where content_id = ?", parasite)
        jdbc.update("update catalog.movie_details set certification_kr_normalized = '15' where content_id = ?", parasite)
        val body = contents("contentIds=$parasite&contentIds=${id(99)}").body
        assertEquals(setOf("items"), body.fieldNames().asSequence().toSet())
        val item = body.path("items").single()
        assertEquals(setOf("content", "watchProviders", "externalRating"), item.fieldNames().asSequence().toSet())
        assertTrue(item.path("externalRating").isNull)
        assertEquals(
            setOf("contentId", "title", "originalTitle", "releaseYear", "contentTypeId", "genreIds", "runtimeMinutes", "description", "posterUrl", "certification"),
            item.path("content").fieldNames().asSequence().toSet(),
        )
        assertEquals("Parasite", item.path("content").path("originalTitle").asText())
        assertEquals("15", item.path("content").path("certification").asText())
        assertEquals(2019, item.path("content").path("releaseYear").asInt())
        assertEquals(setOf("ottProviderId", "code", "name", "available"), item.path("watchProviders").get(0).fieldNames().asSequence().toSet())
        assertEquals("넷플릭스", item.path("watchProviders").get(0).path("name").asText())
    }

    @Test
    fun `ottProviderIds를 주면 해당 OTT 시청처만 남기고 작품은 유지한다`() {
        val filtered = contents("contentIds=$parasite&contentIds=$memories&ottProviderIds=$watcha").body.path("items")
        assertEquals(listOf(listOf("watcha"), emptyList()), filtered.toList().map(::providerCodes))
        val several = contents("contentIds=$parasite&ottProviderIds=$watcha&ottProviderIds=$netflix").body.path("items").single()
        assertEquals(setOf("netflix", "watcha"), providerCodes(several).toSet())
        assertEquals(2, providerCodes(contents("contentIds=$parasite&ottProviderIds=").body.path("items").single()).size)
    }

    @Test
    fun `내부 조회의 ID 형식이 틀리면 400이다`() {
        assertEquals("contentIds", contents("contentIds=nope").body.path("error").path("details").get(0).path("field").asText())
        assertEquals("ottProviderIds", contents("contentIds=$parasite&ottProviderIds=nope").body.path("error").path("details").get(0).path("field").asText())
    }

    @Test
    fun `작품 카드는 20개까지 받고 넘으면 400이다`() {
        val query = (100 until 121).map { "contentIds=${id(it)}" }
        assertEquals(200, contents(query.take(20).joinToString("&")).status)
        val r = contents(query.joinToString("&"))
        assertEquals("COMMON_INVALID_INPUT", r.errorCode())
        assertEquals("contentIds", r.body.path("error").path("details").get(0).path("field").asText())
    }

    @Test
    fun `작품 카드는 시청처를 한 번의 쿼리로 읽고 요청 순서를 유지한다`() {
        jdbc.update(
            "insert into catalog.content_ott_availability (content_id, ott_provider_id, external_url, is_available, first_seen_at, last_seen_at, last_changed_at) " +
                "values (?, ?, 'https://watcha.test/2', true, now(), now(), now())",
            memories, watcha,
        )
        recordedSql.clear()
        val r = contents("contentIds=$memories&contentIds=$noRuntime&contentIds=$parasite")
        assertEquals(1, recordedSql.countContaining("content_ott_availability"))
        assertEquals(listOf("살인의 추억", "러닝타임 없는 작품", "기생충"), titles(r))
        assertEquals(listOf(1, 0, 2), r.body.path("items").toList().map { it.path("watchProviders").size() })
    }

    @Test
    fun `시청 링크는 봉투 없이 돌려준다`() {
        val r = internal("GET", "/internal/v1/contents/$parasite/watch-links/$netflix")
        assertEquals(200, r.status)
        assertEquals(setOf("contentId", "ottProviderId", "targetUrl"), r.body.fieldNames().asSequence().toSet())
        assertEquals(parasite.toString(), r.body.path("contentId").asText())
        assertEquals(netflix.toString(), r.body.path("ottProviderId").asText())
        assertEquals("https://netflix.test/1", r.body.path("targetUrl").asText())
    }

    @Test
    fun `이용할 수 없거나 없는 시청 링크는 404 COMMON_NOT_FOUND다`() {
        val paths = listOf("$parasite/watch-links/$watcha", "$memories/watch-links/$netflix", "${id(99)}/watch-links/$netflix", "nope/watch-links/$netflix", "$parasite/watch-links/nope")
        for (path in paths) assertEquals("COMMON_NOT_FOUND", internal("GET", "/internal/v1/contents/$path").errorCode(), path)
    }

    @Test
    fun `내부 오류 봉투의 요청 ID는 받은 X-Request-Id와 같다`() {
        val headers = mapOf("X-Internal-Token" to INTERNAL_TOKEN, "X-Request-Id" to "req_from_chat")
        val r = call("GET", "/internal/v1/contents/${id(99)}/watch-links/$netflix", headers = headers)
        assertEquals("req_from_chat", r.body.path("meta").path("requestId").asText())
    }

    @Test
    fun `공개 API의 봉투는 유지한다`() {
        val body = call("GET", "/api/content/v1/catalogs").body
        assertEquals(setOf("data", "meta"), body.fieldNames().asSequence().toSet())
    }

    private fun cleanup(requestId: UUID, kind: String, subject: UUID, actorId: UUID = id(95)) =
        internal(
            "PUT",
            "/internal/v1/subject-cleanups/$requestId",
            """{"subjectKind":"$kind","subjectId":"$subject","actorId":"$actorId"}""",
        )

    private fun receipt(subject: UUID) = jdbc.queryForList(
        "select subject_kind, status, cleanup_request_id from catalog.subject_cleanup_receipts where subject_id = ?",
        subject,
    )

    @Test
    fun `정리 요청은 해당 주체의 데이터를 지우고 기록을 남긴다`() {
        val other = id(31)
        val request = id(77)
        addRecent(member)
        addRecent(other)
        assertEquals(204, cleanup(request, "MEMBER", member).status)
        assertEquals(0, recentCount())
        assertEquals(1, recentCount(other))
        assertEquals(
            listOf(mapOf("subject_kind" to "MEMBER", "status" to "COMPLETED", "cleanup_request_id" to request)),
            receipt(member),
        )
    }

    @Test
    fun `같은 정리 요청을 다시 보내도 204이고 기록이 늘지 않는다`() {
        val request = id(78)
        addRecent(member)
        assertEquals(204, cleanup(request, "MEMBER", member).status)
        assertEquals(204, cleanup(request, "MEMBER", member).status)
        assertEquals(1, receipt(member).size)
    }

    @Test
    fun `지울 데이터가 없는 주체도 204다`() {
        assertEquals(204, cleanup(id(79), "GUEST", id(96)).status)
        assertEquals("GUEST", receipt(id(96)).single()["subject_kind"])
    }

    @Test
    fun `알 수 없는 주체 종류는 400이다`() {
        assertEquals("COMMON_INVALID_INPUT", cleanup(id(80), "ADMIN", member).errorCode())
    }

    @Test
    fun `정리 요청이 실패하면 데이터를 유지하고 503이다`() {
        addRecent(member)
        jdbc.execute(
            """
            create function catalog.fail_cleanup() returns trigger language plpgsql as ${'$'}${'$'}
            begin raise exception 'blocked'; end ${'$'}${'$'}
            """.trimIndent(),
        )
        jdbc.execute("create trigger fail_cleanup before delete on catalog.recent_searches for each row execute function catalog.fail_cleanup()")
        try {
            assertEquals("COMMON_SERVICE_UNAVAILABLE", cleanup(id(81), "MEMBER", member).errorCode())
            assertEquals(1, recentCount())
            assertEquals(0, receipt(member).size)
        } finally {
            jdbc.execute("drop trigger fail_cleanup on catalog.recent_searches")
            jdbc.execute("drop function catalog.fail_cleanup")
        }
    }
}

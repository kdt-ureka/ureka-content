package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.util.PSQLException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * V28, V31(person_credits): rag.search_contents_v3 (ureka-docs db/erd-v1.1/18_검색함수_v3_인터페이스_정의서.md, 검색함수_계약/v3).
 * 주석의 "N절"은 v3 정의서의 절 번호다.
 *
 * v3 정의서 8절은 v2의 시험을 v3에도 그대로 적용하라고 한다. 이 파일은 v2 시험을 복사하지 않고, 클릭과 국가가
 * 없는 요청에서 v3과 v2가 같은 결과를 내는지를 여러 조건으로 비교해서 대신한다. 그 밖의 시험은 v3에서 달라진
 * 곳(취향, 기준 비율, 뺄 나라·원어, 정책, 권한)만 본다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchContentsV3Test {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")

    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_search_contents_v3_test"
    private val callerRole = "${temporary}_recommend_search"
    private val definerRole = "${temporary}_rag_search_definer"
    private val db = JdbcTemplate(DriverManagerDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", ""))
    private val mapper = ObjectMapper()
    private val roleSources = mutableListOf<SingleConnectionDataSource>()
    private var externalId = 1000L

    @BeforeAll
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
        Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).load().migrate()
    }

    @AfterAll
    fun dropDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
    }

    @BeforeEach
    fun clearData() {
        db.execute("truncate catalog.contents, catalog.people, catalog.ott_providers, catalog.collections cascade")
        db.execute("delete from rag.preference_base_rates")
    }

    @AfterEach
    fun closeRoleConnections() {
        roleSources.forEach { it.destroy() }
        roleSources.clear()
    }

    private fun asRole(role: String): JdbcTemplate {
        val single = SingleConnectionDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", "", true)
        roleSources.add(single)
        return JdbcTemplate(single).also { it.execute("set role \"$role\"") }
    }

    // 데이터 도우미 ---------------------------------------------------------------------------

    /** 질의 벡터(oneHot(0))와의 cosine 유사도가 [similarity]인 단위 벡터. */
    private fun vector(similarity: Double): String {
        val rest = sqrt(1 - similarity * similarity)
        return (0 until 1024).joinToString(",", "[", "]") {
            when (it) {
                0 -> similarity.toString()
                1 -> rest.toString()
                else -> "0"
            }
        }
    }

    private val query = vector(1.0)

    /**
     * 영화 한 편. [similarity]가 null이면 벡터를 만들지 않아 검색 후보가 되지 않는다. 클릭 요약에만 쓰는 작품은
     * null로 만든다.
     */
    private fun movie(
        similarity: Double? = 0.5,
        voteCount: Int = 100,
        language: String? = "en",
        // 기본 장르가 있어야 다시 센 기준 비율 표가 비지 않는다(빈 표는 POLICY_VERSION_UNAVAILABLE).
        genres: List<Int> = listOf(99),
        countries: List<String> = emptyList(),
        collection: Long? = null,
        searchable: Boolean = true,
    ): UUID {
        val id = UUID.randomUUID()
        insertContent(id, "movie", "MOVIE", language, voteCount, searchable)
        collection?.let { db.update("insert into catalog.collections (collection_id, name) values (?, ?) on conflict do nothing", it, "collection-$it") }
        db.update(
            "insert into catalog.movie_details (content_id, runtime_minutes, certification_kr_normalized, collection_id) values (?, 100, '12', ?)",
            id, collection,
        )
        finishContent(id, "movie", genres, countries, similarity)
        return id
    }

    private fun tv(similarity: Double? = 0.5, voteCount: Int = 100, language: String? = "en", genres: List<Int> = listOf(99), countries: List<String> = emptyList()): UUID {
        val id = UUID.randomUUID()
        insertContent(id, "tv", "MOVIE", language, voteCount, searchable = true)
        db.update(
            "insert into catalog.tv_series_details (content_id, tv_type, number_of_seasons, number_of_episodes, certification_normalized) values (?, 'Scripted', 1, 10, '12')",
            id,
        )
        finishContent(id, "tv", genres, countries, similarity)
        return id
    }

    private fun insertContent(id: UUID, mediaType: String, contentType: String, language: String?, voteCount: Int, searchable: Boolean) {
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at, vote_average, vote_count, original_language, is_adult) " +
                "values (?, ?, ?, 'original', 'overview', 2020, make_date(2020, 6, 15), ?, now(), ?, case when ? then null else now() end, 5, ?, ?, false)",
            id, contentType, "title-$id", mediaType, searchable, searchable, voteCount, language,
        )
    }

    private fun finishContent(id: UUID, mediaType: String, genres: List<Int>, countries: List<String>, similarity: Double?) {
        genres.forEach { db.update("insert into catalog.content_genres values (?, ?)", id, it) }
        countries.forEach {
            db.update("insert into catalog.countries (country_code) values (?) on conflict do nothing", it)
            db.update("insert into catalog.content_countries values (?, ?)", id, it)
        }
        db.update("insert into catalog.content_external_ids values (?, 'tmdb', ?, ?)", id, mediaType, externalId++)
        if (similarity != null) {
            val documentId = db.queryForObject(
                "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, " +
                    "generation_status, generated_at, tags, situations) " +
                    "values (?, 1, 'title', repeat('a', 64), repeat('b', 64), 'completed', now(), array['tag'], array['situation']) returning document_id",
                Long::class.java, id,
            )!!
            db.update(
                "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, is_active, status, embedded_at) " +
                    "values (?, 'gemini-embedding-001', 1, repeat('c', 64), ?::vector, true, 'completed', now())",
                documentId, vector(similarity),
            )
        }
    }

    private fun refresh() = db.execute("select rag.refresh_preference_base_rates()")

    /** 기준 비율 표를 [rates]로 바꾼다. 값은 (차원, 키) → (그 값이 붙은 작품 수, 전체 작품 수)다. */
    private fun setRates(rates: Map<Pair<String, String>, Pair<Int, Int>>) {
        db.execute("delete from rag.preference_base_rates")
        rates.forEach { (key, count) ->
            db.update(
                "insert into rag.preference_base_rates values (?, ?, ?, ?, '2026-12-09T01:02:03Z')",
                key.first, key.second, count.first, count.second,
            )
        }
    }

    // 요청 도우미 -----------------------------------------------------------------------------

    private fun preference(
        genreIds: List<Int> = emptyList(),
        countryCodes: List<String> = emptyList(),
        clicks: List<Pair<UUID, Int>> = emptyList(),
        ignored: List<UUID> = emptyList(),
        genreEnabled: Boolean = true,
        countryEnabled: Boolean = true,
    ) = mapOf(
        "genre_ids" to genreIds,
        "country_codes" to countryCodes,
        "clicks" to clicks.map { mapOf("content_id" to it.first.toString(), "weight" to it.second) },
        "ignored_content_ids" to ignored.map { it.toString() },
        "genre_enabled" to genreEnabled,
        "country_enabled" to countryEnabled,
    )

    private fun spec(
        filters: Map<String, Any?> = emptyMap(),
        preference: Map<String, Any?> = preference(),
        relevanceLimit: Int = 10,
        famousLimit: Int = 0,
        policyVersion: String = "rag-rerank-v3",
    ): ObjectNode = mapper.valueToTree(
        mapOf(
            "contract_version" to "rag-search-v3",
            "mapping_version" to "genre-map-v1",
            "policy_version" to policyVersion,
            "embedding_profile" to mapOf(
                "model" to "gemini-embedding-001", "dimension" to 1024, "document_format" to "title_text",
                "query_task" to "RETRIEVAL_QUERY", "document_task" to "RETRIEVAL_DOCUMENT",
            ),
            "filter_groups" to emptyList<Any>(),
            "filters" to filters,
            "ott_provider_ids" to emptyList<Any>(),
            "excluded_content_ids" to emptyList<Any>(),
            "preference" to preference,
            "region" to "KR",
            "offer_type" to "flatrate",
            "relevance_limit" to relevanceLimit,
            "famous_limit" to famousLimit,
        ),
    )

    /** v3 요청과 같은 조건의 v2 요청. 시대는 끄고, 장르는 v3 요청과 같은 값이다. */
    private fun v2Spec(v3: ObjectNode): ObjectNode {
        val copy = v3.deepCopy()
        copy.put("contract_version", "rag-search-v2")
        copy.put("policy_version", "rag-rerank-v2")
        val pref = v3.path("preference")
        copy.set<JsonNode>(
            "preference",
            mapper.valueToTree(
                mapOf(
                    "genre_ids" to pref.path("genre_ids"),
                    "release_date_ranges" to emptyList<Any>(),
                    "genre_enabled" to pref.path("genre_enabled").asBoolean(),
                    "era_enabled" to false,
                ),
            ),
        )
        return copy
    }

    private fun search(spec: JsonNode, jdbc: JdbcTemplate = db, function: String = "search_contents_v3"): JsonNode =
        mapper.readTree(jdbc.queryForObject("select rag.$function(?::vector, ?::jsonb)::text", String::class.java, query, mapper.writeValueAsString(spec)))

    private fun ids(result: JsonNode, slot: String = "relevance") = result.path(slot).map { UUID.fromString(it.path("content_id").asText()) }

    private fun preferenceOf(result: JsonNode, id: UUID): Double =
        (result.path("relevance") + result.path("famous")).first { it.path("content_id").asText() == id.toString() }
            .path("score_parts").path("preference").asDouble()

    private fun basis(result: JsonNode) = result.path("metadata").path("preference_basis")

    private fun errorCode(spec: JsonNode, label: String = "", function: String = "search_contents_v3"): String? {
        val result = runCatching { search(spec, function = function) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertEquals("22023", psql?.sqlState, "SQLSTATE가 22023이 아닙니다: $label (${result.exceptionOrNull()})")
        return psql?.serverErrorMessage?.detail?.let { mapper.readTree(it).path("domain_code").asText(null) }
    }

    private fun assertInvalid(spec: JsonNode, label: String) = assertEquals("INVALID_SEARCH_INPUT", errorCode(spec, label), label)

    /** 기준 spec의 한 경로를 바꾼 사본. [json]이 null이면 그 키를 지운다. */
    private fun mutated(base: ObjectNode, path: List<String>, json: String?): ObjectNode {
        val copy = base.deepCopy()
        var parent = copy
        for (key in path.dropLast(1)) parent = parent.path(key) as ObjectNode
        if (json == null) parent.remove(path.last()) else parent.replace(path.last(), mapper.readTree(json))
        return copy
    }

    private fun keys(node: JsonNode) = node.fieldNames().asSequence().toSet()

    private fun near(expected: Double, actual: Double, label: String, tolerance: Double = 1e-9) =
        assertTrue(abs(expected - actual) <= tolerance, "$label: 기대 $expected, 실제 $actual")

    // 반환 (5절) ------------------------------------------------------------------------------

    @Test
    fun `반환은 rag-search-v3이고 metadata에 preference_basis와 새 필터 이름이 있다`() {
        movie(genres = listOf(18), countries = listOf("KR"))
        refresh()
        val result = search(spec(famousLimit = 5))

        assertEquals("rag-search-v3", result.path("contract_version").asText())
        val metadata = result.path("metadata")
        assertEquals(
            setOf("result_count", "semantic_pool_size", "mapping_version", "policy_version", "embedding_profile", "capabilities", "preference_basis"),
            keys(metadata),
        )
        assertEquals("rag-rerank-v3", metadata.path("policy_version").asText())
        val filters = metadata.path("capabilities").path("filters").map { it.asText() }
        assertEquals(26, filters.size)
        assertTrue(filters.containsAll(listOf("countries_none", "languages_none", "person_credits")))
        assertEquals(filters.sorted(), filters) // ASCII 이름이라 바이트 순서와 같다

        val basis = basis(result)
        assertEquals(setOf("clicked_count", "genre_trust", "country_trust", "base_rates_counted_at"), keys(basis))
        assertEquals(0, basis.path("clicked_count").asInt())
        near(0.0, basis.path("genre_trust").asDouble(), "genre_trust")
        near(0.0, basis.path("country_trust").asDouble(), "country_trust")
        val countedAt = db.queryForObject(
            "select to_char(min(counted_at) at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') from rag.preference_base_rates",
            String::class.java,
        )
        assertEquals(countedAt, basis.path("base_rates_counted_at").asText())
        assertTrue(Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$").matches(countedAt!!))
    }

    // v2와 같은 결과 (8절 "v2의 시험을 그대로 적용", "클릭이 없을 때") -------------------------------------

    @Test
    fun `클릭과 국가가 없으면 v3은 시대를 끈 v2와 후보와 점수가 같다`() {
        // 장르, 인지도, collection, 유명작 기준, 매체가 섞인 작품 30편
        val genres = listOf(listOf(18), listOf(35), listOf(18, 35), listOf(27), listOf(10749, 18), emptyList())
        for (i in 0 until 24) {
            movie(
                similarity = 0.3 + i * 0.025,
                voteCount = listOf(0, 50, 150, 1200, 5000)[i % 5],
                language = if (i % 3 == 0) "ko" else "en",
                genres = genres[i % genres.size],
                countries = if (i % 2 == 0) listOf("KR") else listOf("US"),
                collection = if (i % 7 == 0) 1L else null,
            )
        }
        for (i in 0 until 6) tv(similarity = 0.4 + i * 0.05, voteCount = listOf(10, 30, 300)[i % 3], language = if (i % 2 == 0) "ko" else "en", genres = genres[i % genres.size])
        refresh()

        val cases = listOf(
            spec(relevanceLimit = 10, famousLimit = 5, preference = preference(genreIds = listOf(18))),
            spec(relevanceLimit = 10, famousLimit = 5, preference = preference(genreIds = listOf(18), genreEnabled = false)),
            spec(relevanceLimit = 10, famousLimit = 5, preference = preference()),
            spec(relevanceLimit = 5, famousLimit = 3, preference = preference(genreIds = listOf(35, 27)), filters = mapOf("genres_none" to listOf(10749))),
            spec(relevanceLimit = 20, famousLimit = 10, preference = preference(genreIds = listOf(18), countryEnabled = false), filters = mapOf("media" to "movie")),
        )
        for ((index, v3) in cases.withIndex()) {
            val got = search(v3)
            val expected = search(v2Spec(v3), function = "search_contents_v2")
            assertEquals(expected.path("relevance"), got.path("relevance"), "관련도 $index")
            assertEquals(expected.path("famous"), got.path("famous"), "유명작 $index")
            assertTrue(got.path("relevance").size() > 0, "후보가 있어야 비교가 의미 있다 $index")
            for (key in listOf("result_count", "semantic_pool_size", "mapping_version", "embedding_profile")) {
                assertEquals(expected.path("metadata").path(key), got.path("metadata").path(key), "$key $index")
            }
        }
    }

    @Test
    fun `관심 없음만 있는 요청은 오류 없이 클릭 취향이 0이다`() {
        val drama = movie(similarity = null, genres = listOf(18), countries = listOf("KR"))
        val candidate = movie(genres = listOf(18), countries = listOf("KR"))
        refresh()
        val result = search(spec(preference = preference(genreIds = listOf(18), ignored = listOf(drama))))
        assertEquals(0, basis(result).path("clicked_count").asInt())
        near(0.0, basis(result).path("genre_trust").asDouble(), "genre_trust")
        near(0.7, preferenceOf(result, candidate), "온보딩 장르만")
    }

    // 점수 (4절) ------------------------------------------------------------------------------

    /** 4.5절의 다섯 클릭 작품. 검색 후보가 되지 않도록 벡터를 만들지 않는다. */
    private fun exampleClicks(): List<Pair<UUID, Int>> {
        val a = movie(similarity = null, genres = listOf(18, 10749), countries = listOf("KR"))
        val b = movie(similarity = null, genres = listOf(10749), countries = listOf("KR"))
        val c = movie(similarity = null, genres = listOf(10749), countries = listOf("US"))
        val d = movie(similarity = null, genres = listOf(18), countries = listOf("US"))
        val e = movie(similarity = null, genres = listOf(35), countries = listOf("KR"))
        return listOf(a to 3, b to 1, c to 1, d to 1, e to 1)
    }

    private val exampleRates = mapOf(
        ("genre" to "18") to (46 to 100),
        ("genre" to "10749") to (10 to 100),
        ("genre" to "35") to (15 to 100),
        ("country" to "KR") to (271 to 1000),
        ("country" to "US") to (294 to 1000),
    )

    @Test
    fun `정의서 4_5절의 계산 예와 같은 값이 나온다`() {
        val clicks = exampleClicks()
        val x = movie(similarity = 0.9, genres = listOf(18, 10749), countries = listOf("KR"))
        val y = movie(similarity = 0.8, genres = listOf(18), countries = listOf("US"))
        val z = movie(similarity = 0.7, genres = listOf(35), countries = listOf("KR"))
        setRates(exampleRates)

        val onboarding = preference(genreIds = listOf(18, 35), clicks = clicks)
        val result = search(spec(preference = onboarding))
        // 장르 점수: 로맨스 1, 드라마 (4/7 ÷ 0.46 − 1) ÷ 2. 국가 점수: KR (5/7 ÷ 0.271 − 1) ÷ 2, US 0.
        val drama = (4.0 / 7 / 0.46 - 1) / 2
        val kr = (5.0 / 7 / 0.271 - 1) / 2
        near(0.7 * (0.5 * 1 + 0.5 * 1) + 0.3 * (0 * 0 + 1 * kr), preferenceOf(result, x), "X")
        near(0.7 * (0.5 * 1 + 0.5 * drama), preferenceOf(result, y), "Y")
        near(0.945, preferenceOf(result, x), "X(정의서의 반올림 값)", 1e-3)
        near(0.39235, preferenceOf(result, y), "Y(정의서의 반올림 값)", 1e-3)
        assertEquals(5, basis(result).path("clicked_count").asInt())
        near(0.5, basis(result).path("genre_trust").asDouble(), "장르 신뢰도: 온보딩 장르가 있어 상한 0.5")
        near(1.0, basis(result).path("country_trust").asDouble(), "국가 신뢰도: 온보딩 국가가 없어 상한 1")
        assertEquals("2026-12-09T01:02:03Z", basis(result).path("base_rates_counted_at").asText())

        // Z: 질문에 국가 조건이 있어 국가 항을 끈다. 코미디는 1편이고 배율도 1 이하라 클릭 점수가 0이다.
        val countryOff = search(spec(preference = onboarding + mapOf("country_enabled" to false)))
        near(0.35, preferenceOf(countryOff, z), "Z")
        // 끈 요청에서도 신뢰도는 4.3절대로 계산한다(5절).
        near(1.0, basis(countryOff).path("country_trust").asDouble(), "끈 항목의 신뢰도")

        // 점수의 합은 v2와 같은 식이다.
        result.path("relevance").forEach {
            val p = it.path("score_parts")
            near(0.85 * p.path("semantic").asDouble() + 0.15 * p.path("popularity").asDouble() + 0.20 * p.path("preference").asDouble(), it.path("score").asDouble(), "score 합", 1e-6)
        }
    }

    @Test
    fun `장르나 국가를 끄면 온보딩과 클릭의 그 항이 모두 0이고 나머지를 다시 나누지 않는다`() {
        val clicks = exampleClicks()
        val x = movie(similarity = 0.9, genres = listOf(18, 10749), countries = listOf("KR"))
        setRates(exampleRates)
        val kr = (5.0 / 7 / 0.271 - 1) / 2
        fun prefOf(genre: Boolean, country: Boolean) =
            preferenceOf(search(spec(preference = preference(genreIds = listOf(18), countryCodes = listOf("KR"), clicks = clicks, genreEnabled = genre, countryEnabled = country))), x)

        near(0.7 * 1 + 0.3 * (0.5 * 1 + 0.5 * kr), prefOf(genre = true, country = true), "둘 다 켬")
        near(0.7 * 1, prefOf(genre = true, country = false), "장르만")
        near(0.3 * (0.5 * 1 + 0.5 * kr), prefOf(genre = false, country = true), "국가만")
        near(0.0, prefOf(genre = false, country = false), "둘 다 끔")
    }

    @Test
    fun `누른 작품이 최소 편수보다 적은 장르는 드물어도 점수가 0이다`() {
        val western = movie(similarity = null, genres = listOf(37))
        val dramas = (1..4).map { movie(similarity = null, genres = listOf(18)) }
        val candidate = movie(similarity = 0.9, genres = listOf(37))
        setRates(mapOf(("genre" to "37") to (1 to 100), ("genre" to "18") to (46 to 100)))

        val one = search(spec(preference = preference(clicks = listOf(western to 1) + dramas.map { it to 1 })))
        near(0.0, preferenceOf(one, candidate), "서부 1편")

        val secondWestern = movie(similarity = null, genres = listOf(37))
        val two = search(spec(preference = preference(clicks = listOf(western to 1, secondWestern to 1) + dramas.take(3).map { it to 1 })))
        // 서부 2편: 클릭 비율 0.4, 배율 40 → min(19.5, 1.33, 1) = 1. 온보딩 장르가 없어 신뢰도 상한은 1, 5편이라 1이다.
        near(0.7, preferenceOf(two, candidate), "서부 2편")
    }

    @Test
    fun `관심 없음은 장르 무게에서 1씩 빼고 전체 무게에는 넣지 않는다`() {
        val romances = (1..2).map { movie(similarity = null, genres = listOf(10749)) }
        val dramas = (1..3).map { movie(similarity = null, genres = listOf(18)) }
        val ignoredRomances = (1..2).map { movie(similarity = null, genres = listOf(10749)) }
        val candidate = movie(similarity = 0.9, genres = listOf(10749))
        setRates(mapOf(("genre" to "10749") to (10 to 100), ("genre" to "18") to (46 to 100)))
        val clicks = romances.map { it to 1 } + dramas.map { it to 1 }

        // 무게 2, 전체 5: 비율 0.4, 배율 4 → min(1.5, 1.33, 1) = 1
        near(0.7, preferenceOf(search(spec(preference = preference(clicks = clicks))), candidate), "관심 없음 없음")
        // 무게 2 − 2 = 0 → 0
        near(0.0, preferenceOf(search(spec(preference = preference(clicks = clicks, ignored = ignoredRomances))), candidate), "관심 없음 2편")
        // 무게 2 − 1 = 1, 전체 5: 비율 0.2, 배율 2 → min(0.5, 0.667, 1) = 0.5
        near(0.7 * 0.5, preferenceOf(search(spec(preference = preference(clicks = clicks, ignored = ignoredRomances.take(1)))), candidate), "관심 없음 1편", 1e-9)
    }

    @Test
    fun `같은 묶음의 장르 번호가 두 개 붙은 작품은 한 번만 센다`() {
        // 클릭: [14, 878] 무게 1, [14] 무게 1, [18] 무게 2. 전체 4, SF·판타지(키 14) 무게 2 → 비율 0.5.
        // 두 번 세면 무게 3이 되어 비율 0.75가 된다.
        val both = movie(similarity = null, genres = listOf(14, 878))
        val fantasy = movie(similarity = null, genres = listOf(14))
        val drama = movie(similarity = null, genres = listOf(18))
        val candidate = movie(similarity = 0.9, genres = listOf(10765)) // TV의 SF·판타지 번호도 같은 키다
        setRates(mapOf(("genre" to "14") to (25 to 100), ("genre" to "18") to (46 to 100)))

        val result = search(spec(preference = preference(clicks = listOf(both to 1, fantasy to 1, drama to 2))))
        // 배율 2 → (2 − 1) ÷ 2 = 0.5. 신뢰도 3/5 = 0.6.
        near(0.7 * 0.6 * 0.5, preferenceOf(result, candidate), "SF·판타지")
    }

    @Test
    fun `기준 비율을 다시 세면 검색 가능한 작품만 세고 장르 묶음을 한 번만 센다`() {
        movie(genres = listOf(14, 878), countries = listOf("US", "GB"))
        movie(genres = listOf(10765), countries = listOf("US"))
        movie(genres = listOf(28))
        tv(genres = listOf(10759, 28))
        tv(genres = listOf(10768), countries = listOf("KR"))
        movie(genres = listOf(18), countries = listOf("KR"), searchable = false)
        refresh()

        val rows = db.queryForList("select dimension, key, content_count, total_count from rag.preference_base_rates order by dimension, key")
            .map { "${it["dimension"]}/${it["key"]}/${it["content_count"]}/${it["total_count"]}" }
        assertEquals(
            listOf("country/GB/1/5", "country/KR/1/5", "country/US/2/5", "genre/10752/1/5", "genre/14/2/5", "genre/28/2/5"),
            rows,
        )

        db.execute("truncate catalog.contents cascade")
        refresh()
        assertEquals(0, db.queryForObject("select count(*) from rag.preference_base_rates", Int::class.java))
    }

    @Test
    fun `신뢰도는 온보딩 값이 있는 항목만 상한을 두고 장르와 국가에 따로 적용한다`() {
        val clicked = (1..10).map { movie(similarity = null, genres = listOf(18), countries = listOf("KR")) }
        movie(genres = listOf(18), countries = listOf("KR"))
        refresh()
        fun trust(genres: List<Int>, countries: List<String>, count: Int): Pair<Double, Double> {
            val b = basis(search(spec(preference = preference(genreIds = genres, countryCodes = countries, clicks = clicked.take(count).map { it to 1 }))))
            assertEquals(count, b.path("clicked_count").asInt())
            return b.path("genre_trust").asDouble() to b.path("country_trust").asDouble()
        }
        assertEquals(0.5 to 1.0, trust(listOf(18), emptyList(), 5))
        assertEquals(1.0 to 0.5, trust(emptyList(), listOf("KR"), 10))
        assertEquals(0.4 to 0.4, trust(listOf(18), emptyList(), 2))
        assertEquals(1.0 to 1.0, trust(emptyList(), emptyList(), 10))
    }

    @Test
    fun `작품 표에 없는 ID는 오류 없이 빠지고 누른 작품 수와 전체 무게에 들어가지 않는다`() {
        val clicks = exampleClicks()
        val x = movie(similarity = 0.9, genres = listOf(18, 10749), countries = listOf("KR"))
        setRates(exampleRates)
        val base = search(spec(preference = preference(genreIds = listOf(18, 35), clicks = clicks)))
        val withMissing = search(
            spec(preference = preference(genreIds = listOf(18, 35), clicks = clicks + (UUID.randomUUID() to 100), ignored = listOf(UUID.randomUUID()))),
        )
        assertEquals(5, basis(withMissing).path("clicked_count").asInt())
        near(preferenceOf(base, x), preferenceOf(withMissing, x), "없는 작품을 더해도 같다")
    }

    @Test
    fun `검색 가능하지 않은 작품의 클릭도 센다`() {
        val hidden = (1..2).map { movie(similarity = null, genres = listOf(10749), searchable = false) }
        val candidate = movie(similarity = 0.9, genres = listOf(10749))
        setRates(mapOf(("genre" to "10749") to (10 to 100)))
        val result = search(spec(preference = preference(clicks = hidden.map { it to 1 })))
        assertEquals(2, basis(result).path("clicked_count").asInt())
        // 비율 1, 배율 10 → 1. 신뢰도 2/5.
        near(0.7 * 0.4, preferenceOf(result, candidate), "숨긴 작품의 클릭")
    }

    @Test
    fun `유명작 후보에도 클릭 취향을 매긴다`() {
        val clicks = (1..5).map { movie(similarity = null, genres = listOf(10749)) }
        val anchor = movie(similarity = 0.99, voteCount = 5000)
        // liked의 정규화 의미는 0이고 other는 약 0.095라서, 취향 0.7 × 0.20 = 0.14가 순서를 바꾼다.
        val liked = movie(similarity = 0.78, voteCount = 5000, genres = listOf(10749))
        val other = movie(similarity = 0.8, voteCount = 5000)
        setRates(mapOf(("genre" to "10749") to (10 to 100)))

        val result = search(spec(relevanceLimit = 1, famousLimit = 2, preference = preference(clicks = clicks.map { it to 1 })))
        assertEquals(listOf(anchor), ids(result))
        assertEquals(listOf(liked, other), ids(result, "famous"))
        near(0.7, preferenceOf(result, liked), "유명작의 취향")
        result.path("famous").forEach {
            val p = it.path("score_parts")
            assertTrue(p.path("popularity").isNull)
            near(p.path("semantic").asDouble() + 0.20 * p.path("preference").asDouble(), it.path("score").asDouble(), "유명작 score")
        }
    }

    // 뺄 나라·원어 (3.3절, 3.4절) -------------------------------------------------------------

    @Test
    fun `countries_none은 그 나라가 하나라도 붙은 작품을 빼고 국가가 없는 작품은 통과시킨다`() {
        val kr = movie(similarity = 0.9, countries = listOf("KR"))
        movie(similarity = 0.8, countries = listOf("JP"))
        movie(similarity = 0.7, countries = listOf("KR", "JP"))
        val none = movie(similarity = 0.6)
        refresh()

        val result = search(spec(filters = mapOf("countries_none" to listOf("JP"))))
        assertEquals(listOf(kr, none), ids(result))
        assertEquals(listOf("countries_none"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })
        result.path("relevance").forEach {
            assertEquals(setOf("countries_none"), keys(it.path("filter_evidence")))
            assertTrue(it.path("filter_evidence").path("countries_none").isArray && it.path("filter_evidence").path("countries_none").isEmpty)
        }
        // 고른 나라와 같이 쓰면 둘 다 적용된다.
        assertEquals(listOf(kr), ids(search(spec(filters = mapOf("countries" to listOf("KR"), "countries_none" to listOf("JP"))))))
        // 같은 코드가 둘 다에 있으면 거절한다.
        assertInvalid(spec(filters = mapOf("countries" to listOf("KR", "JP"), "countries_none" to listOf("JP"))), "countries와 겹침")
        // 선호 국가와 겹치는 것은 거절하지 않는다.
        assertEquals(listOf(kr, none), ids(search(spec(filters = mapOf("countries_none" to listOf("JP")), preference = preference(countryCodes = listOf("JP"))))))
    }

    @Test
    fun `languages_none은 그 원어의 작품을 빼고 원어가 없는 작품은 통과시킨다`() {
        val ko = movie(similarity = 0.9, language = "ko")
        movie(similarity = 0.8, language = "zh")
        val cantonese = movie(similarity = 0.7, language = "cn")
        val unknown = movie(similarity = 0.6, language = null)
        refresh()

        val result = search(spec(filters = mapOf("languages_none" to listOf("zh"))))
        assertEquals(listOf(ko, cantonese, unknown), ids(result))
        result.path("relevance").forEach {
            assertTrue(it.path("filter_evidence").path("languages_none").isArray && it.path("filter_evidence").path("languages_none").isEmpty)
        }
        assertInvalid(spec(filters = mapOf("languages" to listOf("zh"), "languages_none" to listOf("zh"))), "languages와 겹침")
    }

    @Test
    fun `v2 함수는 뺄 나라·원어를 모른다`() {
        movie()
        refresh()
        for (key in listOf("countries_none", "languages_none")) {
            val v3 = spec(filters = mapOf(key to listOf(if (key == "countries_none") "JP" else "ja")))
            assertEquals("UNSUPPORTED_FILTER", errorCode(v2Spec(v3), key, function = "search_contents_v2"))
        }
    }

    // 인물 ID (3.5절) -------------------------------------------------------------------------

    private fun person(id: Long, name: String) = db.update("insert into catalog.people (person_id, name) values (?, ?)", id, name)

    private fun credited(work: UUID, person: Long, role: String) =
        // 출연 행에는 출연 순서가 있어야 한다. 시험의 인물 번호를 순서로 쓴다.
        db.update(
            "insert into catalog.content_credits (content_id, person_id, role, billing_order) values (?, ?, ?, ?)",
            work, person, role, if (role == "cast") person.toInt() else null,
        )

    private fun credit(id: Long, role: String? = null) =
        listOfNotNull("person_id" to id.toString(), role?.let { "role" to it }).toMap()

    private fun evidence(result: JsonNode, work: UUID, key: String): JsonNode =
        (result.path("relevance") + result.path("famous")).first { it.path("content_id").asText() == work.toString() }
            .path("filter_evidence").path(key)

    @Test
    fun `person_credits의 director는 그 ID가 연출한 영화만 찾는다`() {
        person(1, "감독")
        person(2, "감독") // 이름이 같은 다른 사람
        val directed = movie(similarity = 0.9).also { credited(it, 1, "director") }
        movie(similarity = 0.8).also { credited(it, 1, "cast") }
        movie(similarity = 0.7).also { credited(it, 2, "director") }
        tv(similarity = 0.6).also { credited(it, 1, "director") }
        tv(similarity = 0.5).also { credited(it, 1, "creator") }
        movie(similarity = 0.4)
        val both = movie(similarity = 0.3, voteCount = 50_000).also { credited(it, 1, "director"); credited(it, 1, "cast") }
        refresh()

        val result = search(spec(filters = mapOf("person_credits" to listOf(credit(1, "director")))))
        assertEquals(setOf(directed, both), ids(result).toSet())
        assertEquals(listOf("person_credits"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })
        result.path("relevance").forEach {
            assertEquals(mapper.readTree("""{"person_credits": [{"person_id": "1", "role": "director"}]}"""), it.path("filter_evidence"))
        }
        // 유명작 후보에도 같은 조건이 걸린다. 출연만 한 유명작은 나오지 않는다.
        movie(similarity = 0.95, voteCount = 60_000).also { credited(it, 1, "cast") }
        val famous = search(spec(filters = mapOf("person_credits" to listOf(credit(1, "director"))), relevanceLimit = 1, famousLimit = 5))
        assertTrue((ids(famous) + ids(famous, "famous")).all { it in setOf(directed, both) })
        assertTrue(both in ids(famous) + ids(famous, "famous"))
        // 다른 조건과 함께 보내면 모두 만족해야 한다.
        assertEquals(
            emptyList<UUID>(),
            ids(search(spec(filters = mapOf("person_credits" to listOf(credit(1, "director")), "media" to "tv")))),
        )
    }

    @Test
    fun `person_credits의 role을 생략하면 출연작과 영화 연출작을 찾고 제작자는 보지 않는다`() {
        person(1, "감독 겸 배우")
        person(2, "다른 감독")
        val directed = movie(similarity = 0.9).also { credited(it, 1, "director") }
        val acted = movie(similarity = 0.8).also { credited(it, 1, "cast") }
        val actedTv = tv(similarity = 0.7).also { credited(it, 1, "cast") }
        tv(similarity = 0.6).also { credited(it, 1, "director") }
        tv(similarity = 0.5).also { credited(it, 1, "creator") }
        val other = movie(similarity = 0.4).also { credited(it, 2, "director"); credited(it, 1, "cast") }
        movie(similarity = 0.3).also { credited(it, 2, "cast") }
        refresh()

        assertEquals(setOf(directed, acted, actedTv, other), ids(search(spec(filters = mapOf("person_credits" to listOf(credit(1)))))).toSet())

        // 항목이 여러 개면 하나라도 맞으면 통과하고, 근거는 요청 순서이며 role을 생략한 항목은 role 없이 나온다.
        val result = search(spec(filters = mapOf("person_credits" to listOf(credit(2, "director"), credit(1)))))
        assertEquals(setOf(directed, acted, actedTv, other), ids(result).toSet())
        assertEquals(mapper.readTree("""[{"person_id": "2", "role": "director"}, {"person_id": "1"}]"""), evidence(result, other, "person_credits"))
        assertEquals(mapper.readTree("""[{"person_id": "1"}]"""), evidence(result, acted, "person_credits"))
    }

    @Test
    fun `people과 person_credits를 함께 보내면 하나라도 맞는 작품이 나오고 맞지 않은 쪽의 근거는 빈 배열이다`() {
        person(1, "감독")
        person(2, "배 우")
        val directed = movie(similarity = 0.9).also { credited(it, 1, "director") }
        val acted = tv(similarity = 0.8).also { credited(it, 2, "cast") }
        val both = movie(similarity = 0.7).also { credited(it, 1, "director"); credited(it, 2, "cast") }
        movie(similarity = 0.6).also { credited(it, 1, "cast") }
        movie(similarity = 0.5)
        refresh()

        val names = listOf("배우")
        val credits = listOf(credit(1, "director"))
        val result = search(spec(filters = mapOf("people" to names, "person_credits" to credits)))
        assertEquals(setOf(directed, acted, both), ids(result).toSet())
        assertEquals(listOf("people", "person_credits"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })
        fun check(work: UUID, people: List<String>, matched: List<Map<String, String>>) {
            assertEquals(mapper.valueToTree<JsonNode>(people), evidence(result, work, "people"))
            assertEquals(mapper.valueToTree<JsonNode>(matched), evidence(result, work, "person_credits"))
        }
        check(directed, emptyList(), credits)
        check(acted, names, emptyList())
        check(both, names, credits)

        // 한쪽만 보내면 그 조건만 적용한다.
        assertEquals(setOf(acted, both), ids(search(spec(filters = mapOf("people" to names)))).toSet())
        assertEquals(setOf(directed, both), ids(search(spec(filters = mapOf("person_credits" to credits)))).toSet())
    }

    @Test
    fun `없는 인물 ID는 오류 없이 0건이고 v2 함수는 person_credits를 모른다`() {
        person(1, "감독")
        val directed = movie().also { credited(it, 1, "director") }
        refresh()

        val missing = spec(filters = mapOf("person_credits" to listOf(credit(404, "director"))), famousLimit = 5)
        val result = search(missing)
        assertEquals("OK", result.path("status").asText())
        assertTrue(ids(result).isEmpty() && ids(result, "famous").isEmpty())
        assertEquals(listOf(directed), ids(search(spec(filters = mapOf("person_credits" to listOf(credit(404), credit(1)))))))
        assertEquals("UNSUPPORTED_FILTER", errorCode(v2Spec(missing), function = "search_contents_v2"))
    }

    // 입력 거절 (3.1절, 3.2절, 6절) ------------------------------------------------------------

    @Test
    fun `preference와 새 필터의 누락, null, 타입, 형식, 범위, 중복, 겹침은 INVALID_SEARCH_INPUT이다`() {
        val clicked = movie(similarity = null)
        movie()
        refresh()
        val base = spec(preference = preference(clicks = listOf(clicked to 1)))
        val id = "\"${UUID.randomUUID()}\""
        val cases = mapOf(
            "genre_ids 누락" to (listOf("preference", "genre_ids") to null),
            "country_codes 누락" to (listOf("preference", "country_codes") to null),
            "clicks 누락" to (listOf("preference", "clicks") to null),
            "ignored_content_ids 누락" to (listOf("preference", "ignored_content_ids") to null),
            "genre_enabled 누락" to (listOf("preference", "genre_enabled") to null),
            "country_enabled 누락" to (listOf("preference", "country_enabled") to null),
            "clicks null" to (listOf("preference", "clicks") to "null"),
            "country_codes null" to (listOf("preference", "country_codes") to "null"),
            "country_enabled 문자열" to (listOf("preference", "country_enabled") to "\"true\""),
            "시대 키 release_date_ranges" to (listOf("preference", "release_date_ranges") to "[]"),
            "시대 키 era_enabled" to (listOf("preference", "era_enabled") to "false"),
            "모르는 키" to (listOf("preference", "other") to "1"),
            "country_codes 소문자" to (listOf("preference", "country_codes") to "[\"kr\"]"),
            "country_codes 중복" to (listOf("preference", "country_codes") to "[\"KR\", \"KR\"]"),
            "country_codes 숫자" to (listOf("preference", "country_codes") to "[1]"),
            "clicks 원소가 문자열" to (listOf("preference", "clicks") to "[$id]"),
            "clicks 원소에 모르는 키" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 1, \"at\": 1}]"),
            "clicks weight 누락" to (listOf("preference", "clicks") to "[{\"content_id\": $id}]"),
            "clicks content_id 누락" to (listOf("preference", "clicks") to "[{\"weight\": 1}]"),
            "clicks weight 0" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 0}]"),
            "clicks weight 101" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 101}]"),
            "clicks weight 소수" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 1.5}]"),
            "clicks weight 음수" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": -1}]"),
            "clicks weight 문자열" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": \"1\"}]"),
            "clicks weight 큰 수" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 99999999999}]"),
            "clicks content_id 형식" to (listOf("preference", "clicks") to "[{\"content_id\": \"abc\", \"weight\": 1}]"),
            "clicks 중복" to (listOf("preference", "clicks") to "[{\"content_id\": $id, \"weight\": 1}, {\"content_id\": ${id.uppercase()}, \"weight\": 3}]"),
            "clicks와 관심 없음 겹침" to (listOf("preference", "ignored_content_ids") to "[\"$clicked\"]"),
            "관심 없음 중복" to (listOf("preference", "ignored_content_ids") to "[$id, $id]"),
            "관심 없음 형식" to (listOf("preference", "ignored_content_ids") to "[\"abc\"]"),
            "countries_none 빈 배열" to (listOf("filters", "countries_none") to "[]"),
            "countries_none 소문자" to (listOf("filters", "countries_none") to "[\"jp\"]"),
            "countries_none 중복" to (listOf("filters", "countries_none") to "[\"JP\", \"JP\"]"),
            "countries_none 문자열" to (listOf("filters", "countries_none") to "\"JP\""),
            "languages_none 빈 배열" to (listOf("filters", "languages_none") to "[]"),
            "languages_none 대문자" to (listOf("filters", "languages_none") to "[\"JA\"]"),
            "languages_none 세 글자" to (listOf("filters", "languages_none") to "[\"jpn\"]"),
            "person_credits 빈 배열" to (listOf("filters", "person_credits") to "[]"),
            "person_credits null" to (listOf("filters", "person_credits") to "null"),
            "person_credits 객체" to (listOf("filters", "person_credits") to "{\"person_id\": \"1\"}"),
            "person_credits 원소가 문자열" to (listOf("filters", "person_credits") to "[\"1\"]"),
            "person_credits 원소가 null" to (listOf("filters", "person_credits") to "[null]"),
            "person_id 누락" to (listOf("filters", "person_credits") to "[{\"role\": \"director\"}]"),
            "person_id 숫자" to (listOf("filters", "person_credits") to "[{\"person_id\": 1}]"),
            "person_id null" to (listOf("filters", "person_credits") to "[{\"person_id\": null}]"),
            "person_id 0" to (listOf("filters", "person_credits") to "[{\"person_id\": \"0\"}]"),
            "person_id 앞자리 0" to (listOf("filters", "person_credits") to "[{\"person_id\": \"01\"}]"),
            "person_id 19자리" to (listOf("filters", "person_credits") to "[{\"person_id\": \"${"9".repeat(19)}\"}]"),
            "person_id 줄바꿈" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\\n\"}]"),
            "person_id 중복" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\"}, {\"person_id\": \"1\"}]"),
            "person_id 중복, 역할만 다름" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\"}, {\"person_id\": \"1\", \"role\": \"director\"}]"),
            "role null" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\", \"role\": null}]"),
            "role cast" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\", \"role\": \"cast\"}]"),
            "role 대문자" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\", \"role\": \"Director\"}]"),
            "person_credits 원소에 모르는 키" to (listOf("filters", "person_credits") to "[{\"person_id\": \"1\", \"name\": \"a\"}]"),
        )
        for ((label, change) in cases) assertInvalid(mutated(base, change.first, change.second), label)
        assertInvalid(mutated(base, listOf("contract_version"), "\"rag-search-v2\""), "v2의 계약 형식")
    }

    @Test
    fun `입력 상한마다 상한 값은 통과하고 상한보다 1 큰 값은 거절한다`() {
        movie()
        refresh()
        fun clicks(count: Int, weight: Int = 1) = (1..count).map { UUID.randomUUID() to weight }
        fun ignored(count: Int) = (1..count).map { UUID.randomUUID() }
        fun codes(count: Int) = (0 until count).map { "${'A' + it / 26}${'A' + it % 26}" }
        fun languages(count: Int) = (0 until count).map { "${'a' + it / 26}${'a' + it % 26}" }

        search(spec(preference = preference(clicks = clicks(30), ignored = ignored(200), countryCodes = codes(100))))
        search(spec(preference = preference(clicks = clicks(1, 100) + clicks(1, 1))))
        search(spec(filters = mapOf("countries_none" to codes(100), "languages_none" to languages(100))))

        assertInvalid(spec(preference = preference(clicks = clicks(31))), "clicks 31개")
        assertInvalid(spec(preference = preference(ignored = ignored(201))), "관심 없음 201개")
        assertInvalid(spec(preference = preference(countryCodes = codes(101))), "country_codes 101개")
        assertInvalid(spec(filters = mapOf("countries_none" to codes(101))), "countries_none 101개")
        assertInvalid(spec(filters = mapOf("languages_none" to languages(101))), "languages_none 101개")

        fun people(count: Int) = (1..count).map { credit(it.toLong()) }
        search(spec(filters = mapOf("person_credits" to people(100))))
        search(spec(filters = mapOf("person_credits" to listOf(credit(999_999_999_999_999_999)))))
        assertInvalid(spec(filters = mapOf("person_credits" to people(101))), "person_credits 101개")
    }

    // 정책과 기준 비율 (1절, 4.4절, 6절) --------------------------------------------------------

    @Test
    fun `기준 비율 표가 비면 POLICY_VERSION_UNAVAILABLE이다`() {
        movie()
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(), "빈 표"))
        refresh()
        search(spec())
    }

    @Test
    fun `v3 함수는 v3의 식을 쓰는 활성 정책만 받고 v2 함수는 v3의 정책을 받지 않는다`() {
        movie()
        refresh()
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "rag-rerank-v2"), "v3에 v2 정책"))
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "rag-rerank-v1"), "v3에 v1 정책"))
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "unknown-policy"), "없는 정책"))
        val v2WithV3Policy = v2Spec(spec()).put("policy_version", "rag-rerank-v3")
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(v2WithV3Policy, "v2에 v3 정책", function = "search_contents_v2"))

        // #154의 시험처럼 값을 바꾼 정책을 만들어 활성 표시를 옮기면 그 정책으로 검색한다.
        db.update(
            "insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, preference_weight, " +
                "preference_genre_weight, preference_country_weight, click_boost_cap, click_min_count, click_share_basis, click_trust_cap, " +
                "click_trust_basis, is_active) values ('rag-rerank-v3.1', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.5, 0.5, 4, 3, 0.2, 0.6, 10, false)",
        )
        try {
            assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "rag-rerank-v3.1"), "비활성 정책"))
            db.update("update rag.rerank_policies set is_active = false where policy_version = 'rag-rerank-v3'")
            db.update("update rag.rerank_policies set is_active = true where policy_version = 'rag-rerank-v3.1'")
            assertEquals("rag-rerank-v3.1", search(spec(policyVersion = "rag-rerank-v3.1")).path("metadata").path("policy_version").asText())
            assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(), "비활성이 된 rag-rerank-v3"))
        } finally {
            db.update("update rag.rerank_policies set is_active = false where policy_version = 'rag-rerank-v3.1'")
            db.update("update rag.rerank_policies set is_active = true where policy_version = 'rag-rerank-v3'")
            db.update("delete from rag.rerank_policies where policy_version = 'rag-rerank-v3.1'")
        }
    }

    @Test
    fun `정책 표는 v1·v2 행을 그대로 두고 v3 행은 v3의 열만 쓴다`() {
        val v3 = db.queryForMap("select * from rag.rerank_policies where policy_version = 'rag-rerank-v3'")
        assertEquals("minmax_pool_v3", v3["cosine_transform"])
        assertEquals(true, v3["is_active"])
        assertEquals(
            "0.8500/0.1500/0.2000/0.7000/0.3000/3.0000/2/0.3000/0.5000/5",
            listOf(
                "semantic_weight", "quality_weight", "preference_weight", "preference_genre_weight", "preference_country_weight",
                "click_boost_cap", "click_min_count", "click_share_basis", "click_trust_cap", "click_trust_basis",
            ).joinToString("/") { v3[it].toString() },
        )
        assertEquals(null, v3["preference_era_weight"])
        assertEquals(null, v3["vote_count_cap"])

        val v2 = db.queryForMap("select * from rag.rerank_policies where policy_version = 'rag-rerank-v2'")
        assertEquals("0.8500/0.1500/0.2000/0.7000/0.3000", listOf("semantic_weight", "quality_weight", "preference_weight", "preference_genre_weight", "preference_era_weight").joinToString("/") { v2[it].toString() })
        assertEquals(true, v2["is_active"])
        assertEquals(null, v2["preference_country_weight"])

        fun rejected(sql: String) = assertTrue(runCatching { db.update(sql) }.isFailure, "허용됐습니다: $sql")
        val columns = "policy_version, cosine_transform, semantic_weight, quality_weight, preference_weight, preference_genre_weight, " +
            "preference_country_weight, click_boost_cap, click_min_count, click_share_basis, click_trust_cap, click_trust_basis, is_active"
        // 같은 식의 활성 정책은 하나뿐이다.
        rejected("insert into rag.rerank_policies ($columns) values ('second-v3', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 3, 2, 0.3, 0.5, 5, true)")
        // 식에 맞지 않는 열 조합과 범위 밖의 값은 거절한다.
        rejected("insert into rag.rerank_policies ($columns, preference_era_weight) values ('v3-with-era', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 3, 2, 0.3, 0.5, 5, false, 0.3)")
        rejected("insert into rag.rerank_policies ($columns) values ('v3-cap-1', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 1, 2, 0.3, 0.5, 5, false)")
        rejected("insert into rag.rerank_policies ($columns) values ('v3-share-0', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 3, 2, 0, 0.5, 5, false)")
        rejected("insert into rag.rerank_policies ($columns) values ('v3-min-0', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 3, 0, 0.3, 0.5, 5, false)")
        rejected("insert into rag.rerank_policies ($columns) values ('v3-trust-basis-0', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, 0.3, 3, 2, 0.3, 0.5, 0, false)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, preference_weight, preference_genre_weight, preference_era_weight, preference_country_weight, is_active) values ('v2-with-country', 'minmax_pool_v1', 0.85, 0.15, 0.2, 0.7, 0.3, 0.3, false)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, preference_weight, preference_genre_weight, is_active) values ('v3-without-click', 'minmax_pool_v3', 0.85, 0.15, 0.2, 0.7, false)")
    }

    // 권한 -----------------------------------------------------------------------------------

    @Test
    fun `호출자 역할은 v3 함수만 실행할 수 있고 기준 비율 표와 보조 함수는 쓸 수 없다`() {
        val film = movie(countries = listOf("KR"))
        refresh()
        val role = asRole(callerRole)
        assertEquals(listOf(film), ids(search(spec(filters = mapOf("countries_none" to listOf("JP"))), role)))

        val denied = listOf(
            "select count(*) from rag.preference_base_rates",
            "select rag.refresh_preference_base_rates()",
            "select rag.preference_genre_key(878)",
            "delete from rag.preference_base_rates",
        )
        for (sql in denied) {
            val result = runCatching { role.execute(sql) }
            assertEquals("42501", (result.exceptionOrNull()?.cause as? PSQLException)?.sqlState, "허용됐습니다: $sql")
        }
    }

    @Test
    fun `v3 함수는 PUBLIC이 실행할 수 없고 소유자는 기준 비율 표를 읽기만 하는 전용 역할이다`() {
        fun grantees(function: String) = db.queryForList(
            "select coalesce(r.rolname, 'PUBLIC') from pg_proc p cross join lateral aclexplode(p.proacl) a left join pg_roles r on r.oid = a.grantee " +
                "where p.proname = ? and a.privilege_type = 'EXECUTE'",
            String::class.java, function,
        ).toSet()
        assertEquals(setOf(definerRole, callerRole), grantees("search_contents_v3"))
        assertEquals(setOf("postgres", definerRole), grantees("preference_genre_key"))
        assertEquals(setOf("postgres"), grantees("refresh_preference_base_rates"))

        val function = db.queryForMap(
            "select r.rolname as owner, p.prosecdef as definer, p.proconfig::text as config from pg_proc p " +
                "join pg_namespace n on n.oid = p.pronamespace join pg_roles r on r.oid = p.proowner " +
                "where n.nspname = 'rag' and p.proname = 'search_contents_v3'",
        )
        assertEquals(definerRole, function["owner"])
        assertEquals(true, function["definer"])
        // V30(이슈 #74): 함수 안에서 nested loop 결합을 끈다. 함수를 다시 정의할 때 이 설정이 빠지면 여기서 걸린다.
        assertEquals("{\"search_path=pg_catalog, pg_temp\",enable_nestloop=off}", function["config"])
        assertFalse(db.queryForObject("select has_schema_privilege(?, 'rag', 'CREATE')", Boolean::class.java, definerRole)!!)

        val migrationUser = db.queryForObject("select current_user", String::class.java)
        for (helper in listOf("refresh_preference_base_rates", "preference_genre_key")) {
            val row = db.queryForMap(
                "select r.rolname as owner, p.prosecdef as definer, p.proconfig::text as config from pg_proc p " +
                    "join pg_namespace n on n.oid = p.pronamespace join pg_roles r on r.oid = p.proowner " +
                    "where n.nspname = 'rag' and p.proname = ?",
                helper,
            )
            assertEquals(migrationUser, row["owner"], "$helper 소유자")
            assertEquals(false, row["definer"], "$helper 실행 방식")
            if (helper == "refresh_preference_base_rates") {
                assertEquals("{\"search_path=pg_catalog, pg_temp\"}", row["config"])
            }
        }

        val owner = asRole(definerRole)
        owner.queryForObject("select count(*) from rag.preference_base_rates", Int::class.java)
        for (sql in listOf("delete from rag.preference_base_rates", "select rag.refresh_preference_base_rates()")) {
            val result = runCatching { owner.execute(sql) }
            assertEquals("42501", (result.exceptionOrNull()?.cause as? PSQLException)?.sqlState, "허용됐습니다: $sql")
        }
    }
}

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
 * V21: rag.search_contents_v2의 기준 작품(reference_titles, reference_weight)과 제목 제외(exclude_titles).
 * 근거는 ureka-docs db/erd-v1.1/17_검색함수_v2_인터페이스_정의서.md 3.5절·5절·6절·8.1절이다 (이슈 #56).
 * 주석의 "N절"은 이 정의서의 절 번호다.
 *
 * 제목 입력이 없는 요청의 동작은 SearchContentsV2Test가 그대로 확인한다. 이 파일은 새 입력만 다룬다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchContentsV2TitleTest {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")

    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_search_contents_v2_title_test"
    private val callerRole = "${temporary}_recommend_search"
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
    }

    @AfterEach
    fun closeRoleConnections() {
        roleSources.forEach { it.destroy() }
        roleSources.clear()
    }

    // 벡터 도우미 -----------------------------------------------------------------------------

    /** 축 번호와 값으로 만든 1024차원 벡터. 길이는 1로 맞춘다. */
    private fun unit(vararg parts: Pair<Int, Double>): DoubleArray {
        val raw = DoubleArray(1024)
        parts.forEach { (index, value) -> raw[index] = value }
        val norm = sqrt(raw.sumOf { it * it })
        return DoubleArray(1024) { raw[it] / norm }
    }

    private fun axis(index: Int) = unit(index to 1.0)

    private fun text(vector: DoubleArray) = vector.joinToString(",", "[", "]")

    private fun dot(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { a[it] * b[it] }

    /**
     * 3.5절의 섞는 식을 함수와 따로 계산한 기대 벡터(8.1절).
     * 질의와 기준 작품의 벡터는 길이 1이고, 기준 작품 여러 편은 산술 평균을 낸 뒤 다시 길이를 맞추지 않는다.
     */
    private fun mix(query: DoubleArray, references: List<DoubleArray>, weight: Double): DoubleArray {
        val mean = DoubleArray(1024) { i -> references.sumOf { it[i] } / references.size }
        val mixed = DoubleArray(1024) { (1 - weight) * query[it] + weight * mean[it] }
        val norm = sqrt(mixed.sumOf { it * it })
        return DoubleArray(1024) { mixed[it] / norm }
    }

    private val q = axis(0)

    // 데이터 도우미 ---------------------------------------------------------------------------

    /** 영화 한 편. [vector]가 null이면 검색 문서와 벡터를 만들지 않는다. */
    private fun work(
        title: String,
        vector: DoubleArray? = axis(9),
        originalTitle: String? = null,
        aliases: List<String> = emptyList(),
        voteCount: Int = 100,
        adult: Boolean = false,
        searchable: Boolean = true,
        mediaType: String = "movie",
        id: UUID = UUID.randomUUID(),
    ): UUID {
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at, vote_average, vote_count, original_language, is_adult) " +
                "values (?, 'MOVIE', ?, ?, 'overview', 2020, date '2020-06-15', ?, now(), ?, case when ? then null else now() end, 5, ?, 'en', ?)",
            id, title, originalTitle ?: "original-$id", mediaType, searchable, searchable, voteCount, adult,
        )
        if (mediaType == "movie") {
            db.update("insert into catalog.movie_details (content_id, runtime_minutes, certification_kr_normalized) values (?, 100, '12')", id)
        } else {
            db.update(
                "insert into catalog.tv_series_details (content_id, tv_type, number_of_seasons, number_of_episodes, certification_normalized) " +
                    "values (?, 'Scripted', 1, 10, '12')",
                id,
            )
        }
        db.update("insert into catalog.content_external_ids values (?, 'tmdb', ?, ?)", id, mediaType, externalId++)
        if (aliases.isNotEmpty()) db.update("insert into catalog.countries (country_code) values ('KR') on conflict do nothing")
        aliases.forEach {
            db.update("insert into catalog.content_alternative_titles (content_id, country_code, title, title_type) values (?, 'KR', ?, '')", id, it)
        }
        if (vector != null) {
            val documentId = db.queryForObject(
                "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, " +
                    "generation_status, generated_at, tags, situations) " +
                    "values (?, 1, 'title', repeat('a', 64), repeat('b', 64), 'completed', now(), array['tag'], array['situation']) returning document_id",
                Long::class.java, id,
            )!!
            db.update(
                "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, is_active, status, embedded_at) " +
                    "values (?, 'gemini-embedding-001', 1, repeat('c', 64), ?::vector, true, 'completed', now())",
                documentId, text(vector),
            )
        }
        return id
    }

    // 요청 도우미 -----------------------------------------------------------------------------

    private fun spec(
        referenceTitles: List<String>? = null,
        referenceWeight: Double? = if (referenceTitles != null) 0.5 else null,
        excludeTitles: List<String>? = null,
        filters: Map<String, Any?> = emptyMap(),
        relevanceLimit: Int = 10,
        famousLimit: Int = 0,
        excludedContentIds: List<UUID> = emptyList(),
        mappingVersion: String = "genre-map-v1",
        policyVersion: String = "rag-rerank-v2",
    ): ObjectNode {
        val node = mapper.valueToTree<ObjectNode>(
            mapOf(
                "contract_version" to "rag-search-v2",
                "mapping_version" to mappingVersion,
                "policy_version" to policyVersion,
                "embedding_profile" to mapOf(
                    "model" to "gemini-embedding-001", "dimension" to 1024, "document_format" to "title_text",
                    "query_task" to "RETRIEVAL_QUERY", "document_task" to "RETRIEVAL_DOCUMENT",
                ),
                "filter_groups" to emptyList<Any>(),
                "filters" to filters,
                "ott_provider_ids" to emptyList<String>(),
                "excluded_content_ids" to excludedContentIds.map { it.toString() },
                "preference" to mapOf(
                    "genre_ids" to emptyList<Int>(), "release_date_ranges" to emptyList<Any>(),
                    "genre_enabled" to false, "era_enabled" to false,
                ),
                "region" to "KR",
                "offer_type" to "flatrate",
                "relevance_limit" to relevanceLimit,
                "famous_limit" to famousLimit,
            ),
        )
        referenceTitles?.let { node.set<JsonNode>("reference_titles", mapper.valueToTree(it)) }
        referenceWeight?.let { node.put("reference_weight", it) }
        excludeTitles?.let { node.set<JsonNode>("exclude_titles", mapper.valueToTree(it)) }
        return node
    }

    private fun search(spec: JsonNode, jdbc: JdbcTemplate = db, vector: DoubleArray = q): JsonNode =
        mapper.readTree(
            jdbc.queryForObject("select rag.search_contents_v2(?::vector, ?::jsonb)::text", String::class.java, text(vector), mapper.writeValueAsString(spec)),
        )

    private fun ids(result: JsonNode, slot: String = "relevance") = result.path(slot).map { UUID.fromString(it.path("content_id").asText()) }

    private fun applied(result: JsonNode) = result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() }

    /** title_matches.reference를 (제목, content_id 또는 null)의 목록으로 읽는다. */
    private fun referenceMatches(result: JsonNode) = result.path("metadata").path("title_matches").path("reference").map {
        it.path("title").asText() to it.path("content_id").takeUnless { id -> id.isNull }?.asText()?.let(UUID::fromString)
    }

    private fun excludeMatches(result: JsonNode) = result.path("metadata").path("title_matches").path("exclude").map {
        it.path("title").asText() to it.path("content_ids").map { id -> UUID.fromString(id.asText()) }
    }

    /** 오류의 SQLSTATE가 22023인지 확인하고 DETAIL의 domain_code를 돌려준다. */
    private fun errorCode(spec: JsonNode, label: String = "", vector: DoubleArray = q): String? {
        val result = runCatching { search(spec, vector = vector) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertEquals("22023", psql?.sqlState, "SQLSTATE가 22023이 아닙니다: $label (${result.exceptionOrNull()})")
        return psql?.serverErrorMessage?.detail?.let { mapper.readTree(it).path("domain_code").asText(null) }
    }

    private fun assertInvalid(spec: JsonNode, label: String) = assertEquals("INVALID_SEARCH_INPUT", errorCode(spec, label), label)

    private fun with(base: ObjectNode, key: String, json: String?): ObjectNode {
        val copy = base.deepCopy()
        if (json == null) copy.remove(key) else copy.replace(key, mapper.readTree(json))
        return copy
    }

    private fun near(expected: Double, actual: Double, label: String, tolerance: Double = 1e-5) =
        assertTrue(abs(expected - actual) <= tolerance, "$label: 기대 $expected, 실제 $actual")

    // 지금과 같아야 하는 것 (8.1절) -------------------------------------------------------------

    @Test
    fun `제목 입력이 없는 요청에는 title_matches가 없고 capabilities에 이름 두 개만 늘어난다`() {
        work("아무 작품", axis(0))
        val metadata = search(spec()).path("metadata")

        assertEquals(
            setOf("result_count", "semantic_pool_size", "mapping_version", "policy_version", "embedding_profile", "capabilities"),
            metadata.fieldNames().asSequence().toSet(),
        )
        // 순서는 정의서의 예시(result_reference_none.example.json)와 같은 바이트 순서다.
        assertEquals(
            listOf(
                "countries", "episodes_max", "episodes_min", "exclude_titles", "excluded_content_ids", "filter_groups",
                "genres_all", "genres_any", "genres_none", "kids_safe", "languages", "media", "ott_provider_ids", "people",
                "rating_max", "reference_titles", "release_date_ranges", "release_year_max", "release_year_min",
                "runtime_max", "runtime_min", "seasons_max", "seasons_min",
            ),
            metadata.path("capabilities").path("filters").map { it.asText() },
        )
        assertTrue(metadata.path("capabilities").path("applied_filters").isEmpty)
    }

    // 기준 작품 (3.5절) -----------------------------------------------------------------------

    @Test
    fun `기준 작품이 있으면 질의와 기준 작품을 섞은 벡터로 찾고 기준 작품은 두 목록에 없다`() {
        val reference = work("인셉션", axis(1), voteCount = 5000)
        val nearQuery = work("질의와 가까운 작품", axis(0), voteCount = 2000)
        val nearReference = work("기준 작품과 가까운 작품", unit(1 to 1.0, 2 to 0.2), voteCount = 2000)
        val between = work("둘 사이의 작품", unit(0 to 1.0, 1 to 1.0), voteCount = 2000)

        // 기준 작품이 없으면 질의와 가장 가까운 작품이 맨 앞이다.
        assertEquals(nearQuery, ids(search(spec())).first())

        val result = search(spec(referenceTitles = listOf("인셉션"), famousLimit = 5))
        // 반반으로 섞은 벡터는 두 축의 가운데를 향하므로 둘 사이의 작품이 맨 앞이다.
        assertEquals(between, ids(result).first())
        assertEquals(setOf(nearQuery, nearReference, between), ids(result).toSet())
        assertFalse(reference in ids(result), "기준 작품이 관련도 후보에 있습니다")
        assertFalse(reference in ids(result, "famous"), "기준 작품이 유명작 후보에 있습니다")
        assertEquals(listOf("인셉션" to reference), referenceMatches(result))
        // reference_titles는 조건이 아니어서 applied_filters와 filter_evidence에 없다.
        assertTrue(applied(result).isEmpty())
        assertFalse(result.path("metadata").path("title_matches").has("exclude"))
    }

    @Test
    fun `섞은 벡터는 정의서의 식으로 따로 계산한 기대 벡터와 같다`() {
        val first = unit(1 to 1.0, 3 to 0.5)
        val second = unit(2 to 1.0, 4 to -0.3)
        work("기준 하나", first)
        work("기준 둘", second)
        val candidates = listOf(
            unit(0 to 1.0, 5 to 0.1), unit(1 to 1.0, 5 to 0.2), unit(2 to 1.0, 5 to 0.3), unit(0 to 1.0, 1 to 1.0, 2 to 1.0),
            unit(3 to 1.0, 0 to 0.2), unit(4 to 1.0, 1 to 0.4), unit(0 to -1.0, 2 to 0.5), axis(7),
        ).associateBy { work("후보", it) }
        // 질의 벡터는 길이가 1에서 조금 벗어나도 받는다(±0.01). 함수가 길이 1로 맞춘 뒤 섞는지 본다.
        val scaledQuery = DoubleArray(1024) { q[it] * 1.005 }

        for (weight in listOf(0.0, 0.3, 0.5, 1.0)) {
            val expected = mix(q, listOf(first, second), weight)
            val similarity = candidates.mapValues { dot(expected, it.value) }
            val low = similarity.values.min()
            val high = similarity.values.max()

            val result = search(spec(referenceTitles = listOf("기준 하나", "기준 둘"), referenceWeight = weight), vector = scaledQuery)
            assertEquals(candidates.size, result.path("relevance").size(), "weight=$weight")
            result.path("relevance").forEach {
                val id = UUID.fromString(it.path("content_id").asText())
                // 함수는 섞은 벡터를 돌려주지 않는다. 후보마다의 유사도를 풀 안에서 정규화한 값으로 대조한다.
                near((similarity.getValue(id) - low) / (high - low), it.path("score_parts").path("semantic").asDouble(), "weight=$weight, $id")
            }
        }
    }

    @Test
    fun `reference_weight가 0이면 질의만으로 찾되 기준 작품은 빼고 1이면 기준 작품만으로 찾는다`() {
        val reference = work("기준", axis(1))
        val nearQuery = work("질의와 가까운 작품", unit(0 to 1.0, 3 to 0.1))
        val nearReference = work("기준 작품과 가까운 작품", unit(1 to 1.0, 3 to 0.1))

        val zero = search(spec(referenceTitles = listOf("기준"), referenceWeight = 0.0))
        assertEquals(listOf(nearQuery, nearReference), ids(zero))
        assertFalse(reference in ids(zero))

        val one = search(spec(referenceTitles = listOf("기준"), referenceWeight = 1.0))
        assertEquals(listOf(nearReference, nearQuery), ids(one))
    }

    @Test
    fun `같은 제목이 여러 편이면 투표 수가 많은 한 편을 고르고 일치한 작품은 전부 뺀다`() {
        val popular = work("괴물", axis(1), voteCount = 900)
        val obscure = work("괴물", axis(2), voteCount = 10)
        val other = work("다른 작품", axis(1))

        val result = search(spec(referenceTitles = listOf("괴물"), referenceWeight = 1.0))
        assertEquals(listOf("괴물" to popular), referenceMatches(result))
        assertEquals(listOf(other), ids(result))
        assertFalse(obscure in ids(result), "고르지 않은 같은 제목의 작품이 후보에 있습니다")
    }

    @Test
    fun `투표 수도 같으면 content_id가 작은 쪽을 고른다`() {
        val small = UUID.fromString("00000000-0000-4000-8000-000000000001")
        val large = UUID.fromString("00000000-0000-4000-8000-000000000002")
        work("동점", axis(2), voteCount = 50, id = large)
        work("동점", axis(1), voteCount = 50, id = small)

        assertEquals(listOf("동점" to small), referenceMatches(search(spec(referenceTitles = listOf("동점")))))
    }

    @Test
    fun `제목은 띄어쓰기와 대소문자를 맞춘 뒤 제목, 원제, 별칭에 대조하고 부분 일치는 없다`() {
        val byTitle = work("Dark Knight", axis(1))
        val byOriginal = work("기생충", axis(2), originalTitle = "Parasite")
        val byAlias = work("오징어 게임", axis(3), aliases = listOf("Squid Game", "Round Six"))

        fun found(title: String) = referenceMatches(search(spec(referenceTitles = listOf(title)))).single().second
        assertEquals(byTitle, found("dark  knight"))
        assertEquals(byTitle, found("DARKKNIGHT"))
        assertEquals(byOriginal, found("parasite"))
        assertEquals(byAlias, found("squidgame"))
        assertEquals(byAlias, found("Round Six"))
        assertEquals(null, found("Dark"), "부분 일치로 찾았습니다")
        assertEquals(null, found("Dark Knight Rises"))
    }

    @Test
    fun `제목이나 원제가 맞은 작품이 별칭이 맞은 작품보다 먼저이고 후보에서는 둘 다 뺀다`() {
        val titled = work("마더", axis(1), voteCount = 10)
        val aliased = work("Mother!", axis(2), aliases = listOf("마더"), voteCount = 9000)
        val originalTitled = work("다른 제목", axis(3), originalTitle = "마더", voteCount = 5)
        val other = work("다른 작품", axis(1))

        val result = search(spec(referenceTitles = listOf("마더"), referenceWeight = 1.0))
        // 제목·원제가 맞은 작품 안에서 투표 수가 많은 쪽이다. 별칭이 맞은 작품은 투표 수가 더 많아도 뒤다.
        assertEquals(listOf("마더" to titled), referenceMatches(result))
        assertEquals(listOf(other), ids(result))
        assertFalse(aliased in ids(result))
        assertFalse(originalTitled in ids(result))

        // 제목·원제가 맞은 작품이 없을 때만 별칭이 맞은 작품을 고른다.
        assertEquals(listOf("Round Six" to work("게임", axis(4), aliases = listOf("Round Six"))), referenceMatches(search(spec(referenceTitles = listOf("Round Six")))))
    }

    @Test
    fun `서로 다른 제목이 같은 작품을 가리키면 평균에 한 번만 넣고 제목마다 돌려준다`() {
        val inception = work("인셉션", axis(1), originalTitle = "Inception")
        val interstellar = work("인터스텔라", axis(2))
        val even = work("두 작품의 가운데", unit(1 to 1.0, 2 to 1.0))
        val skewed = work("인셉션 쪽으로 기운 작품", unit(1 to 2.0, 2 to 1.0))

        val result = search(spec(referenceTitles = listOf("인셉션", "Inception", "인터스텔라"), referenceWeight = 1.0))
        assertEquals(listOf("인셉션" to inception, "Inception" to inception, "인터스텔라" to interstellar), referenceMatches(result))
        // 제목마다 평균하면 인셉션이 두 번 들어가 기운 작품이 맨 앞이 된다. 한 번만 넣으면 가운데 작품이 맨 앞이다.
        assertEquals(listOf(even, skewed), ids(result))
        val expected = mix(q, listOf(axis(1), axis(2)), 1.0)
        near(1.0, dot(expected, unit(1 to 1.0, 2 to 1.0)), "기대 벡터는 두 작품의 가운데를 향한다")
    }

    @Test
    fun `일부 제목만 찾았으면 찾은 작품만으로 섞고 제목마다 찾았는지 돌려준다`() {
        val found = work("있는 작품", axis(1))
        val near = work("기준 작품과 가까운 작품", unit(1 to 1.0, 3 to 0.1))
        val far = work("먼 작품", axis(5))

        val result = search(spec(referenceTitles = listOf("없는 작품", "있는 작품"), referenceWeight = 1.0))
        assertEquals(listOf("없는 작품" to null, "있는 작품" to found), referenceMatches(result))
        assertEquals(listOf(near, far), ids(result))
    }

    @Test
    fun `성인물, 검색 불가, 벡터가 없는 작품은 기준 작품으로 찾지 못한다`() {
        work("성인물", axis(1), adult = true)
        work("검색 불가", axis(1), searchable = false)
        work("벡터 없음", vector = null)
        work("다른 작품", axis(0))

        for (title in listOf("성인물", "검색 불가", "벡터 없음")) {
            val result = search(spec(referenceTitles = listOf(title)))
            assertEquals(listOf(title to null), referenceMatches(result), title)
            assertTrue(result.path("relevance").isEmpty, title)
        }
    }

    @Test
    fun `제목을 찾을 때는 요청의 다른 조건을 적용하지 않고 결과에만 적용한다`() {
        val movie = work("인셉션", axis(1))
        val series = work("비슷한 드라마", unit(1 to 1.0, 3 to 0.1), mediaType = "tv")
        work("비슷한 영화", unit(1 to 1.0, 3 to 0.2))

        val result = search(spec(referenceTitles = listOf("인셉션"), filters = mapOf("media" to "tv")))
        assertEquals(listOf("인셉션" to movie), referenceMatches(result))
        assertEquals(listOf(series), ids(result))
    }

    // 하나도 찾지 못함 (3.5절, 5절) -------------------------------------------------------------

    @Test
    fun `기준 제목을 하나도 찾지 못하면 검색하지 않고 OK와 빈 목록을 돌려준다`() {
        val candidate = work("후보", axis(0), voteCount = 5000)
        val excluded = work("제외할 작품", axis(0))

        val result = search(spec(referenceTitles = listOf("없는 작품", "또 없는 작품"), excludeTitles = listOf("제외할 작품"), famousLimit = 5))
        assertEquals("OK", result.path("status").asText())
        assertTrue(result.path("relevance").isEmpty)
        assertTrue(result.path("famous").isEmpty)
        val metadata = result.path("metadata")
        assertEquals(0, metadata.path("result_count").path("relevance").asInt())
        assertEquals(0, metadata.path("result_count").path("famous").asInt())
        assertEquals(0, metadata.path("semantic_pool_size").asInt())
        assertEquals(listOf("없는 작품" to null, "또 없는 작품" to null), referenceMatches(result))
        // 기준 작품을 찾지 못해도 제외 제목의 결과는 채운다.
        assertEquals(listOf("제외할 작품" to listOf(excluded)), excludeMatches(result))

        // 조건에 맞는 작품이 없는 정상 0건에는 title_matches가 없어 서로 구분된다.
        val zero = search(spec(excludedContentIds = listOf(candidate, excluded)))
        assertTrue(zero.path("relevance").isEmpty)
        assertFalse(zero.path("metadata").has("title_matches"))
    }

    @Test
    fun `다른 입력이 틀렸으면 기준 제목을 찾지 못해도 그 입력의 오류 코드가 나온다`() {
        work("후보", axis(0))
        val titles = listOf("없는 작품")

        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(referenceTitles = titles, mappingVersion = "no-such-mapping"), "매핑 버전"))
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(referenceTitles = titles, policyVersion = "no-such-policy"), "정책"))
        assertEquals("UNSUPPORTED_FILTER", errorCode(spec(referenceTitles = titles, filters = mapOf("mood" to "calm")), "지원하지 않는 조건"))
        assertInvalid(spec(referenceTitles = titles, filters = mapOf("runtime_max" to 601)), "범위 밖의 조건")
        val inactiveOtt = UUID.randomUUID()
        db.update("insert into catalog.ott_providers (ott_provider_id, code, name, is_active) values (?, 'off', 'Off', false)", inactiveOtt)
        assertEquals(
            "NO_ACTIVE_SELECTED_PROVIDER",
            errorCode(with(spec(referenceTitles = titles), "ott_provider_ids", "[\"$inactiveOtt\"]"), "비활성 OTT"),
        )
    }

    // 제목 제외 (3.5절) -----------------------------------------------------------------------

    @Test
    fun `제외 제목과 일치한 작품은 전부 빠지고 찾지 못한 제목이 있어도 검색한다`() {
        val first = UUID.fromString("00000000-0000-4000-8000-00000000000a")
        val second = UUID.fromString("00000000-0000-4000-8000-00000000000b")
        work("기생충", axis(0), voteCount = 9000, id = second)
        work("기생충", axis(0), voteCount = 2000, id = first)
        val aliased = work("다른 제목", axis(0), aliases = listOf("Parasite"), voteCount = 3000)
        val kept = work("남는 작품", axis(0), voteCount = 5000)

        val result = search(spec(excludeTitles = listOf("기 생 충", "없는 작품", "PARASITE"), famousLimit = 5))
        assertEquals(listOf(kept), ids(result))
        assertTrue(ids(result, "famous").isEmpty(), "관련도와 겹치는 작품을 뺀 뒤 유명작에 남을 작품이 없어야 합니다")
        // 같은 제목이 여러 편이어도 고르지 않고 전부 돌려준다. content_ids는 content_id 순이다.
        assertEquals(listOf("기 생 충" to listOf(first, second), "없는 작품" to emptyList(), "PARASITE" to listOf(aliased)), excludeMatches(result))
        assertFalse(result.path("metadata").path("title_matches").has("reference"))

        assertEquals(listOf("exclude_titles"), applied(result))
        val evidence = result.path("relevance").single().path("filter_evidence")
        assertEquals(setOf("exclude_titles"), evidence.fieldNames().asSequence().toSet())
        assertFalse(evidence.path("exclude_titles").asBoolean(true))
    }

    @Test
    fun `제외 제목은 유명작 후보에도 적용되고 기준 작품과 함께 쓸 수 있다`() {
        val reference = work("인셉션", axis(1), voteCount = 9000)
        val excluded = work("테넷", unit(1 to 1.0, 3 to 0.1), voteCount = 9000)
        val famous = work("유명한 작품", unit(1 to 1.0, 3 to 0.2), voteCount = 9000)
        val minor = work("덜 알려진 작품", unit(1 to 1.0, 3 to 0.3), voteCount = 5)

        val result = search(spec(referenceTitles = listOf("인셉션"), referenceWeight = 1.0, excludeTitles = listOf("테넷"), relevanceLimit = 1, famousLimit = 5))
        val all = ids(result) + ids(result, "famous")
        assertFalse(reference in all)
        assertFalse(excluded in all)
        assertTrue(famous in all)
        assertFalse(minor in ids(result, "famous"), "유명작 기준을 넘지 않는 작품이 유명작에 있습니다")
        assertEquals(listOf("exclude_titles"), applied(result))
        assertEquals(listOf("인셉션" to reference), referenceMatches(result))
        assertEquals(listOf("테넷" to listOf(excluded)), excludeMatches(result))
    }

    @Test
    fun `applied_filters는 exclude_titles를 excluded_content_ids보다 앞에 둔다`() {
        val removed = work("빼는 작품", axis(0))
        work("남는 작품", axis(0))

        val result = search(spec(excludeTitles = listOf("없는 작품"), excludedContentIds = listOf(removed), filters = mapOf("media" to "movie")))
        assertEquals(listOf("exclude_titles", "excluded_content_ids", "media"), applied(result))
    }

    // 입력 검증 (3.3절, 3.5절, 6절) -------------------------------------------------------------

    @Test
    fun `새 입력의 누락, null, 타입 오류, 형식 오류는 INVALID_SEARCH_INPUT으로 거절한다`() {
        work("인셉션", axis(1))
        val base = spec(referenceTitles = listOf("인셉션"), excludeTitles = listOf("테넷"))
        assertEquals("OK", search(base).path("status").asText())

        // reference_titles와 reference_weight는 함께 넣거나 함께 생략한다.
        assertInvalid(with(base, "reference_weight", null), "reference_weight만 누락")
        assertInvalid(with(base, "reference_titles", null), "reference_titles만 누락")

        for (key in listOf("reference_titles", "exclude_titles")) {
            for (json in listOf("null", "[]", "\"인셉션\"", "{}", "[1]", "[null]", "[\"\"]", "[\" \"]", "[\"\\t\\n \"]", "[\"같은 제목\", \"같은 제목\"]", "[[\"인셉션\"]]")) {
                assertInvalid(with(base, key, json), "$key = $json")
            }
        }
        for (json in listOf("null", "\"0.5\"", "true", "[0.5]", "-0.0001", "1.0001", "2", "1e400")) {
            assertInvalid(with(base, "reference_weight", json), "reference_weight = $json")
        }
        // 띄어쓰기만 다른 제목은 중복이 아니다. 같은 작품을 가리키는 두 제목이다.
        assertEquals("OK", search(with(base, "reference_titles", "[\"인셉션\", \"인 셉션\"]")).path("status").asText())
    }

    @Test
    fun `새 입력의 상한마다 상한 값은 통과하고 상한보다 1 큰 값은 거절한다`() {
        work("후보", axis(0))
        fun titles(count: Int) = mapper.writeValueAsString((1..count).map { "title $it" })
        fun title(length: Int) = mapper.writeValueAsString(listOf("가".repeat(length)))
        val base = spec(referenceTitles = listOf("없는 작품"))

        fun boundary(label: String, key: String, atLimit: String, overLimit: String) {
            assertEquals("OK", search(with(base, key, atLimit)).path("status").asText(), "$label: 상한 값")
            assertInvalid(with(base, key, overLimit), "$label: 상한 + 1")
        }
        boundary("reference_titles 개수", "reference_titles", titles(3), titles(4))
        boundary("exclude_titles 개수", "exclude_titles", titles(100), titles(101))
        boundary("reference_titles 제목 길이", "reference_titles", title(200), title(201))
        boundary("exclude_titles 제목 길이", "exclude_titles", title(200), title(201))
        boundary("reference_weight 위", "reference_weight", "1", "1.000001")
        boundary("reference_weight 아래", "reference_weight", "0", "-0.000001")
    }

    @Test
    fun `섞은 벡터의 길이가 0에 가까우면 검색하지 않고 거절한다`() {
        work("정반대", unit(0 to -1.0))
        work("상쇄 하나", axis(1))
        work("상쇄 둘", unit(1 to -1.0))
        work("후보", axis(0))

        // 질의와 기준 작품이 정반대이고 반반으로 섞으면 0이 된다.
        assertInvalid(spec(referenceTitles = listOf("정반대"), referenceWeight = 0.5), "질의와 정반대인 기준 작품")
        // 기준 작품 두 편이 서로 상쇄돼 평균이 0이고 기준 작품만으로 찾는 경우다.
        assertInvalid(spec(referenceTitles = listOf("상쇄 하나", "상쇄 둘"), referenceWeight = 1.0), "서로 상쇄되는 기준 작품")
        // 같은 기준 작품이어도 섞은 벡터가 0이 아니면 검색한다.
        assertEquals("OK", search(spec(referenceTitles = listOf("정반대"), referenceWeight = 0.4)).path("status").asText())
        assertEquals("OK", search(spec(referenceTitles = listOf("상쇄 하나", "상쇄 둘"), referenceWeight = 0.5)).path("status").asText())
    }

    @Test
    fun `제목 입력을 포함한 p_spec 전체가 64KB를 넘으면 필드별 상한 안에 있어도 거절한다`() {
        work("후보", axis(0))
        // 한글 200자 제목 100개는 약 60KB, 제외 ID 1,000개는 약 39KB다. 둘 다 필드별 상한 안이다.
        val longTitles = (1..100).map { "가".repeat(196) + it.toString().padStart(4, '0') }
        val manyIds = (1..1000).map { UUID.randomUUID() }

        assertEquals("OK", search(spec(excludeTitles = longTitles)).path("status").asText())
        assertEquals("OK", search(spec(excludedContentIds = manyIds)).path("status").asText())
        assertInvalid(spec(excludeTitles = longTitles, excludedContentIds = manyIds), "제목 100개와 제외 ID 1,000개")
    }

    // 권한 (8.1절) ---------------------------------------------------------------------------

    @Test
    fun `호출자 역할은 제목 입력으로 검색할 수 있고 별칭 제목 표를 직접 읽을 수 없다`() {
        val reference = work("오징어 게임", axis(1), aliases = listOf("Squid Game"))
        val other = work("다른 작품", axis(1))
        val single = SingleConnectionDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", "", true)
        roleSources.add(single)
        val caller = JdbcTemplate(single).also { it.execute("set role \"$callerRole\"") }

        val result = search(spec(referenceTitles = listOf("Squid Game"), excludeTitles = listOf("없는 작품")), jdbc = caller)
        assertEquals(listOf("Squid Game" to reference), referenceMatches(result))
        assertEquals(listOf(other), ids(result))
        assertTrue(runCatching { caller.queryForList("select 1 from catalog.content_alternative_titles") }.isFailure)
    }
}

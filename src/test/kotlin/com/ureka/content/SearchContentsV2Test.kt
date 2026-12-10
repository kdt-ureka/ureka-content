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
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * V19: rag.search_contents_v2 (ureka-docs db/erd-v1.1/17_검색함수_v2_인터페이스_정의서.md, 검색함수_계약/v2).
 * 주석의 "N절"은 이 정의서의 절 번호다.
 *
 * 전용 DB를 한 번 만들어 전체 Flyway를 돌리고, 테스트마다 작품 데이터만 비운다. v1 테스트처럼 테스트마다
 * DB를 새로 만들면 이 파일의 테스트 수에서는 시간이 너무 오래 걸린다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchContentsV2Test {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")

    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_search_contents_v2_test"
    private val callerRole = "${temporary}_recommend_search"
    private val definerRole = "${temporary}_rag_search_definer"
    private val db = JdbcTemplate(DriverManagerDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", ""))
    private val mapper = ObjectMapper()
    private val roleSources = mutableListOf<SingleConnectionDataSource>()
    private var externalId = 1000L
    private var personId = 1L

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

    /** 영화 한 편과 검색 문서·활성 벡터·외부 ID를 만든다. [similarity]가 null이면 벡터를 만들지 않는다. */
    private fun movie(
        similarity: Double? = 0.5,
        voteCount: Int = 100,
        year: Int? = 2020,
        language: String? = "en",
        runtime: Int? = 100,
        rating: String? = "12",
        collection: Long? = null,
        genres: List<Int> = emptyList(),
        adult: Boolean = false,
        searchable: Boolean = true,
        external: Boolean = true,
        id: UUID = UUID.randomUUID(),
    ): UUID {
        insertContent(id, "movie", "MOVIE", year, language, voteCount, adult, searchable)
        collection?.let { db.update("insert into catalog.collections (collection_id, name) values (?, ?) on conflict do nothing", it, "collection-$it") }
        db.update(
            "insert into catalog.movie_details (content_id, runtime_minutes, certification_kr_normalized, collection_id) values (?, ?, ?, ?)",
            id, runtime, rating, collection,
        )
        finishContent(id, "movie", genres, similarity, external)
        return id
    }

    private fun tv(
        similarity: Double? = 0.5,
        voteCount: Int = 100,
        year: Int? = 2020,
        language: String? = "en",
        tvType: String? = "Scripted",
        contentType: String = "MOVIE",
        seasons: Int? = 1,
        episodes: Int? = 10,
        rating: String? = "12",
        genres: List<Int> = emptyList(),
        id: UUID = UUID.randomUUID(),
    ): UUID {
        insertContent(id, "tv", contentType, year, language, voteCount, adult = false, searchable = true)
        db.update(
            "insert into catalog.tv_series_details (content_id, tv_type, number_of_seasons, number_of_episodes, certification_normalized) values (?, ?, ?, ?, ?)",
            id, tvType, seasons, episodes, rating,
        )
        finishContent(id, "tv", genres, similarity, external = true)
        return id
    }

    private fun insertContent(id: UUID, mediaType: String, contentType: String, year: Int?, language: String?, voteCount: Int, adult: Boolean, searchable: Boolean) {
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at, vote_average, vote_count, original_language, is_adult) " +
                "values (?, ?, ?, 'original', 'overview', ?, make_date(?, 6, 15), ?, now(), ?, case when ? then null else now() end, 5, ?, ?, ?)",
            id, contentType, "title-$id", year, year, mediaType, searchable, searchable, voteCount, language, adult,
        )
    }

    private fun finishContent(id: UUID, mediaType: String, genres: List<Int>, similarity: Double?, external: Boolean) {
        genres.forEach { db.update("insert into catalog.content_genres values (?, ?)", id, it) }
        if (external) db.update("insert into catalog.content_external_ids values (?, 'tmdb', ?, ?)", id, mediaType, externalId++)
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

    private fun person(contentId: UUID, role: String, name: String?, originalName: String? = null, order: Int = 0): Long {
        val id = personId++
        db.update("insert into catalog.people (person_id, name, original_name) values (?, ?, ?)", id, name, originalName)
        if (role == "cast") {
            db.update("insert into catalog.content_credits (content_id, person_id, role, billing_order, is_major_cast) values (?, ?, 'cast', ?, true)", contentId, id, order)
        } else {
            db.update("insert into catalog.content_credits (content_id, person_id, role) values (?, ?, ?)", contentId, id, role)
        }
        return id
    }

    private fun ott(name: String, active: Boolean = true): UUID {
        val id = UUID.randomUUID()
        db.update("insert into catalog.ott_providers (ott_provider_id, code, name, is_active) values (?, ?, ?, ?)", id, name.lowercase(), name, active)
        return id
    }

    private fun available(contentId: UUID, providerId: UUID, available: Boolean = true) = db.update(
        "insert into catalog.content_ott_availability (content_id, ott_provider_id, is_available, first_seen_at, last_seen_at, last_changed_at) " +
            "values (?, ?, ?, now(), now(), now())",
        contentId, providerId, available,
    )

    private fun country(contentId: UUID, code: String) {
        db.update("insert into catalog.countries (country_code) values (?) on conflict do nothing", code)
        db.update("insert into catalog.content_countries values (?, ?)", contentId, code)
    }

    // 요청 도우미 -----------------------------------------------------------------------------

    private val noPreference = mapOf("genre_ids" to emptyList<Int>(), "release_date_ranges" to emptyList<Any>(), "genre_enabled" to false, "era_enabled" to false)

    private fun spec(
        filters: Map<String, Any?> = emptyMap(),
        preference: Map<String, Any?> = noPreference,
        relevanceLimit: Int = 10,
        famousLimit: Int = 0,
        ottProviderIds: List<UUID> = emptyList(),
        excludedContentIds: List<UUID> = emptyList(),
        releaseDateRanges: List<Map<String, String>>? = null,
        filterGroups: List<Map<String, Any?>> = emptyList(),
        policyVersion: String = "rag-rerank-v2",
    ): ObjectNode {
        val node = mapper.valueToTree<ObjectNode>(
            mapOf(
                "contract_version" to "rag-search-v2",
                "mapping_version" to "genre-map-v1",
                "policy_version" to policyVersion,
                "embedding_profile" to mapOf(
                    "model" to "gemini-embedding-001", "dimension" to 1024, "document_format" to "title_text",
                    "query_task" to "RETRIEVAL_QUERY", "document_task" to "RETRIEVAL_DOCUMENT",
                ),
                "filter_groups" to filterGroups,
                "filters" to filters,
                "ott_provider_ids" to ottProviderIds.map { it.toString() },
                "excluded_content_ids" to excludedContentIds.map { it.toString() },
                "preference" to preference,
                "region" to "KR",
                "offer_type" to "flatrate",
                "relevance_limit" to relevanceLimit,
                "famous_limit" to famousLimit,
            ),
        )
        releaseDateRanges?.let { node.set<JsonNode>("release_date_ranges", mapper.valueToTree(it)) }
        return node
    }

    private fun search(spec: JsonNode, jdbc: JdbcTemplate = db, vector: String = query): JsonNode =
        mapper.readTree(jdbc.queryForObject("select rag.search_contents_v2(?::vector, ?::jsonb)::text", String::class.java, vector, mapper.writeValueAsString(spec)))

    private fun ids(result: JsonNode, slot: String = "relevance") = result.path(slot).map { UUID.fromString(it.path("content_id").asText()) }

    private fun relevanceIds(filters: Map<String, Any?>) = ids(search(spec(filters = filters))).toSet()

    /** 오류의 SQLSTATE가 22023인지 확인하고 DETAIL의 domain_code를 돌려준다. */
    private fun errorCode(spec: JsonNode, label: String = "", vector: String = query): String? {
        val result = runCatching { search(spec, vector = vector) }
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

    private fun near(expected: Double, actual: Double, label: String, tolerance: Double = 1e-6) =
        assertTrue(abs(expected - actual) <= tolerance, "$label: 기대 $expected, 실제 $actual")

    // 반환 (5절) ------------------------------------------------------------------------------

    @Test
    fun `반환은 계약의 필드를 빠짐없이 돌려주고 값이 없는 필드도 키를 생략하지 않는다`() {
        val netflix = ott("Netflix")
        val a = movie(similarity = 0.9, voteCount = 2000, year = 2016, language = "ko", runtime = 108, rating = "12", genres = listOf(18, 10749))
        available(a, netflix)
        person(a, "cast", "배우 둘", order = 1)
        person(a, "cast", "배우 하나", order = 0)
        person(a, "director", "감독")
        val bare = movie(similarity = 0.8, voteCount = 0, year = null, language = null, runtime = null, rating = null)

        val result = search(spec(filters = mapOf("media" to "movie"), famousLimit = 5))

        assertEquals(setOf("contract_version", "status", "relevance", "famous", "metadata"), keys(result))
        assertEquals("rag-search-v2", result.path("contract_version").asText())
        assertEquals("OK", result.path("status").asText())
        val candidateKeys = setOf(
            "content_id", "content_key", "slot", "media_type", "tv_kind", "title", "year", "genres", "overview", "tags", "situations",
            "runtime_minutes", "seasons", "episodes", "rating", "otts", "cast", "crew", "collection_id", "original_language", "vote_count",
            "score", "score_parts", "filter_evidence", "document_id", "document_version", "embedding_id", "embedding_version",
        )
        (result.path("relevance") + result.path("famous")).forEach { assertEquals(candidateKeys, keys(it)) }

        val first = result.path("relevance")[0]
        assertEquals(a.toString(), first.path("content_id").asText())
        assertTrue(Regex("^movie:[0-9]+$").matches(first.path("content_key").asText()))
        assertEquals("relevance", first.path("slot").asText())
        assertTrue(first.path("tv_kind").isNull)
        assertEquals(2016, first.path("year").asInt())
        assertEquals(listOf("Drama", "Romance"), first.path("genres").map { it.asText() })
        assertEquals(listOf("tag"), first.path("tags").map { it.asText() })
        assertEquals(listOf("situation"), first.path("situations").map { it.asText() })
        assertEquals(108, first.path("runtime_minutes").asInt())
        assertEquals("12", first.path("rating").asText())
        assertEquals(listOf("Netflix"), first.path("otts").map { it.asText() })
        assertEquals(listOf("배우 하나", "배우 둘"), first.path("cast").map { it.asText() })
        assertEquals("감독", first.path("crew").asText())
        assertEquals(2000, first.path("vote_count").asInt())
        assertTrue(first.path("document_id").isTextual && first.path("embedding_id").isTextual)
        assertEquals(setOf("semantic", "popularity", "preference"), keys(first.path("score_parts")))

        val second = result.path("relevance")[1]
        assertEquals(bare.toString(), second.path("content_id").asText())
        listOf("year", "runtime_minutes", "seasons", "episodes", "rating", "crew", "collection_id", "original_language").forEach {
            assertTrue(second.path(it).isNull, "$it 는 null이어야 합니다")
        }
        listOf("genres", "otts", "cast").forEach { assertTrue(second.path(it).isArray && second.path(it).isEmpty, "$it 는 빈 배열이어야 합니다") }

        val metadata = result.path("metadata")
        assertEquals(setOf("result_count", "semantic_pool_size", "mapping_version", "policy_version", "embedding_profile", "capabilities"), keys(metadata))
        assertEquals(2, metadata.path("result_count").path("relevance").asInt())
        assertEquals(0, metadata.path("result_count").path("famous").asInt()) // 유명작 기준을 넘는 A는 관련도와 겹쳐 빠진다
        assertEquals(2, metadata.path("semantic_pool_size").asInt())
        assertEquals("rag-rerank-v2", metadata.path("policy_version").asText())
        assertEquals(23, metadata.path("capabilities").path("filters").size())
        assertEquals(listOf("media"), metadata.path("capabilities").path("applied_filters").map { it.asText() })
    }

    @Test
    fun `조건에 맞는 작품이 없으면 오류가 아니라 OK와 빈 목록이다`() {
        movie(genres = listOf(18))
        val result = search(spec(filters = mapOf("genres_any" to listOf(27)), famousLimit = 5))
        assertEquals("OK", result.path("status").asText())
        assertTrue(result.path("relevance").isEmpty && result.path("famous").isEmpty)
        assertEquals(0, result.path("metadata").path("semantic_pool_size").asInt())
        assertEquals(0, result.path("metadata").path("result_count").path("relevance").asInt())
        assertEquals("genre-map-v1", result.path("metadata").path("mapping_version").asText())
    }

    // 검색 전 조건 (3.1절) ---------------------------------------------------------------------

    @Test
    fun `조건은 의미 검색 전에 적용되어 맞지 않는 작품이 상위 100편 풀을 차지하지 않는다`() {
        // 조건에 맞지 않는 작품 120편이 의미 유사도 상위를 차지한다. 조건을 100편을 뽑은 뒤에 걸렀다면 0건이 된다.
        repeat(120) { movie(similarity = 0.9, genres = listOf(35)) }
        val match = movie(similarity = 0.1, genres = listOf(18))

        val result = search(spec(filters = mapOf("genres_any" to listOf(18))))

        assertEquals(listOf(match), ids(result))
        assertEquals(1, result.path("metadata").path("semantic_pool_size").asInt())
    }

    @Test
    fun `media 조건과 TV 종류의 판정`() {
        // TV 종류는 작품의 유형 값만 보고 정한다(3.1절, 2026-12-01 변경, V23). TV 형식과 장르는 보지 않는다.
        val film = movie()
        val series = tv(tvType = "Scripted")
        // 유형이 영화·드라마면 Reality·Talk Show·Documentary 형식이나 리얼리티·다큐 장르가 있어도 series다.
        val seriesWithRealityType = tv(tvType = "Reality")
        val seriesWithTalkType = tv(tvType = "Talk Show")
        val seriesWithRealityGenre = tv(tvType = "Scripted", genres = listOf(10764))
        val seriesWithDocumentaryType = tv(tvType = "Documentary", genres = listOf(99))
        val seriesWithAnimationGenre = tv(genres = listOf(16))
        val noType = tv(tvType = null)
        val varietyByContentType = tv(tvType = "Scripted", contentType = "VARIETY")
        val varietyWithDocumentary = tv(tvType = "Documentary", contentType = "VARIETY", genres = listOf(99))
        val factual = tv(contentType = "FACTUAL")
        // 유형이 시사·교양이나 애니메이션이면 리얼리티·토크 장르가 있어도 other다.
        val factualWithReality = tv(tvType = "Reality", contentType = "FACTUAL", genres = listOf(10764))
        val animationByContentType = tv(contentType = "ANIMATION")
        val animationWithTalk = tv(tvType = null, contentType = "ANIMATION", genres = listOf(10767))

        val variety = setOf(varietyByContentType, varietyWithDocumentary)
        val other = setOf(factual, factualWithReality, animationByContentType, animationWithTalk)
        val seriesSet = setOf(series, seriesWithRealityType, seriesWithTalkType, seriesWithRealityGenre, seriesWithDocumentaryType, seriesWithAnimationGenre, noType)

        val all = search(spec(relevanceLimit = 100))
        val kinds = all.path("relevance").associate { UUID.fromString(it.path("content_id").asText()) to it.path("tv_kind") }
        assertTrue(kinds.getValue(film).isNull)
        variety.forEach { assertEquals("variety", kinds.getValue(it).asText()) }
        other.forEach { assertEquals("other", kinds.getValue(it).asText()) }
        seriesSet.forEach { assertEquals("series", kinds.getValue(it).asText()) }

        fun byMedia(media: String) = ids(search(spec(filters = mapOf("media" to media), relevanceLimit = 100))).toSet()
        assertEquals(setOf(film), byMedia("movie"))
        assertEquals(variety + other + seriesSet, byMedia("tv"))
        assertEquals(seriesSet, byMedia("series"))
        assertEquals(variety, byMedia("variety"))

        // filter_evidence의 media: movie·tv 조건이면 media_type, series·variety 조건이면 tv_kind
        assertEquals("tv", search(spec(filters = mapOf("media" to "tv"))).path("relevance")[0].path("filter_evidence").path("media").asText())
        assertEquals("variety", search(spec(filters = mapOf("media" to "variety"))).path("relevance")[0].path("filter_evidence").path("media").asText())
    }

    @Test
    fun `장르 조건은 하나 이상 포함, 전부 포함, 하나도 없음으로 거른다`() {
        val drama = movie(genres = listOf(18))
        val dramaRomance = movie(genres = listOf(18, 10749))
        val horror = movie(genres = listOf(27))
        val none = movie()

        assertEquals(setOf(drama, dramaRomance), relevanceIds(mapOf("genres_any" to listOf(18, 10749))))
        assertEquals(setOf(dramaRomance), relevanceIds(mapOf("genres_all" to listOf(18, 10749))))
        assertEquals(setOf(drama, dramaRomance, none), relevanceIds(mapOf("genres_none" to listOf(27))))
        assertEquals(setOf(horror, none, drama, dramaRomance), relevanceIds(emptyMap()))
        // 없는 장르 ID는 어떤 작품과도 일치하지 않는다.
        assertEquals(emptySet<UUID>(), relevanceIds(mapOf("genres_any" to listOf(999999))))

        val evidence = search(spec(filters = mapOf("genres_any" to listOf(18, 35), "genres_all" to listOf(18), "genres_none" to listOf(27), "media" to "movie")))
            .path("relevance").first { it.path("content_id").asText() == dramaRomance.toString() }.path("filter_evidence")
        assertEquals(listOf(18), evidence.path("genres_any").map { it.asInt() })
        assertEquals(listOf(18), evidence.path("genres_all").map { it.asInt() })
        assertTrue(evidence.path("genres_none").isArray && evidence.path("genres_none").isEmpty)
    }

    @Test
    fun `시간 조건은 러닝타임이 없는 작품을 빼고 시간 조건이 없으면 TV를 빼지 않는다`() {
        val short = movie(runtime = 90)
        val long = movie(runtime = 150)
        val unknown = movie(runtime = null)
        val series = tv()

        assertEquals(setOf(short), relevanceIds(mapOf("runtime_max" to 120)))
        assertEquals(setOf(long), relevanceIds(mapOf("runtime_min" to 120)))
        assertEquals(setOf(short, long), relevanceIds(mapOf("runtime_min" to 90, "runtime_max" to 150)))
        // 시간 조건이 없으면 러닝타임이 없다는 이유로 빠지는 작품이 없다.
        assertEquals(setOf(short, long, unknown, series), relevanceIds(emptyMap()))
        // media = tv에 시간 조건을 걸면 거절하지 않고 정상 0건이다. 안내는 recommend가 맡는다.
        assertEquals(emptySet<UUID>(), relevanceIds(mapOf("media" to "tv", "runtime_max" to 120)))

        val evidence = search(spec(filters = mapOf("runtime_min" to 60, "runtime_max" to 120))).path("relevance")[0].path("filter_evidence")
        assertEquals(90, evidence.path("runtime_min").asInt())
        assertEquals(90, evidence.path("runtime_max").asInt())
    }

    @Test
    fun `등급 조건은 등급을 확인할 수 없는 작품을 빼고 kids_safe는 ALL만 통과시킨다`() {
        val all = movie(rating = "ALL")
        val twelve = movie(rating = "12")
        val fifteen = movie(rating = "15")
        val nineteen = movie(rating = "19")
        val unknown = movie(rating = null)
        val tvAll = tv(rating = "ALL")
        val tvUnknown = tv(rating = null)

        assertEquals(setOf(all, tvAll), relevanceIds(mapOf("rating_max" to "ALL")))
        assertEquals(setOf(all, tvAll, twelve), relevanceIds(mapOf("rating_max" to "12")))
        assertEquals(setOf(all, tvAll, twelve, fifteen), relevanceIds(mapOf("rating_max" to "15")))
        assertEquals(setOf(all, tvAll, twelve, fifteen, nineteen), relevanceIds(mapOf("rating_max" to "19")))
        assertEquals(setOf(all, tvAll), relevanceIds(mapOf("kids_safe" to true)))
        assertEquals(setOf(all, tvAll), relevanceIds(mapOf("kids_safe" to true, "rating_max" to "15")))
        // kids_safe = false는 조건을 적용하지 않는다. 19세 등급과 등급이 없는 작품도 기본으로 포함한다.
        val off = search(spec(filters = mapOf("kids_safe" to false)))
        assertEquals(setOf(all, twelve, fifteen, nineteen, unknown, tvAll, tvUnknown), ids(off).toSet())
        assertTrue(off.path("metadata").path("capabilities").path("applied_filters").isEmpty)

        val evidence = search(spec(filters = mapOf("kids_safe" to true, "rating_max" to "12"))).path("relevance")[0].path("filter_evidence")
        assertEquals("ALL", evidence.path("rating_max").asText())
        assertEquals("ALL", evidence.path("kids_safe").asText())
    }

    @Test
    fun `국가, 언어, 공개 연도 조건`() {
        val korean = movie(language = "ko", year = 2015).also { country(it, "KR") }
        val american = movie(language = "en", year = 2021).also { country(it, "US"); country(it, "GB") }
        val undated = movie(language = null, year = null)

        assertEquals(setOf(korean), relevanceIds(mapOf("countries" to listOf("KR", "JP"))))
        assertEquals(setOf(american), relevanceIds(mapOf("languages" to listOf("en"))))
        assertEquals(setOf(american), relevanceIds(mapOf("release_year_min" to 2020)))
        assertEquals(setOf(korean), relevanceIds(mapOf("release_year_max" to 2015)))
        // 공개일이 없는 작품은 연도 조건이 있을 때만 빠진다.
        assertEquals(setOf(korean, american), relevanceIds(mapOf("release_year_min" to 1900, "release_year_max" to 2100)))
        assertEquals(setOf(korean, american, undated), relevanceIds(emptyMap()))

        val evidence = search(spec(filters = mapOf("countries" to listOf("GB", "US", "KR"), "languages" to listOf("en", "ja"), "release_year_min" to 2020, "release_year_max" to 2022)))
            .path("relevance")[0].path("filter_evidence")
        assertEquals(listOf("GB", "US"), evidence.path("countries").map { it.asText() })
        assertEquals(listOf("en"), evidence.path("languages").map { it.asText() })
        assertEquals(2021, evidence.path("release_year_min").asInt())
        assertEquals(2021, evidence.path("release_year_max").asInt())
    }

    @Test
    fun `시즌과 회차 수 조건은 값이 없는 작품을 뺀다`() {
        val short = tv(seasons = 1, episodes = 8)
        val long = tv(seasons = 5, episodes = 100)
        val unknown = tv(seasons = null, episodes = null)
        val film = movie()

        assertEquals(setOf(short), relevanceIds(mapOf("seasons_max" to 2)))
        assertEquals(setOf(long), relevanceIds(mapOf("seasons_min" to 3)))
        assertEquals(setOf(short), relevanceIds(mapOf("episodes_max" to 10)))
        assertEquals(setOf(long), relevanceIds(mapOf("episodes_min" to 50, "episodes_max" to 100)))
        assertEquals(setOf(short, long, unknown, film), relevanceIds(emptyMap()))

        val evidence = search(spec(filters = mapOf("seasons_min" to 2, "episodes_min" to 50))).path("relevance")[0].path("filter_evidence")
        assertEquals(5, evidence.path("seasons_min").asInt())
        assertEquals(100, evidence.path("episodes_min").asInt())
    }

    @Test
    fun `인물 조건은 띄어쓰기와 대소문자를 맞춘 뒤 출연자와 감독의 표시 이름과 원어 이름에 대조한다`() {
        val byCast = movie().also { person(it, "cast", "Tom Hanks") }
        val byOriginalName = movie().also { person(it, "cast", "송강호", originalName = "Song Kang-ho") }
        val byDirector = movie().also { person(it, "director", "봉 준호") }
        val byCreator = tv().also { person(it, "creator", "김은희") }
        movie().also { person(it, "cast", "Tom Hanksworth") } // 부분 일치는 통과하지 않는다

        assertEquals(setOf(byCast), relevanceIds(mapOf("people" to listOf("tomhanks"))))
        assertEquals(setOf(byCast), relevanceIds(mapOf("people" to listOf("TOM  HANKS"))))
        assertEquals(setOf(byOriginalName), relevanceIds(mapOf("people" to listOf("song kang-ho"))))
        assertEquals(setOf(byDirector), relevanceIds(mapOf("people" to listOf("봉준호"))))
        // 이름이 여러 개면 하나라도 맞는 작품이 통과한다.
        assertEquals(setOf(byCast, byDirector), relevanceIds(mapOf("people" to listOf("봉준호", "Tom Hanks", "없는 사람"))))
        // 제작자 이름은 대조하지 않는다. 맞는 작품이 없으면 조건을 풀지 않고 정상 0건이다.
        val zero = search(spec(filters = mapOf("people" to listOf("김은희"))))
        assertEquals("OK", zero.path("status").asText())
        assertTrue(zero.path("relevance").isEmpty)
        val tvResult = search(spec(filters = mapOf("media" to "tv")))
        assertEquals(listOf(byCreator), ids(tvResult))

        // 반환의 crew는 검색 조건과 별개다: 영화는 감독, TV는 제작자 가운데 person_id가 가장 작은 한 명이다.
        assertEquals("김은희", tvResult.path("relevance")[0].path("crew").asText())
        person(byCreator, "creator", "나중에 추가된 제작자")
        person(byCreator, "director", "TV의 감독은 crew가 아니다")
        assertEquals("김은희", search(spec(filters = mapOf("media" to "tv"))).path("relevance")[0].path("crew").asText())
        assertEquals("봉 준호", search(spec(filters = mapOf("people" to listOf("봉준호")))).path("relevance")[0].path("crew").asText())
        // 해당 역할의 행이 없으면 null이다. 영화에 제작자 행만 있어도 crew는 null이다.
        val noCrewTv = tv()
        val creatorOnlyMovie = movie().also { person(it, "creator", "영화의 제작자") }
        val crews = search(spec(relevanceLimit = 100)).path("relevance").associate { it.path("content_id").asText() to it.path("crew") }
        assertTrue(crews.getValue(noCrewTv.toString()).isNull)
        assertTrue(crews.getValue(creatorOnlyMovie.toString()).isNull)

        val evidence = search(spec(filters = mapOf("people" to listOf("없는 사람", "Tom Hanks")))).path("relevance")[0].path("filter_evidence")
        assertEquals(listOf("Tom Hanks"), evidence.path("people").map { it.asText() })
    }

    @Test
    fun `성인물과 검색 불가 작품과 벡터가 없는 작품은 어떤 요청에서도 나오지 않는다`() {
        val normal = movie()
        movie(adult = true, similarity = 0.99, voteCount = 100000)
        movie(searchable = false, similarity = 0.99)
        movie(similarity = null)
        movie(external = false, similarity = 0.99) // 외부 ID가 없으면 content_key를 만들 수 없다

        val result = search(spec(famousLimit = 5, relevanceLimit = 100))
        assertEquals(listOf(normal), ids(result))
        assertTrue(result.path("famous").isEmpty)
    }

    @Test
    fun `v1에서 온 조건인 OTT, 제외 작품, 공개일 구간`() {
        val netflix = ott("Netflix")
        val watcha = ott("Watcha")
        val inactive = ott("Closed", active = false)
        val onNetflix = movie(year = 2015).also { available(it, netflix); available(it, watcha) }
        val onWatcha = movie(year = 2021).also { available(it, watcha) }
        val ended = movie(year = 2021).also { available(it, netflix, available = false) }

        assertEquals(setOf(onNetflix), ids(search(spec(ottProviderIds = listOf(netflix)))).toSet())
        assertEquals(setOf(onNetflix, onWatcha), ids(search(spec(ottProviderIds = listOf(netflix, watcha, inactive)))).toSet())
        assertEquals("NO_ACTIVE_SELECTED_PROVIDER", errorCode(spec(ottProviderIds = listOf(inactive))))
        assertEquals(setOf(onWatcha, ended), ids(search(spec(excludedContentIds = listOf(onNetflix)))).toSet())
        assertEquals(setOf(onNetflix), ids(search(spec(releaseDateRanges = listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31"))))).toSet())

        val result = search(
            spec(
                ottProviderIds = listOf(netflix, watcha), excludedContentIds = listOf(onWatcha),
                releaseDateRanges = listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31")),
            ),
        )
        assertEquals(listOf(onNetflix), ids(result))
        val evidence = result.path("relevance")[0].path("filter_evidence")
        assertEquals(listOf(netflix, watcha).map { it.toString() }.sorted(), evidence.path("ott_provider_ids").map { it.asText() })
        assertFalse(evidence.path("excluded_content_ids").asBoolean(true))
        assertEquals("2015-06-15", evidence.path("release_date_ranges").asText())
    }

    @Test
    fun `filter_groups는 v1과 같이 매핑 스냅샷과 대조하고 묶음 조건으로 거른다`() {
        val groupId = UUID.randomUUID()
        val selectedId = UUID.randomUUID()
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', ?, 'group')", groupId, "ct-$groupId")
        db.update("insert into catalog.preference_options (option_id, kind, code, label, parent_option_id) values (?, 'GENRE', ?, 'genre', ?)", selectedId, "g-$selectedId", groupId)
        db.update("insert into catalog.mapping_group_rules (mapping_version, group_option_id, media_types, must_genre_ids) values ('genre-map-v1', ?, '{movie}', '{}')", groupId)
        db.update("insert into catalog.mapping_genre_rules (mapping_version, selected_option_id, group_option_id, any_genre_ids) values ('genre-map-v1', ?, ?, '{18}')", selectedId, groupId)
        fun group(anyGenreIds: List<Int> = listOf(18), mediaTypes: List<String> = listOf("movie")) = mapOf(
            "group_option_id" to groupId.toString(), "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to mediaTypes, "must_genre_ids" to emptyList<Int>(), "any_genre_ids" to anyGenreIds,
        )
        val drama = movie(genres = listOf(18))
        movie(genres = listOf(35))
        tv(genres = listOf(18))

        try {
            val result = search(spec(filterGroups = listOf(group())))
            assertEquals(listOf(drama), ids(result))
            assertEquals(listOf(groupId.toString()), result.path("relevance")[0].path("filter_evidence").path("filter_groups").map { it.asText() })
            assertEquals(listOf("filter_groups"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })

            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(anyGenreIds = listOf(35))))))
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(mediaTypes = listOf("tv"))))))
            assertEquals("UNKNOWN_OR_INACTIVE_OPTION", errorCode(spec(filterGroups = listOf(group(anyGenreIds = listOf(999999))))))
            assertEquals("UNKNOWN_OR_INACTIVE_OPTION", errorCode(spec(filterGroups = listOf(group() + ("group_option_id" to UUID.randomUUID().toString())))))
        } finally {
            db.update("delete from catalog.mapping_genre_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.mapping_group_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.preference_options where option_id in (?, ?)", selectedId, groupId)
        }
    }

    @Test
    fun `filter_groups의 필수 장르는 모두 가진 작품만 통과하고 매핑 스냅샷과 순서까지 같아야 한다`() {
        // 현재 seed에는 필수 장르가 있는 분류가 없다(genre-map-v1의 영화·드라마는 '{}'). 필수 장르가 비어 있지 않은
        // 매핑에서 정상 검색과 순서 대조를 확인한다. 순서 대조는 to_jsonb 비교라 recommend 매핑 파일이 순서를 지켜야 한다.
        val groupId = UUID.randomUUID()
        val selectedId = UUID.randomUUID()
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', ?, 'group')", groupId, "ct-$groupId")
        db.update("insert into catalog.preference_options (option_id, kind, code, label, parent_option_id) values (?, 'GENRE', ?, 'genre', ?)", selectedId, "g-$selectedId", groupId)
        db.update("insert into catalog.mapping_group_rules (mapping_version, group_option_id, media_types, must_genre_ids) values ('genre-map-v1', ?, '{movie}', '{16,10751}')", groupId)
        db.update("insert into catalog.mapping_genre_rules (mapping_version, selected_option_id, group_option_id, any_genre_ids) values ('genre-map-v1', ?, ?, '{18}')", selectedId, groupId)
        fun group(mustGenreIds: List<Int> = listOf(16, 10751)) = mapOf(
            "group_option_id" to groupId.toString(), "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to listOf("movie"), "must_genre_ids" to mustGenreIds, "any_genre_ids" to listOf(18),
        )
        val matching = movie(genres = listOf(16, 10751, 18))
        movie(genres = listOf(16, 18)) // 필수 장르 중 Family가 없다
        movie(genres = listOf(10751, 18)) // 필수 장르 중 Animation이 없다
        movie(genres = listOf(16, 10751)) // 필수 장르는 있지만 선택 장르(드라마)가 없다
        tv(genres = listOf(16, 10751, 18)) // 매체가 다르다

        try {
            val result = search(spec(filterGroups = listOf(group())))
            assertEquals(listOf(matching), ids(result))
            assertEquals(listOf(groupId.toString()), result.path("relevance")[0].path("filter_evidence").path("filter_groups").map { it.asText() })
            assertEquals(listOf("filter_groups"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })

            // 같은 값이라도 순서가 다르거나, 일부만 보내거나, 비워 보내면 스냅샷과 다르다
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(listOf(10751, 16))))))
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(listOf(16))))))
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(emptyList())))))
        } finally {
            db.update("delete from catalog.mapping_genre_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.mapping_group_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.preference_options where option_id in (?, ?)", selectedId, groupId)
        }
    }

    @Test
    fun `filter_evidence의 키는 applied_filters와 같고 적용한 조건이 빠짐없이 들어 있다`() {
        val netflix = ott("Netflix")
        val film = movie(genres = listOf(18), language = "ko").also { available(it, netflix); country(it, "KR"); person(it, "cast", "배우") }
        val excluded = movie()
        val filters = mapOf(
            "media" to "movie", "genres_any" to listOf(18), "genres_all" to listOf(18), "genres_none" to listOf(27),
            "runtime_min" to 1, "runtime_max" to 600, "kids_safe" to false, "rating_max" to "19", "countries" to listOf("KR"),
            "languages" to listOf("ko"), "release_year_min" to 1, "release_year_max" to 9999, "people" to listOf("배우"),
        )
        val result = search(
            spec(
                filters = filters, ottProviderIds = listOf(netflix), excludedContentIds = listOf(excluded),
                releaseDateRanges = listOf(mapOf("from" to "2000-01-01", "to" to "2099-12-31")), famousLimit = 0,
            ),
        )
        assertEquals(listOf(film), ids(result))
        val applied = result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() }
        // kids_safe = false는 적용한 조건이 아니다. 이름순이다.
        val expected = (filters.keys - "kids_safe" + setOf("ott_provider_ids", "excluded_content_ids", "release_date_ranges")).sorted()
        assertEquals(expected, applied)
        assertEquals(expected.toSet(), keys(result.path("relevance")[0].path("filter_evidence")))
        // 지원하는 조건 목록에 없는 이름을 적용했다고 적지 않는다.
        assertTrue(result.path("metadata").path("capabilities").path("filters").map { it.asText() }.containsAll(applied))

        val tvResult = search(spec(filters = mapOf("seasons_min" to 0, "seasons_max" to 100, "episodes_min" to 0, "episodes_max" to 10000)).also { tv() })
        assertEquals(setOf("seasons_min", "seasons_max", "episodes_min", "episodes_max"), keys(tvResult.path("relevance")[0].path("filter_evidence")))
    }

    @Test
    fun `content_key는 TMDB 출처의 번호로만 만들고 다른 출처의 번호가 겹쳐도 키가 중복되지 않는다`() {
        fun externalId(contentId: UUID, source: String, number: Long) =
            db.update("insert into catalog.content_external_ids values (?, ?, 'movie', ?)", contentId, source, number)

        // 두 작품이 서로 다른 출처에서 같은 번호 42를 가진다. 다른 출처의 번호로 키를 만들면 둘 다 movie:42가 된다.
        val tmdbOnly = movie(external = false, similarity = 0.9).also { externalId(it, "tmdb", 42) }
        val otherOnly = movie(external = false, similarity = 0.8).also { externalId(it, "other_source", 42) }
        // TMDB와 다른 출처의 번호를 함께 가진 작품은 TMDB 번호를 쓴다. 이름순으로 앞선 출처가 있어도 같다.
        val both = movie(external = false, similarity = 0.7).also { externalId(it, "aaa_source", 7); externalId(it, "tmdb", 43) }
        // 표의 유일 조건은 대소문자를 구분해서, 'TMDB' 42번은 'tmdb' 42번과 함께 저장된다(같은 매체, 같은 번호).
        // 검색도 같은 규칙으로 비교해야 키가 겹치지 않는다: 소문자 'tmdb'만 TMDB 출처로 본다.
        val upperCase = movie(external = false, similarity = 0.6).also { externalId(it, "TMDB", 42) }

        val result = search(spec(relevanceLimit = 100, famousLimit = 5))
        val keys = (result.path("relevance") + result.path("famous")).associate { UUID.fromString(it.path("content_id").asText()) to it.path("content_key").asText() }
        assertEquals(mapOf(tmdbOnly to "movie:42", both to "movie:43"), keys)
        assertFalse(keys.containsKey(otherOnly), "tmdb 번호가 없는 작품은 후보가 아니다")
        assertFalse(keys.containsKey(upperCase), "대소문자만 다른 출처는 tmdb로 보지 않는다")
        assertEquals(keys.size, keys.values.toSet().size, "content_key가 중복됐다")
        assertEquals(2, result.path("metadata").path("semantic_pool_size").asInt())

        // 한 작품이 두 표기의 행을 모두 가져도 소문자 행의 번호만 쓴다.
        externalId(upperCase, "tmdb", 45)
        val after = search(spec(relevanceLimit = 100)).path("relevance").associate { UUID.fromString(it.path("content_id").asText()) to it.path("content_key").asText() }
        assertEquals(mapOf(tmdbOnly to "movie:42", both to "movie:43", upperCase to "movie:45"), after)
    }

    // 점수와 후보 구성 (4절) --------------------------------------------------------------------

    @Test
    fun `관련도 점수는 풀 안에서 정규화한 의미와 매체별로 정규화한 인지도와 취향의 합이다`() {
        val top = movie(similarity = 0.9, voteCount = 99, year = 2015, genres = listOf(18))
        val middle = movie(similarity = 0.6, voteCount = 9999, year = 2021, genres = listOf(35))
        val bottom = movie(similarity = 0.3, voteCount = 0, year = 2015, genres = listOf(35))
        val series = tv(similarity = 0.6, voteCount = 9)
        // 조건에 맞지 않아 후보에서 빠지는 작품도 인지도의 분모에는 들어간다(필터를 적용하기 전의 전체).
        movie(similarity = 0.5, voteCount = 999999, genres = listOf(27))
        tv(similarity = 0.5, voteCount = 999, genres = listOf(27))

        val preference = mapOf(
            "genre_ids" to listOf(18), "release_date_ranges" to listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31")),
            "genre_enabled" to true, "era_enabled" to true,
        )
        val result = search(spec(filters = mapOf("genres_none" to listOf(27)), preference = preference))
        val byId = result.path("relevance").associateBy { UUID.fromString(it.path("content_id").asText()) }
        fun parts(id: UUID) = byId.getValue(id).path("score_parts")

        near(1.0, parts(top).path("semantic").asDouble(), "top semantic")
        near(0.5, parts(middle).path("semantic").asDouble(), "middle semantic", 1e-4)
        near(0.5, parts(series).path("semantic").asDouble(), "series semantic", 1e-4)
        near(0.0, parts(bottom).path("semantic").asDouble(), "bottom semantic")
        // 인지도: log(1 + vote_count)를 같은 매체의 최댓값으로 나눈다. 영화와 TV는 따로 정규화한다.
        near(ln(100.0) / ln(1000000.0), parts(top).path("popularity").asDouble(), "top popularity")
        near(ln(10000.0) / ln(1000000.0), parts(middle).path("popularity").asDouble(), "middle popularity")
        near(0.0, parts(bottom).path("popularity").asDouble(), "bottom popularity")
        near(ln(10.0) / ln(1000.0), parts(series).path("popularity").asDouble(), "series popularity")
        // 취향 = 0.7 × 장르 일치 + 0.3 × 시대 일치
        near(1.0, parts(top).path("preference").asDouble(), "top preference")
        near(0.0, parts(middle).path("preference").asDouble(), "middle preference")
        near(0.3, parts(bottom).path("preference").asDouble(), "bottom preference")

        result.path("relevance").forEach {
            val p = it.path("score_parts")
            near(0.85 * p.path("semantic").asDouble() + 0.15 * p.path("popularity").asDouble() + 0.20 * p.path("preference").asDouble(), it.path("score").asDouble(), "score 합")
            listOf("semantic", "popularity", "preference").forEach { key -> assertTrue(p.path(key).isNumber, "관련도의 $key 는 항상 숫자다") }
        }
        // 점수 내림차순이 배열 순서다.
        val scores = result.path("relevance").map { it.path("score").asDouble() }
        assertEquals(scores.sortedDescending(), scores)
        assertEquals(top, ids(result).first())
    }

    @Test
    fun `꺼진 취향 항목은 0이고 나머지를 다시 나누지 않는다`() {
        movie(similarity = 0.9, year = 2015, genres = listOf(18))
        val both = mapOf("genre_ids" to listOf(18), "release_date_ranges" to listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31")))
        fun preferenceOf(genre: Boolean, era: Boolean) =
            search(spec(preference = both + mapOf("genre_enabled" to genre, "era_enabled" to era))).path("relevance")[0].path("score_parts").path("preference").asDouble()

        near(1.0, preferenceOf(genre = true, era = true), "둘 다 켬")
        near(0.7, preferenceOf(genre = true, era = false), "장르만")
        near(0.3, preferenceOf(genre = false, era = true), "시대만")
        near(0.0, preferenceOf(genre = false, era = false), "둘 다 끔")
    }

    @Test
    fun `취향은 가산점이며 선호에 맞지 않는 작품을 후보에서 빼지 않는다`() {
        val liked = movie(similarity = 0.5, genres = listOf(18))
        val other = movie(similarity = 0.5, genres = listOf(27))
        val result = search(spec(preference = noPreference + mapOf("genre_ids" to listOf(18), "genre_enabled" to true)))
        assertEquals(listOf(liked, other), ids(result))
    }

    @Test
    fun `의미 검색 상위 100편 밖의 작품은 점수가 높아질 조건이어도 관련도 후보가 되지 않는다`() {
        repeat(100) { movie(similarity = 0.9, voteCount = 0) }
        // 101번째: 유사도는 가장 낮지만 인지도와 취향은 가장 높다. 100편 안에서만 재정렬하므로 나오지 않는다.
        val outside = movie(similarity = 0.1, voteCount = 1000000, genres = listOf(18))

        val result = search(spec(relevanceLimit = 100, preference = noPreference + mapOf("genre_ids" to listOf(18), "genre_enabled" to true)))
        assertEquals(100, result.path("metadata").path("semantic_pool_size").asInt())
        assertEquals(100, result.path("relevance").size())
        assertFalse(ids(result).contains(outside))
    }

    @Test
    fun `상위 100편의 경계에서 유사도가 같으면 투표 수가 많은 쪽이 풀에 들어간다`() {
        repeat(99) { movie(similarity = 0.9) }
        val kept = movie(similarity = 0.5, voteCount = 500)
        val dropped = movie(similarity = 0.5, voteCount = 10)

        val result = search(spec(relevanceLimit = 100))
        assertTrue(ids(result).contains(kept))
        assertFalse(ids(result).contains(dropped))
    }

    @Test
    fun `풀의 의미 점수가 전부 같으면 정규화한 값은 전부 0이다`() {
        repeat(3) { movie(similarity = 0.7) }
        search(spec()).path("relevance").forEach { near(0.0, it.path("score_parts").path("semantic").asDouble(), "semantic") }
    }

    @Test
    fun `점수가 같으면 투표 수가 많은 쪽이 앞이고 그래도 같으면 content_id가 작은 쪽이 앞이다`() {
        // 풀의 의미 점수가 전부 같고 투표 수가 0이면 점수는 모두 0이다.
        val sameVotes = (1..4).map { movie(similarity = 0.7, voteCount = 0) }
        assertEquals(sameVotes.sortedBy { it.toString() }, ids(search(spec())))

        // 유명작: 유사도와 취향이 같으면 점수가 같다. 투표 수가 많은 쪽, 그래도 같으면 content_id가 작은 쪽이다.
        clearData()
        movie(similarity = 0.9, voteCount = 0) // 관련도 1편을 채워 아래 작품이 유명작에 남게 한다
        val more = movie(similarity = 0.6, voteCount = 5000)
        val less = (1..2).map { movie(similarity = 0.6, voteCount = 2000) }.sortedBy { it.toString() }
        assertEquals(listOf(more) + less, ids(search(spec(relevanceLimit = 1, famousLimit = 3)), "famous"))
    }

    @Test
    fun `같은 collection은 관련도와 유명작에서 각각 순서가 가장 앞선 한 편만 남는다`() {
        val first = movie(similarity = 0.9, voteCount = 5000, collection = 7)
        val second = movie(similarity = 0.8, voteCount = 5000, collection = 7)
        val alone = movie(similarity = 0.7, voteCount = 5000)
        val otherCollection = movie(similarity = 0.6, voteCount = 5000, collection = 8)

        val relevance = search(spec())
        assertEquals(listOf(first, alone, otherCollection), ids(relevance))
        assertEquals(7, relevance.path("relevance")[0].path("collection_id").asInt())
        assertFalse(ids(relevance).contains(second))

        // 관련도를 0편에 가깝게 줄일 수 없으므로(최소 1), 관련도 1편(first)을 뺀 유명작에서 본다.
        // 유명작은 관련도와 따로 collection을 정리한다: 7번에서는 first가 남고 관련도와 겹쳐 빠진다. second는 돌아오지 않는다.
        val famous = search(spec(relevanceLimit = 1, famousLimit = 5))
        assertEquals(listOf(first), ids(famous))
        assertEquals(listOf(alone, otherCollection), ids(famous, "famous"))
    }

    @Test
    fun `유명작은 기준을 넘는 작품만 뽑고 한국어 원작과 그 밖의 작품, 영화와 TV의 기준이 다르다`() {
        val anchor = movie(similarity = 0.99, voteCount = 0) // 관련도 1편
        val koMovie = movie(similarity = 0.5, voteCount = 100, language = "ko")
        movie(similarity = 0.5, voteCount = 99, language = "ko")
        val enMovie = movie(similarity = 0.5, voteCount = 1000, language = "en")
        movie(similarity = 0.5, voteCount = 999, language = "en")
        movie(similarity = 0.5, voteCount = 999, language = null) // 원어를 모르면 그 밖의 기준이다
        val koTv = tv(similarity = 0.5, voteCount = 20, language = "ko")
        tv(similarity = 0.5, voteCount = 19, language = "ko")
        val enTv = tv(similarity = 0.5, voteCount = 200, language = "en")
        tv(similarity = 0.5, voteCount = 199, language = "en")

        val result = search(spec(relevanceLimit = 1, famousLimit = 10))
        assertEquals(listOf(anchor), ids(result))
        assertEquals(setOf(koMovie, enMovie, koTv, enTv), ids(result, "famous").toSet())
        result.path("famous").forEach { assertEquals("famous", it.path("slot").asText()) }
    }

    @Test
    fun `유명작 점수는 정규화한 의미와 취향의 합이고 인지도는 null이다`() {
        val anchor = movie(similarity = 0.99, voteCount = 5000) // 관련도 1편. 유명작 풀에도 들어가 정규화의 최댓값이 된다
        val high = movie(similarity = 0.8, voteCount = 5000, genres = listOf(35))
        val liked = movie(similarity = 0.7, voteCount = 5000, genres = listOf(18))
        val low = movie(similarity = 0.6, voteCount = 5000, genres = listOf(35))

        val preference = noPreference + mapOf("genre_ids" to listOf(18), "genre_enabled" to true)
        val result = search(spec(relevanceLimit = 1, famousLimit = 3, preference = preference))
        assertEquals(listOf(anchor), ids(result))
        // 정규화는 관련도와 겹치는 작품(anchor)을 빼기 전의 집합(0.99, 0.8, 0.7, 0.6) 안에서 한다.
        val byId = result.path("famous").associateBy { UUID.fromString(it.path("content_id").asText()) }
        near((0.8 - 0.6) / (0.99 - 0.6), byId.getValue(high).path("score_parts").path("semantic").asDouble(), "high semantic", 1e-4)
        near((0.7 - 0.6) / (0.99 - 0.6), byId.getValue(liked).path("score_parts").path("semantic").asDouble(), "liked semantic", 1e-4)
        near(0.0, byId.getValue(low).path("score_parts").path("semantic").asDouble(), "low semantic")
        result.path("famous").forEach {
            val p = it.path("score_parts")
            assertTrue(p.has("popularity") && p.path("popularity").isNull, "유명작의 popularity는 null이다")
            near(p.path("semantic").asDouble() + 0.20 * p.path("preference").asDouble(), it.path("score").asDouble(), "유명작 score 합")
        }
        // 취향 가산점(0.20 × 0.7 = 0.14)으로 liked(0.256 + 0.14)가 high(0.513)를 넘지는 못한다. 순서는 점수순이다.
        assertEquals(listOf(high, liked, low), ids(result, "famous"))

        // 취향이 모두 꺼진 요청도 정규화한 값을 넣는다: preference = 0, score = semantic.
        search(spec(relevanceLimit = 1, famousLimit = 3)).path("famous").forEach {
            near(0.0, it.path("score_parts").path("preference").asDouble(), "preference")
            near(it.path("score_parts").path("semantic").asDouble(), it.path("score").asDouble(), "score = semantic")
        }
    }

    @Test
    fun `유명작은 의미 유사도 상위 famous_limit의 3배 안에서만 다시 정렬한다`() {
        val anchor = movie(similarity = 0.99, voteCount = 0, genres = listOf(18))
        val inside = listOf(0.700, 0.699, 0.698).map { movie(similarity = it, voteCount = 5000) }
        // 4번째: 풀에 들어갔다면 취향 가산점(0.14)으로 1위가 될 작품이다. famous_limit(1) × 3편 밖이라 뽑히지 않는다.
        movie(similarity = 0.697, voteCount = 5000, genres = listOf(18))
        movie(similarity = 0.3, voteCount = 5000)

        val result = search(spec(relevanceLimit = 1, famousLimit = 1, preference = noPreference + mapOf("genre_ids" to listOf(18), "genre_enabled" to true)))
        assertEquals(listOf(anchor), ids(result))
        assertEquals(listOf(inside.first()), ids(result, "famous"))
    }

    @Test
    fun `유명작이 모자라면 더 찾지 않고 famous_limit이 0이면 유명작을 뽑지 않는다`() {
        val famousOne = movie(similarity = 0.9, voteCount = 5000)
        val famousTwo = movie(similarity = 0.8, voteCount = 5000)
        movie(similarity = 0.7, voteCount = 10)

        // 관련도 10편에 유명작 두 편이 모두 들어가므로 유명작은 0편이다. 기준 미달 작품으로 채우지 않는다.
        val all = search(spec(relevanceLimit = 10, famousLimit = 5))
        assertEquals(3, all.path("relevance").size())
        assertTrue(all.path("famous").isEmpty)

        val one = search(spec(relevanceLimit = 1, famousLimit = 5))
        assertEquals(listOf(famousOne), ids(one))
        assertEquals(listOf(famousTwo), ids(one, "famous"))
        assertEquals(1, one.path("metadata").path("result_count").path("famous").asInt())

        val none = search(spec(relevanceLimit = 1, famousLimit = 0))
        assertTrue(none.path("famous").isEmpty)
        assertEquals(0, none.path("metadata").path("result_count").path("famous").asInt())
    }

    @Test
    fun `유명작에도 같은 검색 전 조건이 적용된다`() {
        movie(similarity = 0.99, voteCount = 0, genres = listOf(18))
        val match = movie(similarity = 0.5, voteCount = 5000, genres = listOf(18))
        movie(similarity = 0.9, voteCount = 5000, genres = listOf(27))

        val result = search(spec(filters = mapOf("genres_any" to listOf(18)), relevanceLimit = 1, famousLimit = 5))
        assertEquals(listOf(match), ids(result, "famous"))
        assertEquals(listOf(18), result.path("famous")[0].path("filter_evidence").path("genres_any").map { it.asInt() })
    }

    // 입력 검증 (3절, 3.3절, 6절) ---------------------------------------------------------------

    @Test
    fun `filters에 지원하지 않는 조건이 있으면 UNSUPPORTED_FILTER로 거절하고 정상 0건으로 바꾸지 않는다`() {
        movie()
        for (key in listOf("reference_titles", "exclude_titles", "episode", "unknown")) {
            assertEquals("UNSUPPORTED_FILTER", errorCode(spec(filters = mapOf(key to listOf("x"))), key), key)
        }
        // 값이 null이어도 지원하지 않는 키라는 판정이 먼저다.
        assertEquals("UNSUPPORTED_FILTER", errorCode(mutated(spec(), listOf("filters", "reference_titles"), "null")))
        // p_spec 최상위의 모르는 키는 조건이 아니라 형식 오류다.
        assertInvalid(mutated(spec(), listOf("reference_titles"), "[]"), "최상위의 모르는 키")
    }

    @Test
    fun `필드마다 누락, null, 타입 오류, 형식 오류, 범위 밖은 INVALID_SEARCH_INPUT으로 거절한다`() {
        movie()
        val base = spec(
            filters = mapOf(
                "media" to "movie", "genres_any" to listOf(18), "genres_all" to listOf(18), "genres_none" to listOf(27),
                "runtime_min" to 0, "runtime_max" to 600, "kids_safe" to false, "rating_max" to "19", "countries" to listOf("KR"),
                "languages" to listOf("ko"), "release_year_min" to 1, "release_year_max" to 9999, "seasons_min" to 0, "seasons_max" to 100,
                "episodes_min" to 0, "episodes_max" to 10000, "people" to listOf("이름"),
            ),
            preference = mapOf(
                "genre_ids" to listOf(18), "release_date_ranges" to listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31")),
                "genre_enabled" to true, "era_enabled" to true,
            ),
            releaseDateRanges = listOf(mapOf("from" to "2010-01-01", "to" to "2019-12-31")),
        )
        assertEquals("OK", search(base).path("status").asText(), "기준 spec은 통과해야 합니다")

        val cases = mutableListOf<Pair<List<String>, String?>>()
        fun bad(path: String, vararg values: String?) = values.forEach { cases += path.split(".") to it }

        // 최상위 필수 필드: 누락과 null, 타입 오류
        for (key in listOf("contract_version", "mapping_version", "policy_version", "embedding_profile", "filter_groups", "filters",
            "ott_provider_ids", "excluded_content_ids", "preference", "region", "offer_type", "relevance_limit", "famous_limit")) {
            bad(key, null, "null")
        }
        bad("contract_version", "\"rag-search-v1\"", "2")
        bad("mapping_version", "1", "\"\"", "\"  \"", "{}")
        bad("policy_version", "1", "\"\"", "[]")
        bad("embedding_profile", "[]", "\"x\"")
        bad("embedding_profile.extra", "1")
        bad("filter_groups", "{}", "\"x\"", "[1]", "[null]")
        bad("filters", "[]", "\"x\"", "1")
        bad("ott_provider_ids", "{}", "[1]", "[null]", "[\"not-a-uuid\"]")
        bad("excluded_content_ids", "{}", "[1]", "[null]", "[\"not-a-uuid\"]")
        bad("region", "\"US\"", "1")
        bad("offer_type", "\"rent\"", "1")
        bad("relevance_limit", "0", "101", "-1", "1.5", "\"10\"", "2147483648", "true")
        bad("famous_limit", "101", "-1", "1.5", "\"5\"", "2147483648")
        bad("release_date_ranges", "null", "{}", "[1]", "[{}]", "[{\"from\":\"2010-01-01\"}]", "[{\"from\":\"2010-01-01\",\"to\":null}]",
            "[{\"from\":\"2010-1-1\",\"to\":\"2019-12-31\"}]", "[{\"from\":\"2010-02-30\",\"to\":\"2019-12-31\"}]",
            "[{\"from\":\"2020-01-01\",\"to\":\"2019-12-31\"}]", "[{\"from\":\"2010-01-01\",\"to\":\"2019-12-31\",\"x\":1}]")

        // filters: null, 타입, 형식, 범위, 빈 배열, 중복
        for (key in base.path("filters").fieldNames()) bad("filters.$key", "null")
        bad("filters.media", "\"film\"", "1", "[\"movie\"]")
        for (key in listOf("genres_any", "genres_all", "genres_none")) {
            bad("filters.$key", "[]", "18", "\"18\"", "[\"18\"]", "[null]", "[0]", "[-1]", "[1.5]", "[18,18]", "[2147483648]", "{}")
        }
        for (key in listOf("runtime_min", "runtime_max")) bad("filters.$key", "-1", "601", "1.5", "\"90\"", "2147483648", "true", "[90]")
        for (key in listOf("release_year_min", "release_year_max")) bad("filters.$key", "0", "10000", "-2020", "2020.5", "\"2020\"")
        for (key in listOf("seasons_min", "seasons_max")) bad("filters.$key", "-1", "101", "1.5", "\"1\"")
        for (key in listOf("episodes_min", "episodes_max")) bad("filters.$key", "-1", "10001", "1.5", "\"1\"")
        bad("filters.kids_safe", "\"true\"", "1", "0")
        bad("filters.rating_max", "\"18\"", "12", "\"all\"", "[\"12\"]")
        bad("filters.countries", "[]", "\"KR\"", "[\"kr\"]", "[\"KOR\"]", "[1]", "[null]", "[\"KR\",\"KR\"]")
        bad("filters.languages", "[]", "\"ko\"", "[\"KO\"]", "[\"kor\"]", "[1]", "[null]", "[\"ko\",\"ko\"]")
        bad("filters.people", "[]", "\"이름\"", "[\"\"]", "[1]", "[null]", "[\"이름\",\"이름\"]")

        // preference: 네 키가 모두 필수
        for (key in listOf("genre_ids", "release_date_ranges", "genre_enabled", "era_enabled")) bad("preference.$key", null, "null")
        bad("preference.extra", "1")
        bad("preference.genre_ids", "{}", "[\"18\"]", "[0]", "[1.5]", "[18,18]", "[null]")
        bad("preference.genre_enabled", "\"true\"", "1")
        bad("preference.era_enabled", "\"false\"", "0")
        bad("preference.release_date_ranges", "{}", "[1]", "[{\"from\":\"2010-01-01\"}]", "[{\"from\":\"2010-02-30\",\"to\":\"2019-12-31\"}]",
            "[{\"from\":\"2020-01-01\",\"to\":\"2019-12-31\"}]")

        for ((path, json) in cases) {
            val label = "${path.joinToString(".")} = ${json ?: "(누락)"}"
            assertInvalid(mutated(base, path, json), label)
        }

        // 최소값이 최대값보다 크면 거절한다.
        for (name in listOf("runtime", "release_year", "seasons", "episodes")) {
            assertInvalid(spec(filters = mapOf("${name}_min" to 50, "${name}_max" to 10)), "$name 최소 > 최대")
        }
        // 최소값과 최대값이 같으면 통과한다.
        assertEquals("OK", search(spec(filters = mapOf("runtime_min" to 100, "runtime_max" to 100))).path("status").asText())
    }

    @Test
    fun `질의 벡터의 차원이나 norm이 틀리면 거절한다`() {
        movie()
        assertEquals("INVALID_SEARCH_INPUT", errorCode(spec(), vector = "[1,0,0]"))
        assertEquals("INVALID_SEARCH_INPUT", errorCode(spec(), vector = (0 until 1024).joinToString(",", "[", "]") { "0.5" }))
    }

    @Test
    fun `버전과 정책 값이 맞지 않으면 v1과 같은 오류 코드로 거절한다`() {
        movie()
        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(mutated(spec(), listOf("mapping_version"), "\"unknown-map\"")))
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "unknown-policy")))
        // v1의 정책은 식이 달라 v2에서 쓸 수 없다.
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec(policyVersion = "rag-rerank-v1")))
        assertEquals("EMBEDDING_PROFILE_MISMATCH", errorCode(mutated(spec(), listOf("embedding_profile", "model"), "\"other-model\"")))
        assertEquals("EMBEDDING_PROFILE_MISMATCH", errorCode(mutated(spec(), listOf("embedding_profile", "dimension"), "768")))

        db.update("update rag.rerank_policies set is_active = false where policy_version = 'rag-rerank-v2'")
        try {
            assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(spec()))
        } finally {
            db.update("update rag.rerank_policies set is_active = true where policy_version = 'rag-rerank-v2'")
        }
    }

    @Test
    fun `입력 상한마다 상한 값은 통과하고 상한보다 1 큰 값은 거절한다`() {
        movie()
        fun ints(count: Int) = (1..count).toList()
        fun uuids(count: Int) = (1..count).map { UUID.randomUUID().toString() }
        fun names(count: Int) = (1..count).map { "name$it" }
        fun codes(count: Int, alphabet: CharRange) = alphabet.flatMap { a -> alphabet.map { b -> "$a$b" } }.take(count)
        val range = mapOf("from" to "2010-01-01", "to" to "2019-12-31")
        val netflix = ott("Netflix")

        /** [path]에 [limit]개(또는 값)를 넣으면 통과하고 하나 더 넣으면 거절되는지 본다. */
        fun boundary(label: String, path: List<String>, atLimit: Any, overLimit: Any, base: ObjectNode = spec()) {
            val ok = mutated(base, path, mapper.writeValueAsString(atLimit))
            assertEquals("OK", search(ok).path("status").asText(), "$label: 상한 값은 통과해야 합니다")
            assertInvalid(mutated(base, path, mapper.writeValueAsString(overLimit)), "$label: 상한보다 1 큰 값")
        }

        for (key in listOf("genres_any", "genres_all", "genres_none")) boundary("filters.$key 100개", listOf("filters", key), ints(100), ints(101))
        boundary("preference.genre_ids 100개", listOf("preference", "genre_ids"), ints(100), ints(101))
        boundary("ott_provider_ids 100개", listOf("ott_provider_ids"), uuids(99) + netflix.toString(), uuids(100) + netflix.toString())
        boundary("release_date_ranges 100개", listOf("release_date_ranges"), List(100) { range }, List(101) { range })
        boundary("preference.release_date_ranges 100개", listOf("preference", "release_date_ranges"), List(100) { range }, List(101) { range })
        boundary("excluded_content_ids 1000개", listOf("excluded_content_ids"), uuids(1000), uuids(1001))
        boundary("filters.people 100개", listOf("filters", "people"), names(100), names(101))
        boundary("filters.people 이름 100자", listOf("filters", "people"), listOf("가".repeat(100)), listOf("가".repeat(101)))
        boundary("filters.countries 100개", listOf("filters", "countries"), codes(100, 'A'..'Z'), codes(101, 'A'..'Z'))
        boundary("filters.languages 100개", listOf("filters", "languages"), codes(100, 'a'..'z'), codes(101, 'a'..'z'))
        for (key in listOf("runtime_min", "runtime_max")) boundary("filters.$key 600", listOf("filters", key), 600, 601)
        for (key in listOf("release_year_min", "release_year_max")) boundary("filters.$key 9999", listOf("filters", key), 9999, 10000)
        for (key in listOf("seasons_min", "seasons_max")) boundary("filters.$key 100", listOf("filters", key), 100, 101)
        for (key in listOf("episodes_min", "episodes_max")) boundary("filters.$key 10000", listOf("filters", key), 10000, 10001)
        boundary("relevance_limit 100", listOf("relevance_limit"), 100, 101)
        boundary("famous_limit 100", listOf("famous_limit"), 100, 101)

        // 장르 ID의 값: 9자리(999999999)까지 받고 10자리(1000000000)부터 거절한다. 정수 변환이 넘치지 않게 둔 제한이다.
        for (path in listOf(listOf("filters", "genres_any"), listOf("filters", "genres_all"), listOf("filters", "genres_none"), listOf("preference", "genre_ids"))) {
            boundary("${path.joinToString(".")} 장르 ID 999999999", path, listOf(999999999), listOf(1000000000))
        }

        // 버전 문자열 100자: 100자는 형식 검사를 통과해 값 대조 오류가 되고, 101자는 형식 오류다.
        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(mutated(spec(), listOf("mapping_version"), "\"${"m".repeat(100)}\"")))
        assertInvalid(mutated(spec(), listOf("mapping_version"), "\"${"m".repeat(101)}\""), "mapping_version 101자")
        assertEquals("POLICY_VERSION_UNAVAILABLE", errorCode(mutated(spec(), listOf("policy_version"), "\"${"p".repeat(100)}\"")))
        assertInvalid(mutated(spec(), listOf("policy_version"), "\"${"p".repeat(101)}\""), "policy_version 101자")
    }

    @Test
    fun `filter_groups의 상한은 20개이고 묶음 안의 목록은 장르 50개와 선택지 100개다`() {
        movie()
        fun group(selected: Int = 1, must: Int = 0, any: Int = 1) = mapOf(
            "group_option_id" to UUID.randomUUID().toString(),
            "selected_option_ids" to (1..selected).map { UUID.randomUUID().toString() },
            "media_types" to listOf("movie"),
            "must_genre_ids" to (1..must).map { 100000 + it },
            "any_genre_ids" to (1..any).map { 200000 + it },
        )
        // 상한 안의 요청은 형식 검사를 통과해 값 대조 단계(없는 장르 ID)까지 간다. 상한을 넘으면 형식 오류다.
        fun code(groups: List<Map<String, Any?>>) = errorCode(spec(filterGroups = groups))
        assertEquals("UNKNOWN_OR_INACTIVE_OPTION", code(List(20) { group() }))
        assertEquals("INVALID_SEARCH_INPUT", code(List(21) { group() }))
        assertEquals("UNKNOWN_OR_INACTIVE_OPTION", code(listOf(group(must = 50, any = 50, selected = 100))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group(must = 51))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group(any = 51))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group(selected = 101))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group(any = 0))))
        // 장르 ID의 값도 같다: 999999999는 형식 검사를 통과해 값 대조 오류가 되고, 1000000000은 형식 오류다.
        assertEquals("UNKNOWN_OR_INACTIVE_OPTION", code(listOf(group() + ("any_genre_ids" to listOf(999999999)))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group() + ("any_genre_ids" to listOf(1000000000)))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group() + ("must_genre_ids" to listOf(1000000000)))))
        assertEquals("INVALID_SEARCH_INPUT", code(listOf(group(selected = 0))))
    }

    @Test
    fun `p_spec 전체가 64KB를 넘으면 필드별 상한 안에 있어도 거절한다`() {
        movie()
        // 제외 목록 1,000개(약 39KB)는 통과한다.
        val excluded = (1..1000).map { UUID.randomUUID() }
        assertEquals("OK", search(spec(excludedContentIds = excluded)).path("status").asText())
        // 여기에 한글 100자 이름 100개(약 30KB)를 더하면 필드별 상한 안이지만 전체가 64KB를 넘는다.
        val names = (1..100).map { "가".repeat(97) + it.toString().padStart(3, '0') }
        val large = spec(excludedContentIds = excluded, filters = mapOf("people" to names))
        assertTrue(mapper.writeValueAsString(large).toByteArray().size > 65536)
        assertInvalid(large, "64KB 초과")
    }

    // 권한 -----------------------------------------------------------------------------------

    @Test
    fun `호출자 역할은 v2 함수를 실행할 수 있고 함수가 읽는 표를 직접 읽을 수 없다`() {
        val film = movie().also { person(it, "cast", "배우"); country(it, "KR") }
        val role = asRole(callerRole)

        assertEquals(listOf(film), ids(search(spec(filters = mapOf("people" to listOf("배우"), "countries" to listOf("KR"))), role)))

        val denied = listOf(
            "select count(*) from catalog.contents",
            "select count(*) from catalog.movie_details",
            "select count(*) from catalog.tv_series_details",
            "select count(*) from catalog.content_credits",
            "select count(*) from catalog.people",
            "select count(*) from catalog.content_countries",
            "select count(*) from catalog.content_external_ids",
            "select count(*) from rag.rerank_policies",
            "select count(*) from rag.content_embeddings",
            "update rag.rerank_policies set is_active = false",
        )
        for (sql in denied) {
            val result = runCatching { role.execute(sql) }
            assertEquals("42501", (result.exceptionOrNull()?.cause as? PSQLException)?.sqlState, "허용됐습니다: $sql")
        }
    }

    @Test
    fun `v2 함수는 PUBLIC이 실행할 수 없고 소유자는 표에 쓸 수 없는 전용 역할이다`() {
        val publicGrants = db.queryForObject(
            "select count(*) from pg_proc p cross join lateral aclexplode(p.proacl) a where p.proname = 'search_contents_v2' and a.grantee = 0",
            Int::class.java,
        )
        assertEquals(0, publicGrants)
        val grantees = db.queryForList(
            "select r.rolname from pg_proc p cross join lateral aclexplode(p.proacl) a join pg_roles r on r.oid = a.grantee " +
                "where p.proname = 'search_contents_v2' and a.privilege_type = 'EXECUTE'",
            String::class.java,
        )
        assertEquals(setOf(definerRole, callerRole), grantees.toSet())

        val function = db.queryForMap(
            "select r.rolname as owner, p.prosecdef as definer, p.proconfig::text as config from pg_proc p " +
                "join pg_namespace n on n.oid = p.pronamespace join pg_roles r on r.oid = p.proowner " +
                "where n.nspname = 'rag' and p.proname = 'search_contents_v2'",
        )
        assertEquals(definerRole, function["owner"])
        assertEquals(true, function["definer"])
        // V30(이슈 #74): 함수 안에서 nested loop 결합을 끈다. 함수를 다시 정의할 때 이 설정이 빠지면 여기서 걸린다.
        assertEquals("{\"search_path=pg_catalog, pg_temp\",enable_nestloop=off}", function["config"])
        assertFalse(db.queryForObject("select has_schema_privilege(?, 'rag', 'CREATE')", Boolean::class.java, definerRole)!!)

        val film = movie()
        val owner = asRole(definerRole)
        val denied = listOf(
            "update catalog.movie_details set runtime_minutes = 1 where content_id = '$film'",
            "delete from catalog.content_credits",
            "delete from catalog.people",
            "delete from catalog.content_countries",
            "delete from catalog.content_external_ids",
            "update rag.rerank_policies set preference_weight = 1 where policy_version = 'rag-rerank-v2'",
        )
        for (sql in denied) {
            val result = runCatching { owner.execute(sql) }
            assertEquals("42501", (result.exceptionOrNull()?.cause as? PSQLException)?.sqlState, "허용됐습니다: $sql")
        }
    }

    // 재정렬 정책 표 ---------------------------------------------------------------------------

    @Test
    fun `정책 표는 v1 행을 그대로 두고 식마다 활성 정책을 하나만 허용한다`() {
        val v1 = db.queryForMap("select * from rag.rerank_policies where policy_version = 'rag-rerank-v1'")
        assertEquals("shift_scale_v1", v1["cosine_transform"])
        assertEquals(10000, v1["vote_count_cap"])
        assertEquals(true, v1["is_active"])
        assertEquals(null, v1["preference_weight"])

        val v2 = db.queryForMap("select * from rag.rerank_policies where policy_version = 'rag-rerank-v2'")
        assertEquals("minmax_pool_v1", v2["cosine_transform"])
        assertEquals(true, v2["is_active"])
        assertEquals("0.8500/0.1500/0.2000/0.7000/0.3000", listOf("semantic_weight", "quality_weight", "preference_weight", "preference_genre_weight", "preference_era_weight").joinToString("/") { v2[it].toString() })

        fun rejected(sql: String) = assertTrue(runCatching { db.update(sql) }.isFailure, "허용됐습니다: $sql")
        // 같은 식의 활성 정책은 하나뿐이다.
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap, is_active) values ('second-v1', 'shift_scale_v1', 0.5, 0.5, 100, true)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, preference_weight, preference_genre_weight, preference_era_weight, is_active) values ('second-v2', 'minmax_pool_v1', 0.85, 0.15, 0.2, 0.7, 0.3, true)")
        // 식에 맞지 않는 컬럼 조합은 거절한다.
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, is_active) values ('v1-without-cap', 'shift_scale_v1', 0.5, 0.5, false)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap, preference_weight, preference_genre_weight, preference_era_weight, is_active) values ('v2-with-cap', 'minmax_pool_v1', 0.85, 0.15, 100, 0.2, 0.7, 0.3, false)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, is_active) values ('v2-without-preference', 'minmax_pool_v1', 0.85, 0.15, false)")
        rejected("insert into rag.rerank_policies (policy_version, cosine_transform, semantic_weight, quality_weight, vote_count_cap, is_active) values ('unknown-formula', 'other', 0.5, 0.5, 100, false)")
    }
}

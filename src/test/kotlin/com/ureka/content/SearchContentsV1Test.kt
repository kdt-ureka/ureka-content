package com.ureka.content

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.postgresql.util.PSQLException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.util.UUID
import java.util.stream.Stream

/**
 * V14: rag.search_contents_v1 (ureka-docs db/erd-v1.1/02_검색함수_인터페이스_정의서.md,
 * 검색함수_계약 폴더). 전용 DB를 만들어 전체 Flyway를 돌리고 지운다(IngestWriterTest와 같은 패턴).
 */
class SearchContentsV1Test {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")
    private fun withVector(database: String) = DriverManagerDataSource("$url/$database?currentSchema=catalog,public", "postgres", "")

    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_search_contents_test"
    private val callerRole = "${temporary}_recommend_search"
    private val definerRole = "${temporary}_rag_search_definer"
    private val db = JdbcTemplate(withVector(temporary))
    private val mapper = ObjectMapper()
    private val roleSources = mutableListOf<SingleConnectionDataSource>()

    private val movieA = UUID.randomUUID()
    private val movieB = UUID.randomUUID()
    private val tvC = UUID.randomUUID()
    private val netflix = UUID.randomUUID()
    private val watcha = UUID.randomUUID()

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
        Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).load().migrate()
        // contents.content_type은 preference_options(kind='CONTENT_TYPE', code)를 참조한다.
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', 'movie', '영화'), (?, 'CONTENT_TYPE', 'tv', 'TV')", UUID.randomUUID(), UUID.randomUUID())
    }

    @AfterEach
    fun dropDatabase() {
        roleSources.forEach { it.destroy() }
        roleSources.clear()
        unprivilegedSource?.let { admin.execute("drop role if exists \"$unprivilegedRole\"") }
        unprivilegedSource = null
        admin.execute("drop database if exists $temporary with (force)")
    }

    private fun asRole(role: String): JdbcTemplate {
        val single = SingleConnectionDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", "", true)
        roleSources.add(single)
        return JdbcTemplate(single).also { it.execute("set role \"$role\"") }
    }

    private fun caller() = asRole(callerRole)
    private fun owner() = asRole(definerRole)

    private fun content(id: UUID, mediaType: String = "movie", year: Int = 2020, voteAverage: Double = 5.0, voteCount: Int = 100) {
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at, vote_average, vote_count) " +
                "values (?, ?, 'title', 'title', 'overview', ?, make_date(?, 1, 1), ?, now(), true, null, ?, ?)",
            id, mediaType, year, year, mediaType, voteAverage, voteCount,
        )
        if (mediaType == "movie") db.update("insert into catalog.movie_details (content_id) values (?)", id)
        else db.update("insert into catalog.tv_series_details (content_id) values (?)", id)
    }

    private fun genres(id: UUID, vararg genreIds: Int) = genreIds.forEach { db.update("insert into catalog.content_genres values (?, ?)", id, it) }

    private fun document(contentId: UUID, version: Int = 1): Long = db.queryForObject(
        "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, generation_status, generated_at) " +
            "values (?, ?, 'title', repeat('a', 64), repeat('b', 64), 'completed', now()) returning document_id",
        Long::class.java,
        contentId, version,
    )!!

    private fun embedding(documentId: Long, vector: String, version: Int = 1): Long = db.queryForObject(
        "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, is_active, status, embedded_at) " +
            "values (?, 'gemini-embedding-001', ?, repeat('c', 64), ?::vector, true, 'completed', now()) returning embedding_id",
        Long::class.java,
        documentId, version, vector,
    )!!

    /** 한 차원만 1이고 나머지는 0인 단위 벡터. request.example.json과 같은 형식이다. */
    private fun oneHot(dim: Int): String = (0 until 1024).joinToString(",", "[", "]") { if (it == dim) "1" else "0" }

    private fun ottProvider(id: UUID, code: String, active: Boolean = true) =
        db.update("insert into catalog.ott_providers (ott_provider_id, code, name, is_active) values (?, ?, ?, ?)", id, code, code, active)

    private fun ottAvailability(contentId: UUID, providerId: UUID, available: Boolean = true) = db.update(
        "insert into catalog.content_ott_availability (content_id, ott_provider_id, is_available, first_seen_at, last_seen_at, last_changed_at) " +
            "values (?, ?, ?, now(), now(), now())",
        contentId, providerId, available,
    )

    private val profile = mapOf(
        "model" to "gemini-embedding-001",
        "dimension" to 1024,
        "document_format" to "title_text",
        "query_task" to "RETRIEVAL_QUERY",
        "document_task" to "RETRIEVAL_DOCUMENT",
    )

    /** 화면 분류 선택지(CONTENT_TYPE). is_active=false로 비활성 분류를 만들 수도 있다. */
    private fun contentTypeOption(active: Boolean = true): UUID {
        val id = UUID.randomUUID()
        db.update(
            "insert into catalog.preference_options (option_id, kind, code, label, is_active) values (?, 'CONTENT_TYPE', ?, ?, ?)",
            id, "ct-$id", "ct-$id", active,
        )
        return id
    }

    /** 화면 장르 선택지(GENRE). preference_option_genres로 실제 TMDB 장르 집합을 심는다. */
    private fun genreOption(parent: UUID?, genreIds: List<Int>, active: Boolean = true): UUID {
        val id = UUID.randomUUID()
        db.update(
            "insert into catalog.preference_options (option_id, kind, code, label, parent_option_id, is_active) values (?, 'GENRE', ?, ?, ?, ?)",
            id, "g-$id", "g-$id", parent, active,
        )
        genreIds.forEach { db.update("insert into catalog.preference_option_genres (option_id, genre_id) values (?, ?)", id, it) }
        return id
    }

    /**
     * group_option_id/selected_option_ids가 실제 catalog.preference_options(+preference_option_genres)
     * 행을 가리키는 묶음. V14가 이 둘을 대조하므로(02 정의서 3장 45행) 정상 경로 테스트는 이걸 쓴다.
     */
    private fun group(mediaTypes: List<String>, anyGenreIds: List<Int>, mustGenreIds: List<Int> = emptyList()): Map<String, Any?> {
        val groupOptionId = contentTypeOption()
        val selectedOptionId = genreOption(groupOptionId, anyGenreIds)
        db.update(
            "insert into catalog.mapping_group_rules (mapping_version, group_option_id, media_types, must_genre_ids) " +
                "values ('genre-map-v1', ?, ?::text[], ?::integer[])",
            groupOptionId, mediaTypes.joinToString(",", "{", "}"), mustGenreIds.joinToString(",", "{", "}"),
        )
        db.update(
            "insert into catalog.mapping_genre_rules (mapping_version, selected_option_id, group_option_id, any_genre_ids) " +
                "values ('genre-map-v1', ?, ?, ?::integer[])",
            selectedOptionId, groupOptionId, anyGenreIds.joinToString(",", "{", "}"),
        )
        return mapOf(
            "group_option_id" to groupOptionId.toString(),
            "selected_option_ids" to listOf(selectedOptionId.toString()),
            "media_types" to mediaTypes,
            "must_genre_ids" to mustGenreIds,
            "any_genre_ids" to anyGenreIds,
        )
    }

    /**
     * group_option_id/selected_option_ids가 형식만 맞을 뿐 실제 preference_options에 없는 "원시"
     * 묶음. 존재하지 않는 genre_id(예: catalog.genres에도 없는 값)처럼 real 매핑을 만들 수 없는
     * 테스트, 또는 선택지 대조보다 먼저 거절되는 경로를 확인할 때만 쓴다.
     */
    private fun rawGroup(mediaTypes: List<String>, anyGenreIds: List<Int>, mustGenreIds: List<Int> = emptyList()) = mapOf(
        "group_option_id" to UUID.randomUUID().toString(),
        "selected_option_ids" to listOf(UUID.randomUUID().toString()),
        "media_types" to mediaTypes,
        "must_genre_ids" to mustGenreIds,
        "any_genre_ids" to anyGenreIds,
    )

    private fun spec(
        policyVersion: String = "rag-rerank-v1",
        mappingVersion: String = "genre-map-v1",
        filterGroups: List<Map<String, Any?>> = emptyList(),
        ottProviderIds: List<UUID> = emptyList(),
        excludedContentIds: List<UUID> = emptyList(),
        releaseDateRanges: List<Map<String, String>> = emptyList(),
        candidateLimit: Int = 20,
        contractVersion: String = "rag-search-v1",
        embeddingProfile: Map<String, Any?> = profile,
    ): String = mapper.writeValueAsString(
        mapOf(
            "contract_version" to contractVersion,
            "mapping_version" to mappingVersion,
            "policy_version" to policyVersion,
            "embedding_profile" to embeddingProfile,
            "filter_groups" to filterGroups,
            "ott_provider_ids" to ottProviderIds.map { it.toString() },
            "excluded_content_ids" to excludedContentIds.map { it.toString() },
            "region" to "KR",
            "offer_type" to "flatrate",
            "candidate_limit" to candidateLimit,
            "release_date_ranges" to releaseDateRanges,
        ),
    )

    private fun search(vector: String, specJson: String, jdbc: JdbcTemplate = db) =
        mapper.readTree(jdbc.queryForObject("select rag.search_contents_v1(?::vector, ?::jsonb)::text", String::class.java, vector, specJson))

    /**
     * DETAIL은 "코드 문자열"이 아니라 02 정의서 5장의 "detail.domain_code" 그대로 JSON
     * {"domain_code":"<코드>"}다. recommend(PR#16)가 이 JSON을 파싱해 domain_code로 분기하므로
     * 여기서도 원문 대신 그 필드를 돌려준다.
     */
    private fun domainCode(detail: String?): String? = detail?.let { mapper.readTree(it).path("domain_code").asText(null) }

    private fun searchErrorDetail(vector: String, specJson: String, jdbc: JdbcTemplate = db): String? {
        val result = runCatching { search(vector, specJson, jdbc) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        return domainCode(psql?.serverErrorMessage?.detail)
    }

    /**
     * Codex 재검토(2026-11-10): 잘못된 입력은 전부 22023+DETAIL={"domain_code":"INVALID_SEARCH_INPUT"}
     * 이어야 한다. Postgres 원천 오류(22003 오버플로, 22P02 형식 오류, domain_code 없는 22023 등)가
     * 새어 나가지 않는지 SQLSTATE까지 같이 확인한다.
     */
    private fun assertInvalidSearchInput(vector: String, specJson: String, jdbc: JdbcTemplate = db, label: String = "") {
        val result = runCatching { search(vector, specJson, jdbc) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertEquals("22023", psql?.sqlState, "SQLSTATE가 22023이 아닙니다: $label (${result.exceptionOrNull()})")
        assertEquals("INVALID_SEARCH_INPUT", domainCode(psql?.serverErrorMessage?.detail), "DETAIL.domain_code가 INVALID_SEARCH_INPUT이 아닙니다: $label")
    }

    /** spec() JSON의 한 필드를 계약 밖 타입(문자열 숫자, 잘못된 UUID 등)으로 바꿔 넣는다. */
    private fun specWithRaw(base: String, field: String, rawJsonValue: String): String {
        val node = mapper.readTree(base) as com.fasterxml.jackson.databind.node.ObjectNode
        node.replace(field, mapper.readTree(rawJsonValue))
        return mapper.writeValueAsString(node)
    }

    /** spec() JSON에서 필드 키 자체를 지운다(값이 null인 것과는 다르다 — "누락" 테스트용). */
    private fun specWithout(base: String, field: String): String {
        val node = mapper.readTree(base) as com.fasterxml.jackson.databind.node.ObjectNode
        node.remove(field)
        return mapper.writeValueAsString(node)
    }

    private fun keys(node: com.fasterxml.jackson.databind.JsonNode) = node.fieldNames().asSequence().toSet()

    /** 권한 부정 시험은 "그냥 실패"가 아니라 PostgreSQL의 권한 오류 SQLSTATE(42501)인지까지 확인한다. */
    /**
     * schema USAGE가 없으면 그 안의 함수/타입 이름 자체가 안 보여 42704(undefined_function 등)로
     * 실패한다. USAGE는 있지만 EXECUTE/SELECT가 없을 때는 42501(insufficient_privilege)이다.
     * 둘 다 올바른 거부이므로 호출부가 상황에 맞는 집합을 넘긴다. 기본은 42501만 허용한다.
     */
    private fun assertDenied(label: String, expectedSqlStates: Set<String> = setOf("42501"), action: () -> Unit) {
        val result = runCatching(action)
        assertTrue(result.isFailure, "허용됐습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertTrue(psql?.sqlState in expectedSqlStates, "SQLSTATE가 $expectedSqlStates 가 아닙니다: $label (${result.exceptionOrNull()})")
    }

    private val unprivilegedRole = "${temporary}_unprivileged"
    private var unprivilegedSource: DriverManagerDataSource? = null

    /** EXECUTE/USAGE/SELECT 아무것도 받지 않은 실제 LOGIN 역할. SET ROLE 자체도 거부돼야 한다. */
    private fun unprivileged(): JdbcTemplate {
        admin.execute("drop role if exists \"$unprivilegedRole\"")
        admin.execute("create role \"$unprivilegedRole\" login password 'test-only-pw'")
        val source = DriverManagerDataSource("$url/$temporary?currentSchema=catalog,public", unprivilegedRole, "test-only-pw")
        unprivilegedSource = source
        return JdbcTemplate(source)
    }

    @Test
    fun `정상 결과는 계약 schema를 그대로 따르고 semantic_score 순서로 정렬한다`() {
        content(movieA)
        content(movieB)
        embedding(document(movieA), oneHot(0))
        embedding(document(movieB), oneHot(1))

        val result = search(oneHot(0), spec())
        assertEquals("rag-search-v1", result.path("contract_version").asText())
        assertEquals("OK", result.path("status").asText())
        assertEquals(setOf("contract_version", "status", "items", "metadata"), keys(result))

        val items = result.path("items")
        assertEquals(2, items.size())
        assertEquals(setOf("content_id", "media_type", "semantic_score", "final_score", "document_id", "document_version", "embedding_id", "embedding_version"), keys(items[0]))
        assertEquals(movieA.toString(), items[0].path("content_id").asText())
        assertEquals(1.0, items[0].path("semantic_score").asDouble(), 0.0001)
        assertTrue(items[0].path("final_score").asDouble() > items[1].path("final_score").asDouble())

        val metadata = result.path("metadata")
        assertEquals(setOf("result_count", "mapping_version", "policy_version", "embedding_profile"), keys(metadata))
        assertEquals(2, metadata.path("result_count").asInt())
        assertEquals("genre-map-v1", metadata.path("mapping_version").asText())
        assertEquals("rag-rerank-v1", metadata.path("policy_version").asText())
        assertEquals(profile, mapper.convertValue(metadata.path("embedding_profile"), Map::class.java))
    }

    @Test
    fun `후보가 없으면 정상 0건이다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))

        val result = search(oneHot(0), spec(excludedContentIds = listOf(movieA)))
        assertEquals("OK", result.path("status").asText())
        assertEquals(0, result.path("items").size())
        assertEquals(0, result.path("metadata").path("result_count").asInt())
    }

    @Test
    fun `genre는 묶음 내부 ALL과 ANY, 묶음 사이 OR로 거른다`() {
        content(movieA)
        content(movieB)
        genres(movieA, 18, 53) // Drama + Thriller: must(18) AND any(53,28) 만족
        genres(movieB, 18) // Drama만: any(53,28) 불만족이라 제외
        embedding(document(movieA), oneHot(0))
        embedding(document(movieB), oneHot(0))

        val result = search(oneHot(0), spec(filterGroups = listOf(group(listOf("movie"), anyGenreIds = listOf(53, 28), mustGenreIds = listOf(18)))))
        assertEquals(listOf(movieA.toString()), result.path("items").map { it.path("content_id").asText() })
    }

    @Test
    fun `media_type이 묶음과 다르면 제외한다`() {
        content(movieA, mediaType = "movie")
        content(tvC, mediaType = "tv")
        genres(movieA, 18)
        genres(tvC, 18)
        embedding(document(movieA), oneHot(0))
        embedding(document(tvC), oneHot(0))

        val result = search(oneHot(0), spec(filterGroups = listOf(group(listOf("tv"), anyGenreIds = listOf(18)))))
        assertEquals(listOf(tvC.toString()), result.path("items").map { it.path("content_id").asText() })
    }

    @Test
    fun `release_date_ranges 밖의 작품은 제외한다`() {
        content(movieA, year = 2019)
        content(movieB, year = 2023)
        embedding(document(movieA), oneHot(0))
        embedding(document(movieB), oneHot(0))

        val result = search(oneHot(0), spec(releaseDateRanges = listOf(mapOf("from" to "2018-01-01", "to" to "2020-12-31"))))
        assertEquals(listOf(movieA.toString()), result.path("items").map { it.path("content_id").asText() })
    }

    @Test
    fun `OTT는 선택한 제공처 중 활성 상태로 거르고 전부 비활성이면 오류다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        ottProvider(netflix, "test_netflix", active = true)
        ottProvider(watcha, "test_watcha", active = false)
        ottAvailability(movieA, netflix)

        assertEquals(listOf(movieA.toString()), search(oneHot(0), spec(ottProviderIds = listOf(netflix))).path("items").map { it.path("content_id").asText() })
        assertEquals("NO_ACTIVE_SELECTED_PROVIDER", searchErrorDetail(oneHot(0), spec(ottProviderIds = listOf(watcha))), "비활성 OTT만 선택하면 거절해야 합니다")
    }

    @Test
    fun `candidate_limit은 상한을 넘지 않고 final_score 내림차순 content_id 오름차순이다`() {
        content(movieA, voteAverage = 9.0, voteCount = 5000)
        content(movieB, voteAverage = 1.0, voteCount = 1)
        embedding(document(movieA), oneHot(0))
        embedding(document(movieB), oneHot(0))

        val limited = search(oneHot(0), spec(candidateLimit = 1))
        assertEquals(1, limited.path("items").size())
        assertEquals(movieA.toString(), limited.path("items")[0].path("content_id").asText())
    }

    @Test
    fun `지원하지 않는 contract_version은 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), spec(contractVersion = "rag-search-v0")))
    }

    @Test
    fun `candidate_limit이 범위 밖이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), spec(candidateLimit = 0)))
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), spec(candidateLimit = 101)))
    }

    @Test
    fun `norm이 1이 아닌 질의 벡터는 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val notNormalized = "[" + (0 until 1024).joinToString(",") { "0.5" } + "]"
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(notNormalized, spec()))
    }

    /**
     * x가 real(float4)이라 x*x를 real로 계산하면 1e30처럼 큰 유한값에서 제곱이 float4 상한
     * (약 3.4e38)을 넘어 22003(value out of range: overflow)으로 새어 나갈 수 있었다. double
     * precision으로 올려 곱하도록 고쳤으니 22023+INVALID_SEARCH_INPUT으로 거절되는지 확인한다.
     */
    @Test
    fun `1e30처럼 큰 유한값 벡터는 22003이 아니라 22023+INVALID_SEARCH_INPUT으로 거절된다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val huge = "[" + (0 until 1024).joinToString(",") { "1e30" } + "]"
        assertInvalidSearchInput(huge, spec(), label = "벡터 원소 1e30")
    }

    @Test
    fun `embedding_profile이 계약과 다르면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("EMBEDDING_PROFILE_MISMATCH", searchErrorDetail(oneHot(0), spec(embeddingProfile = profile + ("model" to "other-model"))))
    }

    @Test
    fun `policy_version이 없으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("POLICY_VERSION_UNAVAILABLE", searchErrorDetail(oneHot(0), spec(policyVersion = "no-such-policy")))
    }

    /** 999999는 catalog.genres에도 없어 실제 preference_option_genres 매핑을 만들 수 없다 — rawGroup. */
    @Test
    fun `알 수 없는 genre_id는 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(rawGroup(listOf("movie"), anyGenreIds = listOf(999_999))))),
        )
    }

    /** vector(1024) 함수 인자의 길이수식자는 PostgreSQL이 강제하지 않아 catalog.vector_dims로 직접 센다. */
    @Test
    fun `질의 벡터 차원이 1024가 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val wrongDims = "[" + (0 until 512).joinToString(",") { "0" } + "]"
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(wrongDims, spec()))
    }

    @Test
    fun `candidate_limit이 숫자가 아니면 계약 밖 오류 대신 INVALID_SEARCH_INPUT으로 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val stringLimit = specWithRaw(spec(), "candidate_limit", "\"20\"")
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), stringLimit))
        val decimalLimit = specWithRaw(spec(), "candidate_limit", "3.5")
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), decimalLimit))
    }

    /** candidate_limit이 숫자 형식이어도 int4 범위를 넘으면 ::INTEGER가 22003으로 오버플로한다. */
    @Test
    fun `candidate_limit이 integer 범위를 넘으면 22003이 아니라 22023+INVALID_SEARCH_INPUT이다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val overflow = specWithRaw(spec(), "candidate_limit", "2147483648")
        assertInvalidSearchInput(oneHot(0), overflow, label = "candidate_limit=2147483648")
    }

    /** any_genre_ids/must_genre_ids도 같은 이유로 자릿수를 1~9로 제한한다(genre_id::INTEGER). */
    @Test
    fun `genre_id가 integer 범위를 넘으면 22003이 아니라 22023+INVALID_SEARCH_INPUT이다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val hugeGenreGroup = """[{"group_option_id":"${UUID.randomUUID()}","selected_option_ids":["${UUID.randomUUID()}"],""" +
            """"media_types":["movie"],"must_genre_ids":[],"any_genre_ids":[99999999999]}]"""
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "filter_groups", hugeGenreGroup), label = "any_genre_ids=99999999999")
    }

    /** 최상위 배열 필드에 배열이 아닌 값, 또는 묶음/기간 자리에 object가 아닌 값이 오면 거절한다. */
    @Test
    fun `배열이어야 할 자리에 배열이 아닌 값이 오면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "filter_groups", "{}"), label = "filter_groups가 object")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "release_date_ranges", "\"not-an-array\""), label = "release_date_ranges가 문자열")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "ott_provider_ids", "5"), label = "ott_provider_ids가 숫자")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "excluded_content_ids", "{}"), label = "excluded_content_ids가 object")
    }

    @Test
    fun `filter_groups나 release_date_ranges의 원소가 object가 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "filter_groups", "[5]"), label = "filter_groups 원소가 숫자")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "release_date_ranges", "[\"not-an-object\"]"), label = "release_date_ranges 원소가 문자열")
    }

    /** 형식(연-월-일)은 맞아도 실제로 없는 날짜는 ::DATE 캐스트가 22008로 실패한다 — 22023으로 다시 싼다. */
    @Test
    fun `release_date_ranges에 존재하지 않는 날짜가 있으면 22008이 아니라 22023+INVALID_SEARCH_INPUT이다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(
            oneHot(0),
            spec(releaseDateRanges = listOf(mapOf("from" to "2026-02-30", "to" to "2026-12-31"))),
            label = "존재하지 않는 날짜 2026-02-30",
        )
    }

    /** p_spec이 64KB를 넘으면 다른 어떤 파싱보다 먼저 거절한다. */
    @Test
    fun `p_spec이 64KB를 넘으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val oversizedMappingVersion = "x".repeat(70_000)
        assertInvalidSearchInput(oneHot(0), spec(mappingVersion = oversizedMappingVersion), label = "p_spec 70000바이트")
    }

    /** 02 정의서 3장: 분류를 선택한 그룹은 빈 any_genre_ids를 거절한다. 조용히 0건으로 빠지면 안 된다. */
    @Test
    fun `any_genre_ids가 비어 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val emptyAnyGroup = mapOf(
            "group_option_id" to UUID.randomUUID().toString(),
            "selected_option_ids" to listOf(UUID.randomUUID().toString()),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to emptyList<Int>(),
        )
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), spec(filterGroups = listOf(emptyAnyGroup))))
    }

    @Test
    fun `ott_provider_ids나 excluded_content_ids에 UUID가 아닌 값이 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), specWithRaw(spec(), "ott_provider_ids", "[\"not-a-uuid\"]")))
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), specWithRaw(spec(), "excluded_content_ids", "[\"not-a-uuid\"]")))
    }

    @Test
    fun `release_date_ranges 날짜 형식이 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals(
            "INVALID_SEARCH_INPUT",
            searchErrorDetail(oneHot(0), spec(releaseDateRanges = listOf(mapOf("from" to "2020/01/01", "to" to "2020-12-31")))),
        )
    }

    @Test
    fun `배열 길이가 상한을 넘으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val tooMany = (1..501).map { UUID.randomUUID() }
        assertEquals("INVALID_SEARCH_INPUT", searchErrorDetail(oneHot(0), spec(excludedContentIds = tooMany)))
    }

    @Test
    fun `비활성 정책은 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        db.update("insert into rag.rerank_policies (policy_version, semantic_weight, quality_weight, vote_count_cap, is_active) values ('inactive-policy', 0.5, 0.5, 100, false)")
        assertEquals("POLICY_VERSION_UNAVAILABLE", searchErrorDetail(oneHot(0), spec(policyVersion = "inactive-policy")))
    }

    /**
     * V20: V19가 정책 표에 v2의 정책(rag-rerank-v2)을 넣었다. v1 함수가 그 정책을 받으면 vote_count_cap이
     * 비어 있어 final_score가 null인 OK 응답이 나갔다(PR #49 리뷰에서 재현). v1의 식을 쓰는 정책만 받는다.
     */
    @Test
    fun `v2의 정책 이름은 v1 함수에서 거절하고 v1의 정책은 숫자 점수를 돌려준다`() {
        content(movieA, voteAverage = 8.0, voteCount = 5000)
        embedding(document(movieA), oneHot(0))

        assertEquals(1, db.queryForObject("select count(*) from rag.rerank_policies where policy_version = 'rag-rerank-v2' and is_active", Int::class.java))
        assertEquals("POLICY_VERSION_UNAVAILABLE", searchErrorDetail(oneHot(0), spec(policyVersion = "rag-rerank-v2")))

        val item = search(oneHot(0), spec()).path("items")[0]
        assertTrue(item.path("final_score").isNumber, "v1 정책의 final_score는 숫자여야 합니다")
        assertEquals(0.85 * 1.0 + 0.15 * (8.0 / 10) * (5000.0 / 10000), item.path("final_score").asDouble(), 1e-9)
    }

    /** 준우 재현: unknown-version. 02 정의서 3장 41행 "실제 적용된 seed/정의 버전과 일치". */
    @Test
    fun `mapping_version이 없거나 비활성이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(mappingVersion = "unknown-version")))

        db.update("insert into catalog.mapping_versions (mapping_version, is_active) values ('inactive-map', false)")
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(mappingVersion = "inactive-map")))
    }

    @Test
    fun `v1 snapshot rejects changed media and required genres`() {
        content(movieA)
        genres(movieA, 18)
        embedding(document(movieA), oneHot(0))
        val groupId = "00000000-0000-7000-8000-000000000101"
        val selectedId = "00000000-0000-7000-8000-000000000111"
        val base = mapOf<String, Any?>(
            "group_option_id" to groupId,
            "selected_option_ids" to listOf(selectedId),
            "media_types" to listOf("movie", "tv"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )
        assertEquals(
            listOf(movieA.toString()),
            search(oneHot(0), spec(filterGroups = listOf(base))).path("items").map { it.path("content_id").asText() },
        )
        assertEquals(
            "MAPPING_VERSION_MISMATCH",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(base + ("media_types" to listOf("movie"))))),
        )
        assertEquals(
            "MAPPING_VERSION_MISMATCH",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(base + ("must_genre_ids" to listOf(53))))),
        )
        assertEquals(
            "MAPPING_VERSION_MISMATCH",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(base + ("any_genre_ids" to listOf(53))))),
        )
    }

    @Test
    fun `two supported mapping versions search independently and current rolls back`() {
        content(movieA, mediaType = "movie")
        content(tvC, mediaType = "tv")
        genres(movieA, 18)
        genres(tvC, 18)
        embedding(document(movieA), oneHot(0))
        embedding(document(tvC), oneHot(0))

        // genre-map-v2는 V22의 seed라서, 전환과 복귀는 이 테스트만 쓰는 매핑 버전으로 확인한다.
        val groupId = "00000000-0000-7000-8000-000000000101"
        val selectedId = "00000000-0000-7000-8000-000000000111"
        db.update("insert into catalog.mapping_versions (mapping_version, is_active) values ('genre-map-test', false)")
        db.update(
            "insert into catalog.mapping_group_rules (mapping_version, group_option_id, media_types) " +
                "values ('genre-map-test', ?::uuid, ARRAY['movie'])",
            groupId,
        )
        db.update(
            "insert into catalog.mapping_genre_rules (mapping_version, selected_option_id, group_option_id, any_genre_ids) " +
                "values ('genre-map-test', ?::uuid, ?::uuid, ARRAY[18])",
            selectedId, groupId,
        )
        db.update("update catalog.mapping_versions set is_active = true where mapping_version = 'genre-map-test'")

        fun filter(media: List<String>) = mapOf<String, Any?>(
            "group_option_id" to groupId,
            "selected_option_ids" to listOf(selectedId),
            "media_types" to media,
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )
        val v1 = search(oneHot(0), spec(filterGroups = listOf(filter(listOf("movie", "tv")))))
        val v2 = search(oneHot(0), spec(mappingVersion = "genre-map-test", filterGroups = listOf(filter(listOf("movie")))))
        assertEquals(setOf(movieA.toString(), tvC.toString()), v1.path("items").map { it.path("content_id").asText() }.toSet())
        assertEquals(listOf(movieA.toString()), v2.path("items").map { it.path("content_id").asText() })
        assertEquals("genre-map-test", v2.path("metadata").path("mapping_version").asText())

        db.execute("select catalog.set_current_mapping_version('genre-map-test')")
        assertEquals("genre-map-test", db.queryForObject("select mapping_version from catalog.mapping_versions where is_current", String::class.java))
        val oldVersionAfterSwitch = search(oneHot(0), spec(filterGroups = listOf(filter(listOf("movie", "tv")))))
        assertEquals(setOf(movieA.toString(), tvC.toString()), oldVersionAfterSwitch.path("items").map { it.path("content_id").asText() }.toSet())
        assertEquals("genre-map-v1", oldVersionAfterSwitch.path("metadata").path("mapping_version").asText())
        db.execute("select catalog.set_current_mapping_version('genre-map-v1')")
        assertEquals("genre-map-v1", db.queryForObject("select mapping_version from catalog.mapping_versions where is_current", String::class.java))
        db.update("update catalog.mapping_versions set is_active = false where mapping_version = 'genre-map-test'")
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(mappingVersion = "genre-map-test")))
    }

    @Test
    fun `유형 조건을 쓰는 매핑 버전은 v1 함수에서 거절하고 genre-map-v1은 그대로 받는다`() {
        // V24: genre-map-v2의 그룹 규칙에는 content_types가 있다. v1 함수는 유형을 거르지 못하므로 받지 않는다.
        content(movieA, mediaType = "movie")
        genres(movieA, 18)
        embedding(document(movieA), oneHot(0))
        val filter = mapOf<String, Any?>(
            "group_option_id" to "00000000-0000-7000-8000-000000000101",
            "selected_option_ids" to listOf("00000000-0000-7000-8000-000000000111"),
            "media_types" to listOf("movie", "tv"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )

        // 그룹에 content_types가 없으면 V20까지는 유형을 거르지 않은 결과를 OK로 돌려줬다.
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(mappingVersion = "genre-map-v2", filterGroups = listOf(filter))))
        // 그룹에 content_types가 있으면 V20까지는 모르는 키라서 INVALID_SEARCH_INPUT이었다.
        assertEquals(
            "MAPPING_VERSION_MISMATCH",
            searchErrorDetail(oneHot(0), spec(mappingVersion = "genre-map-v2", filterGroups = listOf(filter + ("content_types" to listOf("MOVIE"))))),
        )
        // 그룹이 없는 요청도 같은 매핑 버전이면 거절한다.
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(mappingVersion = "genre-map-v2")))

        // genre-map-v1 요청은 그대로다. v1 함수는 content_types 키를 모른다.
        val v1 = search(oneHot(0), spec(filterGroups = listOf(filter)))
        assertEquals(listOf(movieA.toString()), v1.path("items").map { it.path("content_id").asText() })
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(filter + ("content_types" to listOf("MOVIE")))), label = "v1 매핑에 content_types")
    }

    @Test
    fun `current version and supported snapshot are required`() {
        assertTrue(runCatching {
            db.update("insert into catalog.mapping_versions (mapping_version, is_active) values ('missing-snapshot', true)")
        }.isFailure)
        assertTrue(runCatching {
            db.update("update catalog.mapping_versions set is_current = false")
        }.isFailure)
        assertEquals("genre-map-v1", db.queryForObject("select mapping_version from catalog.mapping_versions where is_current", String::class.java))
        assertTrue(runCatching {
            db.update("update catalog.mapping_versions set is_active = false where mapping_version = 'genre-map-v1'")
        }.isFailure)
        assertTrue(runCatching {
            db.execute("select catalog.set_current_mapping_version('unknown-version')")
        }.isFailure)
        assertEquals("genre-map-v1", db.queryForObject("select mapping_version from catalog.mapping_versions where is_current", String::class.java))
    }

    /** 준우 재현: not-a-uuid. */
    @Test
    fun `group_option_id나 selected_option_ids가 UUID 형식이 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base + ("group_option_id" to "not-a-uuid"))), label = "group_option_id=not-a-uuid")
        assertInvalidSearchInput(
            oneHot(0),
            spec(filterGroups = listOf(base + ("selected_option_ids" to listOf("not-a-uuid")))),
            label = "selected_option_ids=[not-a-uuid]",
        )
    }

    /** 준우 재현: ["unsupported"]. */
    @Test
    fun `media_types에 movie tv 외의 값이 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base + ("media_types" to listOf("unsupported")))), label = "media_types=[unsupported]")
    }

    /** 준우 재현: 2026-12-31~2026-01-01(from > to). */
    @Test
    fun `release_date_ranges의 from이 to보다 뒤면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(
            oneHot(0),
            spec(releaseDateRanges = listOf(mapOf("from" to "2026-12-31", "to" to "2026-01-01"))),
            label = "from(2026-12-31) > to(2026-01-01)",
        )
    }

    @Test
    fun `group_option_id가 없거나 비활성이거나 CONTENT_TYPE이 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))

        fun groupWith(groupId: UUID, selectedId: UUID) = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )

        val activeContentType = contentTypeOption()
        val selectedUnderActive = genreOption(activeContentType, listOf(18))

        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(UUID.randomUUID(), selectedUnderActive)))),
            "존재하지 않는 group_option_id",
        )

        val inactiveContentType = contentTypeOption(active = false)
        val selectedUnderInactive = genreOption(inactiveContentType, listOf(18))
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(inactiveContentType, selectedUnderInactive)))),
            "비활성 group_option_id",
        )

        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(selectedUnderActive, selectedUnderActive)))),
            "group_option_id가 GENRE kind",
        )
    }

    /**
     * catalog.preference_options는 is_active(V1)와 is_available(V3, 화면 "준비 중")이 다른 열이다.
     * V4 seed의 애니메이션(…0102)은 is_active=true인데 is_available=false다. is_active만 보면
     * "준비 중" 분류가 통과된다 — 둘 다 봐야 한다. 가족(…0116)은 V13 seed로 10751에 매핑돼 있어
     * any_genre_ids를 맞춰 주면 장르집합 불일치가 아니라 이 is_available 검사에서만 걸린다.
     */
    @Test
    fun `is_active가 true여도 is_available이 false인 분류는 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val animationGroup = mapOf(
            "group_option_id" to "00000000-0000-7000-8000-000000000102", // ANIMATION: is_active=true, is_available=false
            "selected_option_ids" to listOf("00000000-0000-7000-8000-000000000116"), // 가족
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(10751), // V13 seed의 실제 매핑과 일치(장르집합 불일치가 아님을 보장)
        )
        assertEquals("UNKNOWN_OR_INACTIVE_OPTION", searchErrorDetail(oneHot(0), spec(filterGroups = listOf(animationGroup))))
    }

    @Test
    fun `selected_option_ids가 없거나 비활성이거나 GENRE가 아니거나 parent가 다르면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val groupId = contentTypeOption()
        val otherGroupId = contentTypeOption()

        fun groupWith(selectedId: UUID) = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )

        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(UUID.randomUUID())))),
            "존재하지 않는 selected_option_id",
        )

        val inactiveSelected = genreOption(groupId, listOf(18), active = false)
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(inactiveSelected)))),
            "비활성 selected_option_id",
        )

        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(groupId)))),
            "selected_option_id가 CONTENT_TYPE kind",
        )

        val selectedUnderOtherGroup = genreOption(otherGroupId, listOf(18))
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            searchErrorDetail(oneHot(0), spec(filterGroups = listOf(groupWith(selectedUnderOtherGroup)))),
            "parent_option_id가 다른 group",
        )
    }

    /** recommend 매핑 파일이 DB 기준값(preference_option_genres)과 어긋난 경우. */
    @Test
    fun `any_genre_ids가 selected_option_ids의 실제 장르 매핑과 다르면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val groupId = contentTypeOption()
        val selectedId = genreOption(groupId, listOf(18, 53)) // 실제 매핑: {18,53}
        val mismatched = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18), // 실제({18,53})와 다르다
        )
        assertEquals("MAPPING_VERSION_MISMATCH", searchErrorDetail(oneHot(0), spec(filterGroups = listOf(mismatched))))
    }

    /**
     * Codex 재검토(2026-11-10, 2차): ->>'key'/jsonb_array_elements_text는 키 누락이나 JSON null을
     * SQL NULL로 바꾼다. bare 정규식/NOT IN이 그 NULL과 비교되면 결과가 NULL이라 "거절"이 아니라
     * 조용히 통과했다 — 각 자리에서 null이 실제로 거절되는지 확인한다.
     */
    @Test
    fun `group_option_id가 null이거나 누락이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base + ("group_option_id" to null))), label = "group_option_id=null")
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base - "group_option_id")), label = "group_option_id 누락")
    }

    @Test
    fun `selected_option_ids 원소가 null이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(
            oneHot(0),
            spec(filterGroups = listOf(base + ("selected_option_ids" to listOf<String?>(null)))),
            label = "selected_option_ids=[null]",
        )
    }

    @Test
    fun `media_types 원소가 null이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base + ("media_types" to listOf<String?>(null)))), label = "media_types=[null]")
    }

    @Test
    fun `ott_provider_ids나 excluded_content_ids 원소가 null이면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "ott_provider_ids", "[null]"), label = "ott_provider_ids=[null]")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "excluded_content_ids", "[null]"), label = "excluded_content_ids=[null]")
    }

    /**
     * ureka-docs 검색함수_계약/request.schema.json과 V14를 대조해 추가로 찾은 문제. region/
     * offer_type은 지금까지 검사 없이 OTT 조건에 바로 쓰여서 틀려도 조용히 0건이 됐다.
     */
    @Test
    fun `region이 없거나 null이거나 KR이 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithout(spec(), "region"), label = "region 누락")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "region", "null"), label = "region=null")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "region", "\"US\""), label = "region=US")
    }

    @Test
    fun `offer_type이 flatrate가 아니면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "offer_type", "\"premium\""), label = "offer_type=premium")
    }

    /** 스키마 required: filter_groups/ott_provider_ids/excluded_content_ids(최상위). 빈 배열은 허용. */
    @Test
    fun `최상위 필수 필드가 키 자체로 없으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithout(spec(), "filter_groups"), label = "filter_groups 누락")
        assertInvalidSearchInput(oneHot(0), specWithout(spec(), "ott_provider_ids"), label = "ott_provider_ids 누락")
        assertInvalidSearchInput(oneHot(0), specWithout(spec(), "excluded_content_ids"), label = "excluded_content_ids 누락")
    }

    /** 스키마 required: filter_groups 원소의 must_genre_ids. 빈 배열은 허용(이미 다른 테스트로 확인됨). */
    @Test
    fun `filter_groups 원소에 must_genre_ids 키가 없으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val base = group(listOf("movie"), anyGenreIds = listOf(18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(base - "must_genre_ids")), label = "must_genre_ids 키 누락")
    }

    /** 지금까지는 선택지 대조 단계에서 UNKNOWN_OR_INACTIVE_OPTION으로 나갔다 — 형식 오류로 먼저 거절한다. */
    @Test
    fun `selected_option_ids가 빈 배열이면 형식 오류로 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val groupId = contentTypeOption()
        val emptySelected = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to emptyList<String>(),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(emptySelected)), label = "selected_option_ids=[]")
    }

    /** mapping_version/policy_version이 문자열이 아니면 MISMATCH/UNAVAILABLE이 아니라 형식 오류다. */
    @Test
    fun `mapping_version이나 policy_version이 문자열이 아니면 형식 오류로 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "mapping_version", "123"), label = "mapping_version=123")
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "policy_version", "123"), label = "policy_version=123")
    }

    /** 스키마 uniqueItems: selected_option_ids, media_types. */
    @Test
    fun `selected_option_ids나 media_types에 중복 원소가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val groupId = contentTypeOption()
        val selectedId = genreOption(groupId, listOf(18))

        val dupSelected = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to listOf(selectedId.toString(), selectedId.toString()),
            "media_types" to listOf("movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(dupSelected)), label = "selected_option_ids 중복")

        val dupMediaTypes = mapOf(
            "group_option_id" to groupId.toString(),
            "selected_option_ids" to listOf(selectedId.toString()),
            "media_types" to listOf("movie", "movie"),
            "must_genre_ids" to emptyList<Int>(),
            "any_genre_ids" to listOf(18),
        )
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(dupMediaTypes)), label = "media_types 중복")
    }

    /** 스키마 uniqueItems: must_genre_ids, any_genre_ids도 selected_option_ids/media_types와 같다. */
    @Test
    fun `must_genre_ids나 any_genre_ids에 중복 원소가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val dupAny = rawGroup(listOf("movie"), anyGenreIds = listOf(18, 18))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(dupAny)), label = "any_genre_ids=[18,18]")

        val dupMust = rawGroup(listOf("movie"), anyGenreIds = listOf(18), mustGenreIds = listOf(53, 53))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(dupMust)), label = "must_genre_ids 중복")
    }

    /**
     * 스키마 uniqueItems: ott_provider_ids, excluded_content_ids. UUID는 lower()로 정규화해
     * 대소문자만 다른 같은 UUID도 같은 원소로 본다(selected_option_ids와 같은 기준).
     */
    @Test
    fun `ott_provider_ids나 excluded_content_ids에 중복 원소가 있으면 거절한다(대소문자만 다른 UUID 포함)`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val id = UUID.randomUUID()
        assertInvalidSearchInput(oneHot(0), specWithRaw(spec(), "ott_provider_ids", "[\"$id\", \"$id\"]"), label = "ott_provider_ids 완전 중복")

        val mixedCase = id.toString().uppercase()
        assertInvalidSearchInput(
            oneHot(0),
            specWithRaw(spec(), "excluded_content_ids", "[\"$id\", \"$mixedCase\"]"),
            label = "excluded_content_ids 대소문자만 다른 중복",
        )
    }

    /** 스키마 additionalProperties: false — p_spec, embedding_profile, filter_groups[], release_date_ranges[] 네 스코프. */
    @Test
    fun `p_spec에 스키마 밖의 키가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val node = mapper.readTree(spec()) as com.fasterxml.jackson.databind.node.ObjectNode
        node.put("unexpected_key", "value")
        assertInvalidSearchInput(oneHot(0), mapper.writeValueAsString(node), label = "p_spec.unexpected_key")
    }

    @Test
    fun `embedding_profile에 스키마 밖의 키가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val extraProfile = profile + ("unexpected_key" to "value")
        assertInvalidSearchInput(oneHot(0), spec(embeddingProfile = extraProfile), label = "embedding_profile.unexpected_key")
    }

    @Test
    fun `filter_groups 원소에 스키마 밖의 키가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val extraGroup = rawGroup(listOf("movie"), anyGenreIds = listOf(18)) + ("unexpected_key" to "value")
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(extraGroup)), label = "filter_groups 원소.unexpected_key")
    }

    @Test
    fun `release_date_ranges 원소에 스키마 밖의 키가 있으면 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val extraEra = mapOf("from" to "2020-01-01", "to" to "2020-12-31", "unexpected_key" to "value")
        assertInvalidSearchInput(oneHot(0), spec(releaseDateRanges = listOf(extraEra)), label = "release_date_ranges 원소.unexpected_key")
    }

    /** 스키마 minimum: 1. genre_id 0은 자릿수 정규식을 통과시켜 UNKNOWN_OR_INACTIVE_OPTION으로 잘못 분류되면 안 된다. */
    @Test
    fun `genre_id가 0이면 형식 오류로 거절한다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        assertInvalidSearchInput(oneHot(0), spec(filterGroups = listOf(rawGroup(listOf("movie"), anyGenreIds = listOf(0)))), label = "any_genre_ids=[0]")
    }

    /** 0건과 오류 구분: 선택지 대조를 통과한 정상 입력도 후보가 없으면 OK다. */
    @Test
    fun `선택지 검증을 통과한 정상 입력도 후보가 없으면 OK와 0건을 돌려준다`() {
        content(movieA, mediaType = "movie")
        embedding(document(movieA), oneHot(0))
        val tvOnlyGroup = group(listOf("tv"), anyGenreIds = listOf(18)) // movieA는 movie라 안 걸린다
        val result = search(oneHot(0), spec(filterGroups = listOf(tvOnlyGroup)))
        assertEquals("OK", result.path("status").asText())
        assertEquals(0, result.path("items").size())
        assertEquals(0, result.path("metadata").path("result_count").asInt())
    }

    @Test
    fun `recommend 검색 역할은 함수만 실행하고 원본 표는 직접 접근할 수 없다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val role = caller()

        assertEquals("OK", search(oneHot(0), spec(), role).path("status").asText(), "역할이 함수조차 실행하지 못합니다")

        val denied = listOf(
            "select count(*) from catalog.contents",
            "select count(*) from catalog.content_genres",
            "select count(*) from catalog.ott_providers",
            "select count(*) from catalog.content_ott_availability",
            "select count(*) from rag.content_search_documents",
            "select count(*) from rag.content_embeddings",
            "select count(*) from rag.rerank_policies",
            "select count(*) from catalog.mapping_versions",
            "select count(*) from catalog.preference_options",
            "select count(*) from catalog.preference_option_genres",
            "select count(*) from ingest.ingestion_runs",
            "select rag.activate_embedding(1)",
            "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash) " +
                "values ('$movieA', 99, 'x', repeat('a', 64), repeat('b', 64))",
        )
        for (sql in denied) assertDenied(sql) { role.execute(sql) }
    }

    @Test
    fun `함수 소유자 역할도 표에 쓰기는 할 수 없고 ingest에 접근할 수 없다`() {
        content(movieA)
        val role = owner()
        val denied = listOf(
            "update catalog.contents set is_searchable = false where content_id = '$movieA'",
            "delete from catalog.content_genres",
            "update catalog.ott_providers set is_active = false",
            "update rag.rerank_policies set is_active = false",
            "update catalog.mapping_versions set is_active = false",
            "update catalog.preference_options set is_active = false",
            "delete from catalog.preference_option_genres",
            "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash) values (1, 'x', 1, repeat('a', 64))",
            "select count(*) from ingest.ingestion_runs",
        )
        for (sql in denied) assertDenied(sql) { role.execute(sql) }
    }

    @Test
    fun `무권한 LOGIN 역할은 표·함수에 접근할 수 없고 definer·caller로 SET ROLE할 수 없다`() {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val role = unprivileged()

        assertDenied("select count(*) from catalog.contents") { role.execute("select count(*) from catalog.contents") }
        // catalog/rag에 USAGE가 없어 ::vector 캐스트와 함수 이름 자체가 안 보인다(42704).
        assertDenied("search_contents_v1 실행", setOf("42501", "42704")) { search(oneHot(0), spec(), role) }
        assertDenied("set role definer") { role.execute("set role \"$definerRole\"") }
        assertDenied("set role caller") { role.execute("set role \"$callerRole\"") }
    }

    @Test
    fun `검색 함수는 PUBLIC이 실행할 수 없고 소유자는 로그인할 수 없는 전용 역할이다`() {
        val publicGrants = db.queryForObject(
            "select count(*) from pg_proc p cross join lateral aclexplode(p.proacl) a where p.proname = 'search_contents_v1' and a.grantee = 0",
            Int::class.java,
        )
        assertEquals(0, publicGrants)

        val owner = db.queryForObject(
            "select r.rolname from pg_proc p join pg_namespace n on n.oid = p.pronamespace join pg_roles r on r.oid = p.proowner " +
                "where n.nspname = 'rag' and p.proname = 'search_contents_v1'",
            String::class.java,
        )
        assertEquals(definerRole, owner)
        assertFalse(db.queryForObject("select rolcanlogin from pg_roles where rolname = ?", Boolean::class.java, definerRole)!!)
        assertFalse(db.queryForObject("select rolcanlogin from pg_roles where rolname = ?", Boolean::class.java, callerRole)!!)
    }

    /**
     * 표 기반 회귀 테스트: request.schema.json의 각 필드마다 누락·null·잘못된 타입·중복(배열)·
     * 미등록 키(객체)를 정상 spec 하나를 기준으로 한 번씩 바꿔서 SQLSTATE 22023과 domain_code를
     * 확인한다. 전부 INVALID_SEARCH_INPUT이 기대값이다(embedding_profile도 object 형식 확인이
     * 값 대조보다 먼저라 누락/null/타입 오류가 EMBEDDING_PROFILE_MISMATCH가 아니라 형식 오류로
     * 분류된다). release_date_ranges(최상위)는 스키마상 선택 필드라 "누락" 케이스는 없다.
     * 기존 개별 테스트와 겹치는 부분이 있어도 이 표가 스키마 제약 전체의 단일 기준이 되도록 그대로 둔다.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("schemaFieldMutations")
    fun `request schema json 필드별 누락 null 타입오류 중복 미등록 키는 기대하는 domain_code로 거절된다`(
        label: String,
        expectedDomainCode: String,
        mutate: (ObjectNode) -> Unit,
    ) {
        content(movieA)
        embedding(document(movieA), oneHot(0))
        val providerId = UUID.randomUUID()
        ottProvider(providerId, "ott_${providerId.toString().replace("-", "")}")
        val baselineGroup = group(listOf("movie"), anyGenreIds = listOf(18), mustGenreIds = listOf(53))
        val baseline = spec(
            filterGroups = listOf(baselineGroup),
            ottProviderIds = listOf(providerId),
            excludedContentIds = listOf(movieB),
            releaseDateRanges = listOf(mapOf("from" to "2020-01-01", "to" to "2020-12-31")),
        )
        val root = mapper.readTree(baseline) as ObjectNode
        mutate(root)
        val specJson = mapper.writeValueAsString(root)
        val result = runCatching { search(oneHot(0), specJson) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertEquals("22023", psql?.sqlState, "SQLSTATE가 22023이 아닙니다: $label (${result.exceptionOrNull()})")
        assertEquals(expectedDomainCode, domainCode(psql?.serverErrorMessage?.detail), "DETAIL.domain_code가 다릅니다: $label")
    }

    companion object {
        private val mutationMapper = ObjectMapper()
        private fun j(json: String) = mutationMapper.readTree(json)

        /** 기대 domain_code는 기본 INVALID_SEARCH_INPUT, 다른 값이 맞으면 code로 넘긴다. */
        private fun case(label: String, code: String = "INVALID_SEARCH_INPUT", mutate: (ObjectNode) -> Unit) =
            Arguments.of(label, code, mutate)

        @JvmStatic
        fun schemaFieldMutations(): Stream<Arguments> = listOf(
            // contract_version
            case("contract_version 누락") { it.remove("contract_version") },
            case("contract_version=null") { it.putNull("contract_version") },
            case("contract_version 타입 오류(숫자)") { it.replace("contract_version", j("123")) },
            // mapping_version
            case("mapping_version 누락") { it.remove("mapping_version") },
            case("mapping_version=null") { it.putNull("mapping_version") },
            case("mapping_version 타입 오류(숫자)") { it.replace("mapping_version", j("123")) },
            // policy_version
            case("policy_version 누락") { it.remove("policy_version") },
            case("policy_version=null") { it.putNull("policy_version") },
            case("policy_version 타입 오류(숫자)") { it.replace("policy_version", j("123")) },
            // embedding_profile: object 형식 확인이 값 대조(EMBEDDING_PROFILE_MISMATCH)보다
            // 먼저라 누락/null/타입 오류/미등록 키 모두 INVALID_SEARCH_INPUT이다.
            case("embedding_profile 누락") { it.remove("embedding_profile") },
            case("embedding_profile=null") { it.putNull("embedding_profile") },
            case("embedding_profile 타입 오류(배열)") { it.replace("embedding_profile", j("[]")) },
            case("embedding_profile 미등록 키") { (it.get("embedding_profile") as ObjectNode).put("unexpected_key", "value") },
            // filter_groups(최상위)
            case("filter_groups 누락") { it.remove("filter_groups") },
            case("filter_groups=null") { it.putNull("filter_groups") },
            case("filter_groups 타입 오류(object)") { it.replace("filter_groups", j("{}")) },
            // ott_provider_ids
            case("ott_provider_ids 누락") { it.remove("ott_provider_ids") },
            case("ott_provider_ids=null") { it.putNull("ott_provider_ids") },
            case("ott_provider_ids 타입 오류(숫자)") { it.replace("ott_provider_ids", j("5")) },
            case("ott_provider_ids 중복") {
                val arr = it.get("ott_provider_ids") as ArrayNode
                arr.add(arr.get(0))
            },
            // excluded_content_ids
            case("excluded_content_ids 누락") { it.remove("excluded_content_ids") },
            case("excluded_content_ids=null") { it.putNull("excluded_content_ids") },
            case("excluded_content_ids 타입 오류(object)") { it.replace("excluded_content_ids", j("{}")) },
            case("excluded_content_ids 중복") {
                val arr = it.get("excluded_content_ids") as ArrayNode
                arr.add(arr.get(0))
            },
            // region
            case("region 누락") { it.remove("region") },
            case("region=null") { it.putNull("region") },
            case("region 값 오류") { it.put("region", "US") },
            // offer_type
            case("offer_type 누락") { it.remove("offer_type") },
            case("offer_type=null") { it.putNull("offer_type") },
            case("offer_type 값 오류") { it.put("offer_type", "buy") },
            // candidate_limit
            case("candidate_limit 누락") { it.remove("candidate_limit") },
            case("candidate_limit=null") { it.putNull("candidate_limit") },
            case("candidate_limit 타입 오류(문자열)") { it.put("candidate_limit", "20") },
            // release_date_ranges(최상위, 선택 필드라 누락 케이스는 없음)
            case("release_date_ranges=null") { it.putNull("release_date_ranges") },
            case("release_date_ranges 타입 오류(문자열)") { it.replace("release_date_ranges", j("\"not-an-array\"")) },
            // p_spec 자체
            case("p_spec 미등록 키") { it.put("unexpected_key", "value") },
            // filter_groups[0].group_option_id
            case("group_option_id 누락") { (it.get("filter_groups")[0] as ObjectNode).remove("group_option_id") },
            case("group_option_id=null") { (it.get("filter_groups")[0] as ObjectNode).putNull("group_option_id") },
            case("group_option_id 타입 오류(숫자)") { (it.get("filter_groups")[0] as ObjectNode).replace("group_option_id", j("123")) },
            // filter_groups[0].selected_option_ids
            case("selected_option_ids 누락") { (it.get("filter_groups")[0] as ObjectNode).remove("selected_option_ids") },
            case("selected_option_ids=null") { (it.get("filter_groups")[0] as ObjectNode).putNull("selected_option_ids") },
            case("selected_option_ids 타입 오류(문자열)") {
                (it.get("filter_groups")[0] as ObjectNode).replace("selected_option_ids", j("\"not-an-array\""))
            },
            case("selected_option_ids 중복") {
                val arr = (it.get("filter_groups")[0] as ObjectNode).get("selected_option_ids") as ArrayNode
                arr.add(arr.get(0))
            },
            // filter_groups[0].media_types
            case("media_types 누락") { (it.get("filter_groups")[0] as ObjectNode).remove("media_types") },
            case("media_types=null") { (it.get("filter_groups")[0] as ObjectNode).putNull("media_types") },
            case("media_types 타입 오류(object)") { (it.get("filter_groups")[0] as ObjectNode).replace("media_types", j("{}")) },
            case("media_types 중복") {
                val arr = (it.get("filter_groups")[0] as ObjectNode).get("media_types") as ArrayNode
                arr.add(arr.get(0))
            },
            // filter_groups[0].must_genre_ids
            case("must_genre_ids 누락") { (it.get("filter_groups")[0] as ObjectNode).remove("must_genre_ids") },
            case("must_genre_ids=null") { (it.get("filter_groups")[0] as ObjectNode).putNull("must_genre_ids") },
            case("must_genre_ids 타입 오류(문자열)") {
                (it.get("filter_groups")[0] as ObjectNode).replace("must_genre_ids", j("\"not-an-array\""))
            },
            case("must_genre_ids 중복") {
                val arr = (it.get("filter_groups")[0] as ObjectNode).get("must_genre_ids") as ArrayNode
                arr.add(arr.get(0))
            },
            // filter_groups[0].any_genre_ids
            case("any_genre_ids 누락") { (it.get("filter_groups")[0] as ObjectNode).remove("any_genre_ids") },
            case("any_genre_ids=null") { (it.get("filter_groups")[0] as ObjectNode).putNull("any_genre_ids") },
            case("any_genre_ids 타입 오류(문자열)") {
                (it.get("filter_groups")[0] as ObjectNode).replace("any_genre_ids", j("\"not-an-array\""))
            },
            case("any_genre_ids 중복") {
                val arr = (it.get("filter_groups")[0] as ObjectNode).get("any_genre_ids") as ArrayNode
                arr.add(arr.get(0))
            },
            // filter_groups[0] 자체(미등록 키)
            case("filter_groups 원소 미등록 키") { (it.get("filter_groups")[0] as ObjectNode).put("unexpected_key", "value") },
            // release_date_ranges[0].from
            case("release_date_ranges.from 누락") { (it.get("release_date_ranges")[0] as ObjectNode).remove("from") },
            case("release_date_ranges.from=null") { (it.get("release_date_ranges")[0] as ObjectNode).putNull("from") },
            case("release_date_ranges.from 타입 오류(숫자)") { (it.get("release_date_ranges")[0] as ObjectNode).replace("from", j("20200101")) },
            // release_date_ranges[0].to
            case("release_date_ranges.to 누락") { (it.get("release_date_ranges")[0] as ObjectNode).remove("to") },
            case("release_date_ranges.to=null") { (it.get("release_date_ranges")[0] as ObjectNode).putNull("to") },
            case("release_date_ranges.to 타입 오류(숫자)") { (it.get("release_date_ranges")[0] as ObjectNode).replace("to", j("20201231")) },
            // release_date_ranges[0] 자체(미등록 키)
            case("release_date_ranges 원소 미등록 키") { (it.get("release_date_ranges")[0] as ObjectNode).put("unexpected_key", "value") },
        ).stream()
    }
}

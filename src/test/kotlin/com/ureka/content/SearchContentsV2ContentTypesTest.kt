package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.util.PSQLException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * V22~V24: 매핑 버전 genre-map-v2 (ureka-docs 이슈 #126·#127).
 * 계약은 ureka-docs db/erd-v1.1/04_매핑버전_V16_계약.md의 "genre-map-v2" 절과
 * 17_검색함수_v2_인터페이스_정의서.md 3.1절(TV 종류의 판정), 3.4절(content_types)이다.
 *
 * 전용 DB를 한 번 만들어 전체 Flyway를 돌리고, 테스트마다 작품 데이터만 비운다(SearchContentsV2Test와 같은 방식).
 * 선택지와 매핑 규칙은 마이그레이션이 넣은 값을 그대로 쓴다. 꺼져 있는 선택지를 켜야 하는 테스트는 끝에서 다시 끈다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchContentsV2ContentTypesTest {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")

    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_search_contents_v2_types_test"
    private val db = JdbcTemplate(DriverManagerDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", ""))
    private val mapper = ObjectMapper()
    private var externalId = 1000L

    private val movieGroup = "00000000-0000-7000-8000-000000000101"
    private val animationGroup = "00000000-0000-7000-8000-000000000102"
    private val varietyGroup = "00000000-0000-7000-8000-000000000103"
    private val movieDrama = "00000000-0000-7000-8000-000000000111"
    private val movieComedy = "00000000-0000-7000-8000-000000000401"
    private val animationFamily = "00000000-0000-7000-8000-000000000116"
    private val varietyReality = "00000000-0000-7000-8000-000000000425"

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
        db.execute("truncate catalog.contents cascade")
    }

    private val query = (0 until 1024).joinToString(",", "[", "]") { if (it == 0) "1" else "0" }

    /** 작품 한 편과 검색 문서·활성 벡터·외부 ID를 만든다. */
    private fun content(mediaType: String, contentType: String, genres: List<Int>, tvType: String? = "Scripted", voteCount: Int = 100): UUID {
        val id = UUID.randomUUID()
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
                "media_type, fetched_at_utc, is_searchable, search_excluded_at, vote_average, vote_count, original_language, is_adult) " +
                "values (?, ?, ?, 'original', 'overview', 2020, date '2020-06-15', ?, now(), true, null, 5, ?, 'en', false)",
            id, contentType, "title-$id", mediaType, voteCount,
        )
        if (mediaType == "movie") {
            db.update("insert into catalog.movie_details (content_id, runtime_minutes, certification_kr_normalized) values (?, 100, '12')", id)
        } else {
            db.update(
                "insert into catalog.tv_series_details (content_id, tv_type, number_of_seasons, number_of_episodes, certification_normalized) values (?, ?, 1, 10, '12')",
                id, tvType,
            )
        }
        genres.forEach { db.update("insert into catalog.content_genres values (?, ?)", id, it) }
        db.update("insert into catalog.content_external_ids values (?, 'tmdb', ?, ?)", id, mediaType, externalId++)
        val documentId = db.queryForObject(
            "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, " +
                "generation_status, generated_at, tags, situations) " +
                "values (?, 1, 'title', repeat('a', 64), repeat('b', 64), 'completed', now(), array['tag'], array['situation']) returning document_id",
            Long::class.java, id,
        )!!
        db.update(
            "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, is_active, status, embedded_at) " +
                "values (?, 'gemini-embedding-001', 1, repeat('c', 64), ?::vector, true, 'completed', now())",
            documentId, query,
        )
        return id
    }

    private fun group(
        groupId: String = movieGroup,
        selected: List<String> = listOf(movieDrama),
        anyGenreIds: List<Int> = listOf(18),
        contentTypes: Any? = listOf("MOVIE"),
        withContentTypes: Boolean = true,
    ): Map<String, Any?> {
        val base = mapOf<String, Any?>(
            "group_option_id" to groupId, "selected_option_ids" to selected,
            "media_types" to listOf("movie", "tv"), "must_genre_ids" to emptyList<Int>(), "any_genre_ids" to anyGenreIds,
        )
        return if (withContentTypes) base + ("content_types" to contentTypes) else base
    }

    private fun spec(
        mappingVersion: String = "genre-map-v2",
        filterGroups: List<Map<String, Any?>> = emptyList(),
        filters: Map<String, Any?> = emptyMap(),
        famousLimit: Int = 0,
    ): ObjectNode = mapper.valueToTree(
        mapOf(
            "contract_version" to "rag-search-v2",
            "mapping_version" to mappingVersion,
            "policy_version" to "rag-rerank-v2",
            "embedding_profile" to mapOf(
                "model" to "gemini-embedding-001", "dimension" to 1024, "document_format" to "title_text",
                "query_task" to "RETRIEVAL_QUERY", "document_task" to "RETRIEVAL_DOCUMENT",
            ),
            "filter_groups" to filterGroups,
            "filters" to filters,
            "ott_provider_ids" to emptyList<String>(),
            "excluded_content_ids" to emptyList<String>(),
            "preference" to mapOf("genre_ids" to emptyList<Int>(), "release_date_ranges" to emptyList<Any>(), "genre_enabled" to false, "era_enabled" to false),
            "region" to "KR",
            "offer_type" to "flatrate",
            "relevance_limit" to 100,
            "famous_limit" to famousLimit,
        ),
    )

    private fun search(spec: JsonNode): JsonNode =
        mapper.readTree(db.queryForObject("select rag.search_contents_v2(?::vector, ?::jsonb)::text", String::class.java, query, mapper.writeValueAsString(spec)))

    private fun ids(result: JsonNode, slot: String = "relevance") = result.path(slot).map { UUID.fromString(it.path("content_id").asText()) }.toSet()

    /** 오류의 SQLSTATE가 22023인지 확인하고 DETAIL의 domain_code를 돌려준다. */
    private fun errorCode(spec: JsonNode, label: String = ""): String? {
        val result = runCatching { search(spec) }
        assertTrue(result.isFailure, "오류가 나지 않았습니다: $label")
        val psql = result.exceptionOrNull()?.cause as? PSQLException
        assertEquals("22023", psql?.sqlState, "SQLSTATE가 22023이 아닙니다: $label (${result.exceptionOrNull()})")
        return psql?.serverErrorMessage?.detail?.let { mapper.readTree(it).path("domain_code").asText(null) }
    }

    /** [json]을 content_types 자리에 그대로 넣은 요청. null이나 숫자처럼 형식이 틀린 값을 넣는 데 쓴다. */
    private fun withRawContentTypes(json: String, mappingVersion: String = "genre-map-v2"): ObjectNode {
        val node = spec(mappingVersion = mappingVersion, filterGroups = listOf(group()))
        (node.path("filter_groups")[0] as ObjectNode).replace("content_types", mapper.readTree(json))
        return node
    }

    @Test
    fun `genre-map-v2의 영화·드라마 그룹은 content_type이 MOVIE인 작품만 통과시킨다`() {
        val film = content("movie", "MOVIE", listOf(18))
        val series = content("tv", "MOVIE", listOf(18))
        content("movie", "ANIMATION", listOf(16, 18))
        content("tv", "ANIMATION", listOf(16, 18))
        content("movie", "FACTUAL", listOf(99, 18))
        content("tv", "FACTUAL", listOf(18, 80))
        content("tv", "VARIETY", listOf(18, 10764))
        content("movie", "MOVIE", listOf(35)) // 유형은 맞지만 고른 장르가 없다

        val result = search(spec(filterGroups = listOf(group())))
        assertEquals(setOf(film, series), ids(result))
        result.path("relevance").forEach {
            assertEquals(listOf(movieGroup), it.path("filter_evidence").path("filter_groups").map { g -> g.asText() })
        }
        assertEquals(listOf("filter_groups"), result.path("metadata").path("capabilities").path("applied_filters").map { it.asText() })
        assertEquals("genre-map-v2", result.path("metadata").path("mapping_version").asText())
    }

    @Test
    fun `유형 조건은 유명작 후보에도 적용된다`() {
        val film = content("movie", "MOVIE", listOf(18), voteCount = 5000)
        content("movie", "ANIMATION", listOf(16, 18), voteCount = 5000)

        val result = search(spec(filterGroups = listOf(group()), famousLimit = 5))
        assertEquals(setOf(film), ids(result) + ids(result, "famous"))
    }

    @Test
    fun `genre-map-v1 요청의 그룹 조건은 유형을 보지 않아 결과가 그대로다`() {
        val film = content("movie", "MOVIE", listOf(18))
        val animation = content("movie", "ANIMATION", listOf(16, 18))
        val factual = content("tv", "FACTUAL", listOf(18, 80))
        val variety = content("tv", "VARIETY", listOf(18, 10764))
        content("movie", "MOVIE", listOf(35))

        val result = search(spec(mappingVersion = "genre-map-v1", filterGroups = listOf(group(withContentTypes = false))))
        assertEquals(setOf(film, animation, factual, variety), ids(result))
    }

    @Test
    fun `매핑 규칙에 유형 조건이 있는지에 따라 content_types 키가 있어야 하거나 없어야 한다`() {
        content("movie", "MOVIE", listOf(18))

        // genre-map-v2: 키가 꼭 있어야 하고 값이 규칙과 같아야 한다.
        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(withContentTypes = false))), "v2에 키 없음"))
        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(contentTypes = listOf("ANIMATION")))), "v2에 다른 값"))
        assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(group(contentTypes = listOf("MOVIE", "ANIMATION")))), "v2에 값이 더 많음"))
        // genre-map-v1: 규칙에 유형 조건이 없으므로 키를 받지 않는다.
        assertEquals(
            "MAPPING_VERSION_MISMATCH",
            errorCode(spec(mappingVersion = "genre-map-v1", filterGroups = listOf(group())), "v1에 키 있음"),
        )
    }

    @Test
    fun `content_types는 매핑 규칙과 순서를 보지 않고 비교하고 그룹 안에서 하나라도 맞으면 통과한다`() {
        // seed에는 유형이 두 개인 규칙이 없어서, 이 테스트만 쓰는 선택지와 규칙을 만든다.
        val groupId = UUID.randomUUID()
        val selectedId = UUID.randomUUID()
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', ?, 'group')", groupId, "ct-$groupId")
        db.update("insert into catalog.preference_options (option_id, kind, code, label, parent_option_id) values (?, 'GENRE', ?, 'genre', ?)", selectedId, "g-$selectedId", groupId)
        db.update(
            "insert into catalog.mapping_group_rules (mapping_version, group_option_id, media_types, must_genre_ids, content_types) " +
                "values ('genre-map-v2', ?, '{movie,tv}', '{}', '{MOVIE,ANIMATION}')",
            groupId,
        )
        db.update("insert into catalog.mapping_genre_rules (mapping_version, selected_option_id, group_option_id, any_genre_ids) values ('genre-map-v2', ?, ?, '{18}')", selectedId, groupId)
        fun both(contentTypes: List<String>) = group(groupId = groupId.toString(), selected = listOf(selectedId.toString()), contentTypes = contentTypes)

        val film = content("movie", "MOVIE", listOf(18))
        val animation = content("tv", "ANIMATION", listOf(18))
        content("tv", "FACTUAL", listOf(18))

        try {
            assertEquals(setOf(film, animation), ids(search(spec(filterGroups = listOf(both(listOf("MOVIE", "ANIMATION")))))))
            assertEquals(setOf(film, animation), ids(search(spec(filterGroups = listOf(both(listOf("ANIMATION", "MOVIE")))))))
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(both(listOf("MOVIE")))), "값이 모자람"))
            // media_types는 지금처럼 순서까지 비교한다.
            assertEquals(
                "MAPPING_VERSION_MISMATCH",
                errorCode(spec(filterGroups = listOf(both(listOf("MOVIE", "ANIMATION")) + ("media_types" to listOf("tv", "movie")))), "media_types 순서"),
            )
        } finally {
            db.update("delete from catalog.mapping_genre_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.mapping_group_rules where group_option_id = ?", groupId)
            db.update("delete from catalog.preference_options where option_id in (?, ?)", selectedId, groupId)
        }
    }

    @Test
    fun `content_types의 형식이 틀리면 매핑 버전과 관계없이 INVALID_SEARCH_INPUT으로 거절한다`() {
        val cases = listOf(
            "[]" to "빈 배열",
            "null" to "null",
            "\"MOVIE\"" to "배열이 아닌 문자열",
            "{\"a\":1}" to "object",
            "[1]" to "숫자 원소",
            "[null]" to "null 원소",
            "[\"MOVIE\", null]" to "null이 섞임",
            "[[\"MOVIE\"]]" to "배열 원소",
            "[\"STAGE\"]" to "받지 않는 값",
            "[\"movie\"]" to "소문자",
            "[\"\"]" to "빈 문자열",
            "[\"MOVIE\", \"MOVIE\"]" to "중복",
            "[\"MOVIE\", \"ANIMATION\", \"VARIETY\", \"FACTUAL\", \"MOVIE\"]" to "5개",
        )
        for ((json, label) in cases) {
            assertEquals("INVALID_SEARCH_INPUT", errorCode(withRawContentTypes(json), "v2: $label"), "v2: $label")
            assertEquals("INVALID_SEARCH_INPUT", errorCode(withRawContentTypes(json, "genre-map-v1"), "v1: $label"), "v1: $label")
        }
    }

    @Test
    fun `꺼져 있는 새 선택지와 준비 중인 유형은 genre-map-v2에서도 UNKNOWN_OR_INACTIVE_OPTION으로 거절한다`() {
        content("movie", "MOVIE", listOf(35))

        // 영화·드라마의 새 선택지(코미디)는 꺼진 채로 들어 있다.
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            errorCode(spec(filterGroups = listOf(group(selected = listOf(movieComedy), anyGenreIds = listOf(35)))), "꺼진 선택지"),
        )
        // 애니메이션 유형은 준비 중이다. 그 아래의 가족(…0116)은 켜져 있어도 그룹이 거절된다.
        assertEquals(
            "UNKNOWN_OR_INACTIVE_OPTION",
            errorCode(
                spec(filterGroups = listOf(group(groupId = animationGroup, selected = listOf(animationFamily), anyGenreIds = listOf(10751), contentTypes = listOf("ANIMATION")))),
                "준비 중인 유형",
            ),
        )
    }

    @Test
    fun `선택지를 켜면 새 선택지로 검색할 수 있고 여러 장르 번호를 묶은 선택지도 규칙과 대조한다`() {
        val movieAction = "00000000-0000-7000-8000-000000000402"
        val film = content("movie", "MOVIE", listOf(28))
        val series = content("tv", "MOVIE", listOf(10759))
        content("movie", "ANIMATION", listOf(16, 28))
        content("movie", "MOVIE", listOf(18))

        db.update("update catalog.preference_options set is_active = true where option_id = ?::uuid", movieAction)
        try {
            val action = group(selected = listOf(movieAction), anyGenreIds = listOf(28, 10759))
            assertEquals(setOf(film, series), ids(search(spec(filterGroups = listOf(action)))))
            // 선택지의 장르 번호가 규칙과 다르면 거절한다.
            assertEquals("MAPPING_VERSION_MISMATCH", errorCode(spec(filterGroups = listOf(action + ("any_genre_ids" to listOf(28)))), "장르 번호가 모자람"))
            // 새 선택지는 genre-map-v1의 규칙에 없다.
            assertEquals(
                "MAPPING_VERSION_MISMATCH",
                errorCode(spec(mappingVersion = "genre-map-v1", filterGroups = listOf(action - "content_types")), "v1에 새 선택지"),
            )
        } finally {
            db.update("update catalog.preference_options set is_active = false where option_id = ?::uuid", movieAction)
        }
    }

    @Test
    fun `사람이 유형을 정한 작품은 장르가 리얼리티여도 예능 그룹에 나오지 않는다`() {
        // 예: 리얼리티 장르가 붙어 있지만 정보 전달이 목적이라 시사·교양으로 정한 작품.
        val varietyShow = content("tv", "VARIETY", listOf(10764), tvType = "Reality")
        content("tv", "FACTUAL", listOf(10764), tvType = "Reality")
        content("tv", "MOVIE", listOf(10764), tvType = "Scripted")

        // 예능 유형과 그 선택지는 준비 중이고 꺼져 있어서, 이 테스트 안에서만 연다.
        db.update("update catalog.preference_options set is_available = true where option_id = ?::uuid", varietyGroup)
        db.update("update catalog.preference_options set is_active = true where option_id = ?::uuid", varietyReality)
        try {
            val result = search(
                spec(filterGroups = listOf(group(groupId = varietyGroup, selected = listOf(varietyReality), anyGenreIds = listOf(10764), contentTypes = listOf("VARIETY")))),
            )
            assertEquals(setOf(varietyShow), ids(result))
            assertEquals("variety", result.path("relevance")[0].path("tv_kind").asText())
        } finally {
            db.update("update catalog.preference_options set is_available = false where option_id = ?::uuid", varietyGroup)
            db.update("update catalog.preference_options set is_active = false where option_id = ?::uuid", varietyReality)
        }
    }

    @Test
    fun `TV 종류는 유형 값만 보고 정하며 장르와 TV 형식은 보지 않는다`() {
        val film = content("movie", "MOVIE", listOf(18))
        // 유형이 영화·드라마면 리얼리티 장르나 Reality 형식이 붙어 있어도 series다.
        val seriesWithRealityGenre = content("tv", "MOVIE", listOf(10764), tvType = "Scripted")
        val seriesWithRealityType = content("tv", "MOVIE", listOf(18), tvType = "Reality")
        val seriesWithDocumentaryGenre = content("tv", "MOVIE", listOf(99), tvType = "Documentary")
        val seriesWithoutType = content("tv", "MOVIE", listOf(18), tvType = null)
        // 유형이 예능이면 장르와 형식이 드라마여도 variety다.
        val variety = content("tv", "VARIETY", listOf(18), tvType = "Scripted")
        // 유형이 시사·교양이나 애니메이션이면 리얼리티·토크 장르가 붙어 있어도 other다.
        val factualWithReality = content("tv", "FACTUAL", listOf(10764), tvType = "Reality")
        val factualWithTalk = content("tv", "FACTUAL", listOf(10767), tvType = "Talk Show")
        val animation = content("tv", "ANIMATION", listOf(16, 10764))

        val series = setOf(seriesWithRealityGenre, seriesWithRealityType, seriesWithDocumentaryGenre, seriesWithoutType)
        val other = setOf(factualWithReality, factualWithTalk, animation)

        // 이 판정은 매핑 버전을 보지 않는다.
        for (version in listOf("genre-map-v1", "genre-map-v2")) {
            val kinds = search(spec(mappingVersion = version)).path("relevance").associate { UUID.fromString(it.path("content_id").asText()) to it.path("tv_kind") }
            assertTrue(kinds.getValue(film).isNull, version)
            series.forEach { assertEquals("series", kinds.getValue(it).asText(), version) }
            assertEquals("variety", kinds.getValue(variety).asText(), version)
            other.forEach { assertEquals("other", kinds.getValue(it).asText(), version) }

            fun byMedia(media: String) = ids(search(spec(mappingVersion = version, filters = mapOf("media" to media))))
            assertEquals(setOf(film), byMedia("movie"), version)
            assertEquals(series + variety + other, byMedia("tv"), version)
            assertEquals(series, byMedia("series"), version)
            assertEquals(setOf(variety), byMedia("variety"), version)
        }
    }

    @Test
    fun `V22는 그룹 규칙 4개와 장르 규칙 38개를 넣고 새 선택지 34개를 꺼진 채로 둔다`() {
        assertEquals(
            listOf("101:movie,tv::MOVIE", "102:movie,tv::ANIMATION", "103:movie,tv::VARIETY", "104:movie,tv::FACTUAL"),
            db.queryForList(
                "select right(group_option_id::text, 3) || ':' || array_to_string(media_types, ',') || ':' || " +
                    "array_to_string(must_genre_ids, ',') || ':' || array_to_string(content_types, ',') " +
                    "from catalog.mapping_group_rules where mapping_version = 'genre-map-v2' order by group_option_id",
                String::class.java,
            ),
        )
        // 유형마다의 선택지 수: 영화·드라마 16, 애니메이션 11, 예능 5, 시사·교양 6.
        assertEquals(
            listOf("101:16", "102:11", "103:5", "104:6"),
            db.queryForList(
                "select right(group_option_id::text, 3) || ':' || count(*) from catalog.mapping_genre_rules " +
                    "where mapping_version = 'genre-map-v2' group by group_option_id order by group_option_id",
                String::class.java,
            ),
        )
        // 번호를 묶은 선택지.
        assertEquals(
            listOf("402:28,10759", "403:14,878,10765", "409:10752,10768", "415:14,878,10765", "417:28,10759", "430:99,10763,10767"),
            db.queryForList(
                "select right(selected_option_id::text, 3) || ':' || array_to_string(any_genre_ids, ',') from catalog.mapping_genre_rules " +
                    "where mapping_version = 'genre-map-v2' and cardinality(any_genre_ids) > 1 order by selected_option_id",
                String::class.java,
            ),
        )
        // 규칙의 선택지는 모두 있고, 그 상위 선택지가 규칙의 그룹과 같다.
        assertEquals(
            0,
            db.queryForObject(
                "select count(*) from catalog.mapping_genre_rules r left join catalog.preference_options o " +
                    "on o.option_id = r.selected_option_id and o.kind = 'GENRE' and o.parent_option_id = r.group_option_id " +
                    "where r.mapping_version = 'genre-map-v2' and o.option_id is null",
                Int::class.java,
            ),
        )
        // 새 선택지 34개는 꺼져 있고, …0414는 빈 번호다. 기존 4개는 켜져 있다.
        assertEquals(
            34,
            db.queryForObject(
                "select count(*) from catalog.preference_options where kind = 'GENRE' and not is_active " +
                    "and option_id between '00000000-0000-7000-8000-000000000401' and '00000000-0000-7000-8000-000000000435'",
                Int::class.java,
            ),
        )
        assertEquals(0, db.queryForObject("select count(*) from catalog.preference_options where option_id = '00000000-0000-7000-8000-000000000414'", Int::class.java))
        assertEquals(4, db.queryForObject("select count(*) from catalog.preference_options where kind = 'GENRE' and is_active", Int::class.java))
        // 유형 안에서 순서가 겹치지 않는다.
        assertEquals(
            0,
            db.queryForObject(
                "select count(*) from (select parent_option_id, sort_order from catalog.preference_options where kind = 'GENRE' " +
                    "group by parent_option_id, sort_order having count(*) > 1) d",
                Int::class.java,
            ),
        )
        // 켜진 선택지만 보면 영화·드라마의 순서는 지금과 같다.
        assertEquals(
            listOf("MOVIE_DRAMA", "MOVIE_THRILLER", "MOVIE_CRIME"),
            db.queryForList(
                "select code from catalog.preference_options where kind = 'GENRE' and is_active and parent_option_id = ?::uuid order by sort_order",
                String::class.java, movieGroup,
            ),
        )
        // 장르 연결 표에는 새 선택지를 넣지 않았다(작품 목록 API의 genreIds가 바뀌지 않게).
        assertEquals(4, db.queryForObject("select count(distinct option_id) from catalog.preference_option_genres", Int::class.java))
    }

    @Test
    fun `genre-map-v2는 지원 버전이고 현재 버전은 genre-map-v1 그대로이며 v1의 규칙에는 유형 조건이 없다`() {
        assertEquals(
            listOf("genre-map-v1:true:true", "genre-map-v2:true:false"),
            db.queryForList("select mapping_version || ':' || is_active || ':' || is_current from catalog.mapping_versions order by mapping_version", String::class.java),
        )
        assertEquals(
            1,
            db.queryForObject("select count(*) from catalog.mapping_group_rules where mapping_version = 'genre-map-v1' and content_types is null", Int::class.java),
        )
    }

    @Test
    fun `매핑 규칙 표는 빈 유형 목록과 네 값에 없는 유형을 받지 않는다`() {
        fun rejected(value: String) = assertTrue(
            runCatching {
                db.update("update catalog.mapping_group_rules set content_types = $value where mapping_version = 'genre-map-v2' and group_option_id = ?::uuid", movieGroup)
            }.isFailure,
            "허용됐습니다: $value",
        )
        rejected("'{}'")
        rejected("'{STAGE}'")
        rejected("'{MOVIE,NULL}'")
        assertEquals(
            "MOVIE",
            db.queryForObject(
                "select array_to_string(content_types, ',') from catalog.mapping_group_rules where mapping_version = 'genre-map-v2' and group_option_id = ?::uuid",
                String::class.java, movieGroup,
            ),
        )
    }
}

package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/**
 * ERD v1.0에서 새로 더한 표가 Flyway만으로 만들어지는지 본다.
 * 공용 테스트 DB를 건드리지 않으려고 전용 DB를 만들고 지운다.
 */
class CatalogV1TablesTest {
    private fun source(database: String) = DriverManagerDataSource("jdbc:postgresql://127.0.0.1:54329/$database", "postgres", "")
    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_v1_tables_test"
    private val db = JdbcTemplate(source(temporary))

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
        Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).load().migrate()
    }

    @AfterEach
    fun dropDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
    }

    private fun tables(schema: String) = db.queryForList(
        "select table_name from information_schema.tables where table_schema = ? and table_type = 'BASE TABLE' order by table_name",
        String::class.java,
        schema,
    )

    private fun columnType(schema: String, table: String, column: String) = db.queryForObject(
        "select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?",
        String::class.java,
        schema,
        table,
        column,
    )

    private fun columns(schema: String, table: String) = db.queryForList(
        "select column_name from information_schema.columns where table_schema = ? and table_name = ? order by column_name",
        String::class.java,
        schema,
        table,
    )

    @Test
    fun `작품 상세와 수집을 위한 catalog 표가 생긴다`() {
        val expected = listOf(
            "collections", "content_alternative_titles", "content_countries", "content_external_ids",
            "countries", "genres", "movie_details", "preference_option_genres",
            "subject_cleanup_receipts", "tv_series_details",
        )
        val actual = tables("catalog")
        expected.forEach { assertEquals(true, it in actual, "catalog.$it 가 없습니다") }
        // ERD v1.1: 대표 영상은 contents.video_* 컬럼으로 옮겨 별도 영상 표가 없다.
        assertEquals(false, "content_videos" in actual, "catalog.content_videos 가 남아 있습니다")
    }

    @Test
    fun `추천 검색과 수집 스키마가 생긴다`() {
        assertEquals(listOf("content_embeddings", "content_search_documents", "preference_base_rates", "rerank_policies"), tables("rag"))
        assertEquals(listOf("ingestion_ott_observations", "ingestion_runs"), tables("ingest"))
    }

    @Test
    fun `검색 문서는 합성 임베딩 문자열을 저장하지 않는다`() {
        val now = columns("rag", "content_search_documents")
        assertEquals(false, "embedding_text" in now, now.toString())
        assertEquals(false, "document_input" in now, now.toString())
    }

    @Test
    fun `영화와 TV 상세가 공통 원장과 따로 생긴다`() {
        assertEquals(
            listOf("certification_kr_normalized", "certification_kr_raw", "collection_id", "content_id", "media_type", "release_date_kr", "runtime_minutes"),
            columns("catalog", "movie_details"),
        )
        assertEquals(
            listOf("certification_country", "certification_normalized", "certification_raw", "content_id", "media_type", "number_of_episodes", "number_of_seasons", "tv_type"),
            columns("catalog", "tv_series_details"),
        )
    }

    @Test
    fun `임베딩은 1024차원 벡터로 둔다`() {
        val type = db.queryForObject(
            "select format_type(a.atttypid, a.atttypmod) from pg_attribute a " +
                "join pg_class c on c.oid = a.attrelid join pg_namespace n on n.oid = c.relnamespace " +
                "where n.nspname = 'rag' and c.relname = 'content_embeddings' and a.attname = 'embedding'",
            String::class.java,
        )
        assertEquals("vector(1024)", type?.substringAfterLast('.'))
    }

    @Test
    fun `인물과 크레딧이 ERD 구조로 바뀐다`() {
        assertEquals(listOf("name", "original_name", "person_id", "profile_path"), columns("catalog", "people"))
        assertEquals("bigint", columnType("catalog", "people", "person_id"))
        assertEquals(
            listOf("billing_order", "character_name", "content_id", "is_major_cast", "person_id", "role"),
            columns("catalog", "content_credits"),
        )
        assertEquals("bigint", columnType("catalog", "content_credits", "person_id"))
        assertEquals(0, tables("catalog").count { it == "content_people" })
    }

    @Test
    fun `OTT 제공자와 제공 상태가 ERD 구조로 바뀐다`() {
        assertEquals(
            listOf("code", "created_at", "home_url", "is_active", "name", "ott_provider_id", "tmdb_provider_id", "updated_at"),
            columns("catalog", "ott_providers"),
        )
        assertEquals(
            listOf(
                "consecutive_misses", "content_id", "external_url", "first_seen_at", "is_available", "last_changed_at",
                "last_missed_run_id", "last_seen_at", "last_seen_run_id", "offer_type", "ott_provider_id", "region", "url_checked_at",
            ),
            columns("catalog", "content_ott_availability"),
        )
        assertEquals(0, tables("catalog").count { it == "content_watch_providers" })
    }

    @Test
    fun `작품 원장이 ERD 구조로 바뀐다`() {
        val now = columns("catalog", "contents")
        assertEquals(
            listOf(
                "backdrop_path", "content_group", "content_id", "created_at", "fetched_at_utc", "initial_release_date", "is_adult",
                "is_searchable", "manual_hidden", "media_type", "original_language", "original_title", "overview", "policy_excluded",
                "popularity", "poster_path", "search_excluded_at", "status", "tagline", "title", "updated_at",
                "video_key", "video_language", "video_name", "video_official", "video_published_at", "video_site", "video_type", "video_url",
                "vote_average", "vote_count",
            ),
            now - listOf("content_type", "content_type_kind", "release_year"),
        )
        // 콘텐츠 유형 대응이 미결정이라 이 세 열은 아직 남는다.
        assertEquals(listOf("content_type", "content_type_kind", "release_year"), now.filter { it in listOf("content_type", "content_type_kind", "release_year") })
    }
}

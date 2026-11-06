package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ERD v1.1 정합(V11)을 데이터가 있는 V10 DB에 적용한다.
 * 대표 영상은 content_videos에서 Trailer → Teaser → Clip 순으로 1개만 contents.video_*로 옮겨진다.
 */
class MigrationV11Test {
    private fun source(database: String) = DriverManagerDataSource("jdbc:postgresql://127.0.0.1:54329/$database", "postgres", "")
    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_migration_v11_test"
    private val db = JdbcTemplate(source(temporary))

    private fun flyway(target: String) = Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).target(target).load()

    private val trailerOverTeaser = UUID.randomUUID()
    private val tieBreak = UUID.randomUUID()
    private val incomplete = UUID.randomUUID()
    private val noVideo = UUID.randomUUID()
    private val at: OffsetDateTime = OffsetDateTime.parse("2026-11-04T00:00:00Z")

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
    }

    @AfterEach
    fun dropDatabase() = admin.execute("drop database if exists $temporary with (force)")

    // 작품의 content_type은 선택지(CONTENT_TYPE, movie)를 참조한다.
    private fun movieOption() =
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', 'movie', '영화')", UUID.randomUUID())

    private fun content(id: UUID, title: String) = db.update(
        "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, " +
            "media_type, fetched_at_utc, is_searchable, search_excluded_at) " +
            "values (?, 'movie', ?, ?, '줄거리', 2019, make_date(2019, 1, 1), 'movie', now(), true, null)",
        id, title, title,
    )

    private fun video(
        contentId: UUID,
        key: String,
        type: String,
        official: Boolean = true,
        language: String? = "ko",
        publishedAt: OffsetDateTime? = at,
        url: String? = "https://www.youtube.com/watch?v=$key",
    ) = db.update(
        "insert into catalog.content_videos (content_video_id, content_id, site, video_key, name, video_type, language_code, is_official, published_at, source_url) " +
            "values (?, ?, 'YouTube', ?, ?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(), contentId, key, "$type $key", type, language, official, publishedAt, url,
    )

    private fun fillVersionTen() {
        flyway("10").migrate()
        movieOption()
        content(trailerOverTeaser, "기생충")
        content(tieBreak, "올드보이")
        content(incomplete, "살인의 추억")
        content(noVideo, "괴물")
        // 유형 우선순위가 공식 여부·게시 시각보다 먼저다.
        video(trailerOverTeaser, "clip1", "Clip", publishedAt = at.plusDays(2))
        video(trailerOverTeaser, "teaser1", "Teaser", publishedAt = at.plusDays(1))
        video(trailerOverTeaser, "trailer1", "Trailer", official = false, publishedAt = at.minusYears(1))
        // 같은 유형이면 공식 → 최근 게시 → video_key 순이다. Trailer가 아닌 유형(Featurette)은 후보가 아니다.
        video(tieBreak, "featurette", "Featurette", publishedAt = at.plusYears(1))
        video(tieBreak, "unofficial", "Trailer", official = false, publishedAt = at.plusDays(5))
        video(tieBreak, "b-older", "Trailer", publishedAt = at.minusDays(1))
        video(tieBreak, "b-newer", "Trailer", publishedAt = at)
        video(tieBreak, "a-newer", "Trailer", publishedAt = at)
        // URL·언어·게시 시각 중 하나라도 비면 8개 모두 채울 수 없어 후보에서 빠진다.
        video(incomplete, "nourl", "Trailer", url = null)
        video(incomplete, "nolang", "Trailer", language = null)
        video(incomplete, "nodate", "Trailer", publishedAt = null)
        db.update(
            "insert into rag.content_search_documents (content_id, document_version, title_snapshot, embedding_text, document_input, overview_hash, content_hash) " +
                "values (?, 1, '기생충', '임베딩 문자열', '문서 입력', repeat('a', 64), repeat('b', 64))",
            trailerOverTeaser,
        )
    }

    private fun picked(id: UUID) = db.queryForMap(
        "select video_key, video_name, video_type, video_site, video_official, video_language, video_published_at, video_url from catalog.contents where content_id = ?",
        id,
    )

    @Test
    fun `데이터가 있어도 V11이 성공하고 영상 표와 합성 문자열 컬럼이 사라진다`() {
        fillVersionTen()
        flyway("latest").migrate()
        flyway("latest").validate()
        assertFalse(db.queryForObject("select to_regclass('catalog.content_videos') is not null", Boolean::class.java)!!)
        val videoColumns = db.queryForList(
            "select column_name from information_schema.columns where table_schema = 'catalog' and table_name = 'contents' and column_name like 'video\\_%' order by column_name",
            String::class.java,
        )
        assertEquals(
            listOf("video_key", "video_language", "video_name", "video_official", "video_published_at", "video_site", "video_type", "video_url"),
            videoColumns,
        )
        val ragColumns = db.queryForList(
            "select column_name from information_schema.columns where table_schema = 'rag' and table_name = 'content_search_documents'",
            String::class.java,
        )
        assertFalse("embedding_text" in ragColumns, ragColumns.toString())
        assertFalse("document_input" in ragColumns, ragColumns.toString())
        assertEquals(1, db.queryForObject("select count(*) from rag.content_search_documents", Int::class.java))
    }

    @Test
    fun `백필은 Teaser보다 Trailer를 고르고 8개 컬럼을 모두 채운다`() {
        fillVersionTen()
        flyway("latest").migrate()
        val row = picked(trailerOverTeaser)
        assertEquals("trailer1", row["video_key"])
        assertEquals("Trailer", row["video_type"])
        assertEquals("Trailer trailer1", row["video_name"])
        assertEquals("YouTube", row["video_site"])
        assertEquals(false, row["video_official"])
        assertEquals("ko", row["video_language"])
        assertEquals("https://www.youtube.com/watch?v=trailer1", row["video_url"])
        assertEquals(true, row.values.none { it == null }, row.toString())
    }

    @Test
    fun `같은 유형이면 공식 영상, 최근 게시, 영상 키 순으로 하나를 고른다`() {
        fillVersionTen()
        flyway("latest").migrate()
        assertEquals("a-newer", picked(tieBreak)["video_key"])
    }

    @Test
    fun `채울 수 없는 영상만 있거나 영상이 없으면 8개 모두 비어 있다`() {
        fillVersionTen()
        flyway("latest").migrate()
        for (id in listOf(incomplete, noVideo)) {
            val row = picked(id)
            assertEquals(true, row.values.all { it == null }, row.toString())
        }
    }

    @Test
    fun `대표 영상은 일부만 채우거나 허용하지 않은 유형으로 저장할 수 없다`() {
        flyway("latest").migrate()
        movieOption()
        content(noVideo, "괴물")
        val partial = runCatching { db.update("update catalog.contents set video_key = 'k' where content_id = ?", noVideo) }
        assertEquals(true, partial.isFailure, "일부만 채운 영상이 저장됐습니다")
        val featurette = runCatching {
            db.update(
                "update catalog.contents set video_key = 'k', video_name = 'n', video_type = 'Featurette', video_site = 'YouTube', video_official = true, " +
                    "video_language = 'ko', video_published_at = now(), video_url = 'https://www.youtube.com/watch?v=k' where content_id = ?",
                noVideo,
            )
        }
        assertEquals(true, featurette.isFailure, "Featurette 영상이 저장됐습니다")
    }
}

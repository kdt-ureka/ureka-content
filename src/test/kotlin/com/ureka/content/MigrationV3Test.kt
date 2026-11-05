package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.OffsetDateTime
import java.util.UUID

/** 마이그레이션 SQL이 catalog 스키마를 고정해 쓰므로 스키마가 아니라 임시 DB로 V2 상태를 만든다. */
class MigrationV3Test {
    private fun source(database: String) = DriverManagerDataSource("jdbc:postgresql://127.0.0.1:54329/$database", "postgres", "")
    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_migration_test"
    private val db = JdbcTemplate(source(temporary))

    private fun flyway(target: String) = Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).target(target).load()

    private val movie = UUID.randomUUID()
    private val netflix = UUID.randomUUID()
    private val content = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val at: OffsetDateTime = OffsetDateTime.parse("2026-11-04T00:00:00Z")

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
    }

    @AfterEach
    fun dropDatabase() = admin.execute("drop database if exists $temporary with (force)")

    private fun fillVersionTwo() {
        flyway("2").migrate()
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', 'movie', '영화')", movie)
        // V2 시점이라 열 이름은 아직 ott_id다. V8에서 ott_provider_id로 바뀐다.
        db.update("insert into catalog.ott_providers (ott_id, code, name) values (?, 'NETFLIX', '넷플릭스')", netflix)
        db.update("insert into catalog.contents (content_id, catalog_source, content_type, external_work_id, title) values (?, 'test', 'movie', '1', '기생충')", content)
        db.update(
            "insert into catalog.watch_activities (actor_id, content_id, first_watch_clicked_at, last_watch_clicked_at, last_ott_id) values (?, ?, ?, ?, ?)",
            user, content, at, at, netflix,
        )
        db.update("insert into catalog.ignored_contents (user_id, content_id, created_at, expires_at) values (?, ?, ?, ?)", user, content, at, at.plusMonths(3))
        db.update(
            "insert into catalog.idempotency_keys (actor_id, route, idempotency_key, fingerprint, response, created_at, expires_at) values (?, 'r', 'k', 'f', '{}'::jsonb, ?, ?)",
            user, at, at.plusDays(1),
        )
        db.update("insert into catalog.recent_searches (recent_search_id, user_id, query, searched_at) values (?, ?, '기생충', ?)", UUID.randomUUID(), user, at)
    }

    private fun tableExists(name: String) =
        db.queryForObject("select to_regclass('catalog.$name') is not null", Boolean::class.java)!!

    @Test
    fun `지울 표와 작품에 행이 있어도 V3가 성공하고 남는 데이터는 유지한다`() {
        fillVersionTwo()
        flyway("latest").migrate()
        flyway("latest").validate()
        for (table in listOf("watch_activities", "ignored_contents", "idempotency_keys")) assertFalse(tableExists(table), table)
        // V9에서 원어 제목은 필수가 되고(없으면 제목), 관람등급은 영화 상세로 옮겨간다.
        val row = db.queryForMap("select title, original_title from catalog.contents where content_id = ?", content)
        assertEquals("기생충", row["title"])
        assertEquals("기생충", row["original_title"])
        assertNull(db.queryForMap("select certification_kr_raw from catalog.movie_details where content_id = ?", content)["certification_kr_raw"])
        assertEquals(1, db.queryForObject("select count(*) from catalog.recent_searches", Int::class.java))
    }

    @Test
    fun `기존 선택지는 이용 가능으로 채워지고 값을 생략하면 이용 가능이다`() {
        fillVersionTwo()
        flyway("latest").migrate()
        assertTrue(db.queryForObject("select is_available from catalog.preference_options where option_id = ?", Boolean::class.java, movie)!!)
        assertEquals("NO", db.queryForObject("select is_nullable from information_schema.columns where table_schema = 'catalog' and table_name = 'preference_options' and column_name = 'is_available'", String::class.java))
    }

    @Test
    fun `검색 집계는 날짜별 인기순 인덱스를 갖는다`() {
        fillVersionTwo()
        flyway("latest").migrate()
        val indexes = db.queryForList("select indexdef from pg_indexes where schemaname = 'catalog' and tablename = 'search_daily_counts'", String::class.java)
        assertTrue(indexes.any { it.contains("(search_date, search_count DESC)") }, indexes.toString())
    }

    @Test
    fun `검색 집계 표의 키는 날짜와 검색어이고 OTT 제공자 열 이름은 ERD를 따른다`() {
        fillVersionTwo()
        flyway("latest").migrate()
        val key = db.queryForList(
            "select a.attname from pg_index i join pg_attribute a on a.attrelid = i.indrelid and a.attnum = any(i.indkey) where i.indrelid = 'catalog.search_daily_counts'::regclass and i.indisprimary order by a.attnum",
            String::class.java,
        )
        assertEquals(listOf("search_date", "query"), key)
        assertEquals(1, db.queryForObject("select count(*) from information_schema.columns where table_schema = 'catalog' and table_name = 'ott_providers' and column_name = 'ott_provider_id'", Int::class.java))
    }
}

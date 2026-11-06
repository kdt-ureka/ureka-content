package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/** 빈 DB에 마이그레이션만 돌려도 OTT와 선택지(장르·시기·상황·기분)가 들어 있어야 한다. 공용 테스트 DB는 TRUNCATE하므로 전용 DB를 쓴다. */
class ReferenceDataMigrationTest {
    private fun source(database: String) = DriverManagerDataSource("jdbc:postgresql://127.0.0.1:54329/$database", "postgres", "")
    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_reference_test"
    private val db = JdbcTemplate(source(temporary))

    private fun migrate() = Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).load().migrate()

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
        migrate()
    }

    @AfterEach
    fun dropDatabase() = admin.execute("drop database if exists $temporary with (force)")

    private fun codes(kind: String) = db.queryForList("select code from catalog.preference_options where kind = ? order by sort_order", String::class.java, kind)

    @Test
    fun `OTT 8개가 들어간다`() {
        assertEquals(
            listOf("netflix", "tving", "coupang", "disney", "wavve", "watcha", "laftel", "etc"),
            db.queryForList("select code from catalog.ott_providers order by ott_provider_id", String::class.java),
        )
    }

    @Test
    fun `콘텐츠 종류는 영화·드라마만 열려 있고 장르는 그 아래에 붙는다`() {
        assertEquals(listOf("MOVIE", "ANIMATION", "VARIETY", "FACTUAL", "STAGE"), codes("CONTENT_TYPE"))
        assertEquals(
            listOf("MOVIE"),
            db.queryForList("select code from catalog.preference_options where kind = 'CONTENT_TYPE' and is_available", String::class.java),
        )
        assertEquals(
            listOf("MOVIE_DRAMA", "MOVIE_THRILLER", "MOVIE_CRIME"),
            db.queryForList(
                "select g.code from catalog.preference_options g join catalog.preference_options p on p.option_id = g.parent_option_id " +
                    "where g.kind = 'GENRE' and p.code = 'MOVIE' order by g.sort_order",
                String::class.java,
            ),
        )
    }

    @Test
    fun `시기·상황·기분 선택지가 들어간다`() {
        assertEquals(listOf("2020S", "2010S", "2000S", "1990S", "ANY"), codes("ERA"))
        assertEquals(listOf("MEAL", "BEDTIME", "MOVIE", "WEEKEND", "TOGETHER", "ANY"), codes("SITUATION"))
        assertEquals(listOf("HAPPY", "DEPRESSED", "SAD", "ANGRY", "COMFORT"), codes("MOOD"))
    }

    @Test
    fun `작품 데이터는 들어가지 않는다`() {
        assertEquals(0, db.queryForObject("select count(*) from catalog.contents", Int::class.java))
    }
}

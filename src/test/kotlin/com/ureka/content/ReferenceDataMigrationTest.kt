package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/** 빈 DB에 마이그레이션만 돌려도 OTT와 선택지(장르·시기·국가·상황·기분)가 들어 있어야 한다. 공용 테스트 DB는 TRUNCATE하므로 전용 DB를 쓴다. */
class ReferenceDataMigrationTest {
    private val expectedCountryCodes = setOf(
        "AE", "AF", "AL", "AM", "AN", "AR", "AT", "AU", "AW", "AZ",
        "BA", "BD", "BE", "BF", "BG", "BR", "BT", "BY", "CA", "CD",
        "CH", "CL", "CN", "CO", "CR", "CU", "CY", "CZ", "DE", "DK",
        "DO", "DZ", "EE", "EG", "ES", "FI", "FR", "GB", "GE", "GR",
        "GT", "HK", "HR", "HU", "ID", "IE", "IL", "IN", "IQ", "IR",
        "IS", "IT", "JO", "JP", "KE", "KG", "KH", "KM", "KR", "KW",
        "KZ", "LB", "LK", "LT", "LU", "LV", "MA", "ME", "MK", "MN",
        "MO", "MT", "MU", "MW", "MX", "MY", "NG", "NI", "NL", "NO",
        "NP", "NZ", "PA", "PE", "PH", "PK", "PL", "PR", "PS", "PT",
        "PY", "QA", "RO", "RS", "RU", "SA", "SE", "SG", "SI", "SK",
        "SN", "SY", "TH", "TJ", "TN", "TR", "TW", "UA", "US", "UY",
        "UZ", "VE", "VN", "XK", "YU", "ZA",
    )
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
                    // V22가 영화·드라마에 새 선택지 13개를 꺼진 채로 넣었다. 켜진 선택지는 그대로 3개다.
                    "where g.kind = 'GENRE' and p.code = 'MOVIE' and g.is_active order by g.sort_order",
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
    fun `기분 선택지는 이름만 바뀌고 ID와 순서는 그대로다`() {
        assertEquals(
            listOf("141:웃고 싶을 때 볼", "142:우울할 때 볼", "143:울고 싶을 때 볼", "144:화가 날 때", "145:위로가 필요한"),
            db.queryForList(
                "select right(option_id::text, 3) || ':' || label from catalog.preference_options where kind = 'MOOD' and is_active order by sort_order",
                String::class.java,
            ),
        )
    }

    @Test
    fun `선호 국가 8개국이 화면 순서와 한국어 이름으로 들어간다`() {
        assertEquals(listOf("KR", "US", "JP", "CN", "GB", "FR", "CA", "HK"), codes("COUNTRY"))
        assertEquals(
            listOf("한국", "미국", "일본", "중국", "영국", "프랑스", "캐나다", "홍콩"),
            db.queryForList("select label from catalog.preference_options where kind = 'COUNTRY' and is_active order by sort_order", String::class.java),
        )
        // FK가 없으므로 선택지 코드가 국가 기준 표에 모두 있는지 여기서 확인한다.
        assertEquals(
            0,
            db.queryForObject(
                "select count(*) from catalog.preference_options o where o.kind = 'COUNTRY' " +
                    "and not exists (select 1 from catalog.countries c where c.country_code = o.code)",
                Int::class.java,
            ),
        )
    }

    @Test
    fun `선택지 종류는 정해진 값만 받는다`() {
        assertThrows<org.springframework.dao.DataIntegrityViolationException> {
            db.update("insert into catalog.preference_options (option_id, kind, code, label) values ('00000000-0000-7000-8000-000000000999', 'REGION', 'ASIA', '아시아')")
        }
    }

    @Test
    fun `작품 데이터는 들어가지 않는다`() {
        assertEquals(0, db.queryForObject("select count(*) from catalog.contents", Int::class.java))
    }

    @Test
    fun `V16은 현재 활성 매핑을 버전별 스냅샷으로 보관한다`() {
        val group = db.queryForMap(
            "select array_to_string(media_types, ',') as media, cardinality(must_genre_ids) as must_count " +
                "from catalog.mapping_group_rules where mapping_version = 'genre-map-v1'",
        )
        assertEquals("movie,tv", group["media"])
        assertEquals(0, group["must_count"])
        assertEquals(
            listOf("111:18", "112:53", "115:80"),
            db.queryForList(
                "select right(selected_option_id::text, 3) || ':' || array_to_string(any_genre_ids, ',') " +
                    "from catalog.mapping_genre_rules where mapping_version = 'genre-map-v1' " +
                    "order by selected_option_id",
                String::class.java,
            ),
        )
        // V22가 genre-map-v2를 지원 버전으로 더했다. 현재 버전은 genre-map-v1 그대로다.
        assertEquals(2, db.queryForObject("select count(*) from catalog.mapping_versions where is_active", Int::class.java))
        assertEquals("genre-map-v1", db.queryForObject("select mapping_version from catalog.mapping_versions where is_current", String::class.java))
        assertEquals(
            1,
            db.queryForObject(
                "select count(*) from pg_indexes where schemaname = 'catalog' " +
                    "and indexname = 'catalog_mapping_versions_one_current_idx'",
                Int::class.java,
            ),
        )
    }

    @Test
    fun `국가 코드 116개가 빠짐없이 들어간다`() {
        val actual = db.queryForList("select country_code from catalog.countries", String::class.java).toSet()

        assertEquals(116, actual.size)
        assertEquals(expectedCountryCodes, actual)
        assertEquals(1, db.queryForObject("select count(*) from catalog.countries where country_code = 'KR'", Int::class.java))
    }

    @Test
    fun `역사적 코드와 사용자 할당 코드도 보존한다`() {
        val specialCodes = db.queryForList(
            "select country_code from catalog.countries where country_code in ('AN', 'YU', 'XK') order by country_code",
            String::class.java,
        )

        assertEquals(listOf("AN", "XK", "YU"), specialCodes)
    }

    @Test
    fun `국가 기준 데이터 migration은 다시 실행해도 기존 행을 덮어쓰지 않는다`() {
        db.update("update catalog.countries set name = '대한민국' where country_code = 'KR'")
        val migration = checkNotNull(javaClass.getResource("/db/migration/V15__country_reference_data.sql")).readText()

        db.execute(migration)

        assertEquals(116, db.queryForObject("select count(*) from catalog.countries", Int::class.java))
        assertEquals("대한민국", db.queryForObject("select name from catalog.countries where country_code = 'KR'", String::class.java))
    }
}

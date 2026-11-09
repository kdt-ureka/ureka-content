package com.ureka.content

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.util.UUID

/**
 * V12: 적재 전용 역할과 검색 활성화 전용 경로(ERD v1.1 Phase3 3.1·3.2).
 * 역할은 DB 클러스터 전역이라 이름에 DB 이름을 붙인다. 이 테스트는 전용 DB를 만들고 지운다.
 */
class IngestWriterTest {
    private val url = "jdbc:postgresql://127.0.0.1:54329"
    private fun source(database: String) = DriverManagerDataSource("$url/$database", "postgres", "")

    // Flyway가 catalog 스키마로 돌아 vector 확장도 catalog에 설치된다. 테스트 SQL의 ::vector가 보이게 한다.
    private fun withVector(database: String) = DriverManagerDataSource("$url/$database?currentSchema=catalog,public", "postgres", "")
    private val admin = JdbcTemplate(source("ureka_content_test"))
    private val temporary = "ureka_content_ingest_writer_test"
    private val writerRole = "${temporary}_ingest_writer"
    private val db = JdbcTemplate(withVector(temporary))

    private val content = UUID.randomUUID()
    private var writerSource: SingleConnectionDataSource? = null

    @BeforeEach
    fun createDatabase() {
        admin.execute("drop database if exists $temporary with (force)")
        admin.execute("create database $temporary")
        Flyway.configure().dataSource(source(temporary)).schemas("catalog").createSchemas(true).load().migrate()
        db.update("insert into catalog.preference_options (option_id, kind, code, label) values (?, 'CONTENT_TYPE', 'movie', '영화')", UUID.randomUUID())
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, media_type, fetched_at_utc) " +
                "values (?, 'movie', '기생충', '기생충', '줄거리', 2019, make_date(2019, 5, 30), 'movie', now())",
            content,
        )
    }

    @AfterEach
    fun dropDatabase() {
        writerSource?.destroy()
        admin.execute("drop database if exists $temporary with (force)")
    }

    /** 적재 역할로 바꾼 연결 하나를 계속 쓴다. */
    private fun writer(): JdbcTemplate {
        val single = SingleConnectionDataSource("$url/$temporary?currentSchema=catalog,public", "postgres", "", true)
        writerSource = single
        return JdbcTemplate(single).also { it.execute("set role \"$writerRole\"") }
    }

    private fun details() = db.update("insert into catalog.movie_details (content_id) values (?)", content)

    private fun netflix() = db.update(
        "insert into catalog.content_ott_availability (content_id, ott_provider_id, first_seen_at, last_seen_at, last_changed_at) " +
            "select ?, ott_provider_id, now(), now(), now() from catalog.ott_providers where code = 'netflix'",
        content,
    )

    private fun document(version: Int = 1, status: String = "completed"): Long = db.queryForObject(
        "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, generation_status, generated_at) " +
            "values (?, ?, '기생충', repeat('a', 64), repeat('b', 64), ?, case when ? = 'completed' then now() end) returning document_id",
        Long::class.java,
        content, version, status, status,
    )!!

    private fun embedding(document: Long, version: Int, value: Double? = 0.1, status: String = "completed"): Long = db.queryForObject(
        "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, status, embedded_at) " +
            "values (?, 'test-model', ?, repeat('c', 64), case when ?::float8 is null then null else array_fill(?::real, array[1024])::vector end, ?, " +
            "case when ? = 'completed' then now() end) returning embedding_id",
        Long::class.java,
        document, version, value, value, status, status,
    )!!

    private fun activate(id: Long) = db.queryForObject("select rag.activate_embedding(?)", Boolean::class.java, id)!!
    private fun refresh() = db.queryForObject("select catalog.refresh_content_searchability(?)", Boolean::class.java, content)!!
    private fun active() = db.queryForList("select embedding_id from rag.content_embeddings where is_active order by embedding_id", Long::class.java)
    private fun searchable() = db.queryForMap("select is_searchable, search_excluded_at from catalog.contents where content_id = ?", content)

    @Test
    fun `상세와 OTT 제공이 있으면 벡터 활성화 후 검색 가능해진다`() {
        details()
        netflix()
        val id = embedding(document(), 1)
        assertTrue(activate(id))
        assertEquals(listOf(id), active())
        assertEquals(true, searchable()["is_searchable"])
        assertNull(searchable()["search_excluded_at"])
    }

    @Test
    fun `새 벡터를 활성화하면 기존 활성 벡터가 해제되고 다시 넣어도 결과가 같다`() {
        details()
        netflix()
        val doc = document()
        val old = embedding(doc, 1)
        val new = embedding(doc, 2)
        activate(old)
        activate(new)
        assertEquals(listOf(new), active())
        activate(new)
        assertEquals(listOf(new), active())
    }

    @Test
    fun `직접 UPDATE로 같은 콘텐츠에 활성 벡터를 하나 더 만들 수 없다`() {
        val doc = document()
        val first = embedding(doc, 1)
        val second = embedding(doc, 2)
        activate(first)
        val result = runCatching { db.update("update rag.content_embeddings set is_active = true where embedding_id = ?", second) }
        assertTrue(result.isFailure, "두 번째 활성 벡터가 저장됐습니다")
        assertEquals(listOf(first), active())
    }

    @Test
    fun `완료되지 않았거나 영벡터이거나 문서가 미완료면 활성화를 거절한다`() {
        val doc = document()
        val pending = embedding(doc, 1, value = null, status = "pending")
        val zero = embedding(doc, 2, value = 0.0)
        val draftDoc = document(version = 2, status = "pending")
        val onDraft = embedding(draftDoc, 1)
        for (id in listOf(pending, zero, onDraft)) {
            assertTrue(runCatching { activate(id) }.isFailure, "벡터 $id 가 활성화됐습니다")
        }
        assertEquals(emptyList<Long>(), active())
    }

    @Test
    fun `상세 행이나 활성 OTT 제공이 없거나 수동 숨김이면 검색 가능하지 않다`() {
        val id = embedding(document(), 1)
        assertFalse(activate(id), "상세와 OTT 없이 검색 가능해졌습니다")
        details()
        assertFalse(refresh(), "OTT 없이 검색 가능해졌습니다")
        netflix()
        assertTrue(refresh())

        db.update("update catalog.ott_providers set is_active = false where code = 'netflix'")
        assertFalse(refresh(), "비활성 OTT로 검색 가능합니다")
        assertEquals(false, searchable()["is_searchable"])
        assertNotNull(searchable()["search_excluded_at"])
        db.update("update catalog.ott_providers set is_active = true where code = 'netflix'")
        assertTrue(refresh())

        db.update("update catalog.contents set manual_hidden = true, is_searchable = false, search_excluded_at = now() where content_id = ?", content)
        assertFalse(refresh(), "숨긴 작품이 검색 가능합니다")
    }

    @Test
    fun `검색문서의 콘텐츠와 벡터의 문서는 생성 후 바꿀 수 없다`() {
        val other = UUID.randomUUID()
        db.update(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, release_year, initial_release_date, media_type, fetched_at_utc) " +
                "values (?, 'movie', '괴물', '괴물', '줄거리', 2006, make_date(2006, 7, 27), 'movie', now())",
            other,
        )
        val doc = document()
        val secondDoc = document(version = 2)
        val id = embedding(doc, 1)
        assertTrue(runCatching { db.update("update rag.content_search_documents set content_id = ? where document_id = ?", other, doc) }.isFailure)
        assertTrue(runCatching { db.update("update rag.content_embeddings set document_id = ? where embedding_id = ?", secondDoc, id) }.isFailure)
    }

    @Test
    fun `적재 역할은 작품과 벡터를 넣고 전환 함수로만 활성화한다`() {
        details()
        netflix()
        val writer = writer()
        writer.update("update catalog.contents set overview = '새 줄거리' where content_id = ?", content)
        val doc = writer.queryForObject(
            "insert into rag.content_search_documents (content_id, document_version, title_snapshot, overview_hash, content_hash, generation_status, generated_at) " +
                "values (?, 1, '기생충', repeat('a', 64), repeat('b', 64), 'completed', now()) returning document_id",
            Long::class.java,
            content,
        )!!
        val id = writer.queryForObject(
            "insert into rag.content_embeddings (document_id, embedding_model, embedding_version, input_hash, embedding, status, embedded_at) " +
                "values (?, 'test-model', 1, repeat('c', 64), array_fill(0.1::real, array[1024])::vector, 'completed', now()) returning embedding_id",
            Long::class.java,
            doc,
        )!!
        assertTrue(runCatching { writer.update("update rag.content_embeddings set is_active = true where embedding_id = ?", id) }.isFailure)
        assertTrue(writer.queryForObject("select rag.activate_embedding(?)", Boolean::class.java, id)!!)
        assertEquals(listOf(id), active())
    }

    /**
     * V13이 content_genres를 DROP/CREATE하면서 V12가 준 권한도 같이 사라졌다가 V13 끝에서 되살아난다.
     * genre_id 18(Drama)은 V13이 catalog.genres에 심은 TMDB 기준 데이터다.
     */
    @Test
    fun `적재 역할은 작품별 장르를 넣고 지울 수 있다`() {
        val writer = writer()
        writer.update("insert into catalog.content_genres (content_id, genre_id) values (?, 18)", content)
        assertEquals(listOf(18), db.queryForList("select genre_id from catalog.content_genres where content_id = ?", Int::class.java, content))
        writer.update("delete from catalog.content_genres where content_id = ? and genre_id = 18", content)
        assertEquals(emptyList<Int>(), db.queryForList("select genre_id from catalog.content_genres where content_id = ?", Int::class.java, content))
    }

    @Test
    fun `적재 역할은 검색 상태와 서비스 데이터를 직접 바꾸거나 작품을 지울 수 없다`() {
        val writer = writer()
        val denied = listOf(
            "update catalog.contents set is_searchable = false where content_id = '$content'",
            "update catalog.contents set manual_hidden = true where content_id = '$content'",
            "delete from catalog.contents where content_id = '$content'",
            "select count(*) from catalog.recent_searches",
            "select count(*) from catalog.search_daily_counts",
            "update catalog.ott_providers set is_active = false",
            "select count(*) from catalog.mapping_versions",
        )
        for (sql in denied) assertTrue(runCatching { writer.execute(sql) }.isFailure, "허용됐습니다: $sql")
    }

    @Test
    fun `전환 함수와 재계산 함수는 PUBLIC이 실행할 수 없다`() {
        val publicGrants = db.queryForObject(
            "select count(*) from pg_proc p cross join lateral aclexplode(p.proacl) a " +
                "where p.proname in ('activate_embedding', 'refresh_content_searchability') and a.grantee = 0",
            Int::class.java,
        )
        assertEquals(0, publicGrants)
    }
}

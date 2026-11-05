package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import java.time.OffsetDateTime
import java.util.UUID

class SchemaRulesTest : IntegrationTest() {
    private fun rejected(sql: String, vararg args: Any?) {
        assertThrows(DataIntegrityViolationException::class.java) { jdbc.update(sql, *args) }
    }

    private fun option(id: UUID, kind: String, code: String, parent: UUID?) = jdbc.update(
        "insert into catalog.preference_options (option_id, kind, code, label, parent_option_id) values (?, ?, ?, ?, ?)",
        id, kind, code, code, parent,
    )

    @Test
    fun `콘텐츠 유형 선택지가 없는 작품은 적재되지 않는다`() {
        rejected(
            "insert into catalog.contents (content_id, content_type, title, original_title, overview, media_type, fetched_at_utc) " +
                "values (?, 'unknown', '유형 없음', '유형 없음', '설명', 'movie', now())",
            id(77),
        )
        assertEquals(movie.toString(), call("GET", "/api/content/v1/contents/$parasite").data.path("content").path("contentTypeId").asText())
    }

    @Test
    fun `작품이 쓰는 콘텐츠 유형 선택지는 삭제하거나 코드를 바꿀 수 없다`() {
        rejected("update catalog.preference_options set code = 'film' where option_id = ?", movie)
    }

    @Test
    fun `장르의 부모는 콘텐츠 유형이어야 한다`() {
        rejected(
            "insert into catalog.preference_options (option_id, kind, code, label) values (?, 'GENRE', 'orphan', '부모 없음')",
            id(70),
        )
        option(id(71), "MOOD", "calm", null)
        assertThrows(DataIntegrityViolationException::class.java) { option(id(72), "GENRE", "wrong-parent", id(71)) }
        option(id(73), "GENRE", "valid", movie)
    }

    @Test
    fun `ERD의 검색어 CHECK를 지킨다`() {
        rejected(
            "insert into catalog.recent_searches (recent_search_id, user_id, query, searched_at) values (?, ?, '   ', ?)",
            id(80), member, OffsetDateTime.parse("2026-11-04T00:00:00Z"),
        )
    }
}

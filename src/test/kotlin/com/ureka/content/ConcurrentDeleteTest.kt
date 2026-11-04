package com.ureka.content

import com.ureka.content.support.IntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.reset
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.util.AopTestUtils

/** 검색 결과의 ID를 읽은 뒤 본문을 읽기 전에 행이 삭제된 상황을 재현한다. */
class ConcurrentDeleteTest : IntegrationTest() {
    @MockitoSpyBean private lateinit var contents: ContentRepository

    /** 저장소는 예외 변환 프록시로 감싸여 있어 스텁은 안쪽 스파이에 건다. */
    private val spy: ContentRepository get() = AopTestUtils.getUltimateTargetObject(contents)

    private fun search(query: String) = call("GET", "/api/content/v1/search?$query")

    @Test
    fun `읽는 사이 삭제된 작품은 결과에서 빠지고 200이다`() {
        try {
            doReturn(emptyMap<String, ContentSummary>()).`when`(spy).summaries(anyCollection())
            val r = search("q=${q("기생충")}")
            assertEquals(200, r.status)
            assertEquals(0, r.data.path("items").size())
        } finally {
            reset(spy)
        }
    }

    @Test
    fun `읽는 사이 삭제된 인물은 결과에서 빠지고 200이다`() {
        try {
            doReturn(emptyMap<String, Person>()).`when`(spy).persons(anyCollection())
            val r = search("q=${q("송강호")}")
            assertEquals(200, r.status)
            assertEquals(0, r.data.path("items").size())
        } finally {
            reset(spy)
        }
    }

    @Test
    fun `삭제로 항목이 줄어도 다음 페이지 커서는 유지한다`() {
        jdbc.update("insert into catalog.contents (content_id, catalog_source, content_type, external_work_id, title) values (?, 'test', 'movie', '9', '추억의 작품')", id(13))
        try {
            doReturn(emptyMap<String, ContentSummary>()).`when`(spy).summaries(anyCollection())
            val r = search("q=${q("추억")}&limit=1")
            assertEquals(200, r.status)
            assertEquals(0, r.data.path("items").size())
            assertFalse(r.data.path("nextCursor").isNull)
        } finally {
            reset(spy)
        }
    }
}

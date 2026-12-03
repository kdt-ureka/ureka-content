package com.ureka.content

import com.ureka.common.ApiException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ReviewTextsTest {
    private fun reason(value: String): String =
        assertThrows(ApiException::class.java) { ReviewTexts.normalize(value) }.details.single().reason

    @Test
    fun `양끝의 Unicode White_Space를 지우고 안쪽 공백과 줄바꿈은 둔다`() {
        assertEquals("가 나\n다", ReviewTexts.normalize("  　 가 나\n다\r\n  "))
    }

    @Test
    fun `양끝의 탭과 제어 문자는 지우지 않고 거절한다`() {
        assertEquals("INVALID_CHARACTER", reason("\t좋아요"))
        assertEquals("INVALID_CHARACTER", reason("좋아요\t"))
        assertEquals("INVALID_CHARACTER", reason("좋\u0000아요"))
        // U+0085는 White_Space이면서 제어 문자다. 금지 문자 검사가 먼저라 거절한다.
        assertEquals("INVALID_CHARACTER", reason("좋아요\u0085"))
    }

    @Test
    fun `짝 없는 서로게이트는 거절하고 짝이 맞는 글자는 받는다`() {
        assertEquals("INVALID_CHARACTER", reason("좋아요\uD83D"))
        assertEquals("좋아요😀", ReviewTexts.normalize("좋아요😀"))
    }

    @Test
    fun `글자 수는 NFC로 바꾼 뒤 코드 포인트로 센다`() {
        // 풀어 쓴 한글(NFD) 200자는 코드 포인트가 400개지만 NFC로 바꾸면 200자다.
        val decomposed = "가".repeat(200)
        assertEquals("가".repeat(200), ReviewTexts.normalize(decomposed))
        // 이모지 한 글자는 char 두 개지만 한 자로 센다.
        assertEquals(200, ReviewTexts.normalize("😀".repeat(200)).codePointCount(0, 400))
        assertEquals("TOO_LONG", reason("가".repeat(201)))
    }

    @Test
    fun `비었거나 공백뿐이면 거절한다`() {
        assertEquals("BLANK", reason(""))
        assertEquals("BLANK", reason(" \n　 "))
    }
}

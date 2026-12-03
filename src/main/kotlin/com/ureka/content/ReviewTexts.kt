package com.ureka.content

import com.ureka.common.ApiException
import java.text.Normalizer

/**
 * 한줄평의 입력 규칙이다(API-CONTENT-012, Validation 기준 문서 "평가").
 *
 * 공통 `Requests.text`와 두 가지가 달라서 따로 둔다.
 * - 금지 문자를 양끝을 지우기 전에 검사한다. 양끝의 탭은 지우지 않고 거절한다.
 * - 양끝에서 지우는 범위가 Unicode White_Space다. Kotlin의 trim은 U+0085를 지우지 않는다.
 */
object ReviewTexts {
    const val FIELD = "reviewText"
    const val MAX_LENGTH = 200

    /** Unicode White_Space 속성을 가진 문자 전부다(Unicode 16 PropList.txt). 모두 기본 다국어 평면에 있다. */
    private fun isWhiteSpace(char: Char): Boolean = when (char.code) {
        in 0x0009..0x000D, 0x0020, 0x0085, 0x00A0, 0x1680, in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    fun normalize(value: String): String {
        if (hasForbiddenCharacter(value)) throw ApiException.invalid(FIELD, "INVALID_CHARACTER")
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFC).trim(::isWhiteSpace)
        if (normalized.isEmpty()) throw ApiException.invalid(FIELD, "BLANK")
        if (normalized.codePointCount(0, normalized.length) > MAX_LENGTH) throw ApiException.invalid(FIELD, "TOO_LONG")
        return normalized
    }

    /** 줄바꿈(LF, CR)을 뺀 제어 문자와 짝 없는 서로게이트를 찾는다. 공통 `Requests.text`와 같은 기준이다. */
    private fun hasForbiddenCharacter(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (Character.isSurrogate(value[index]) && !Character.isSupplementaryCodePoint(codePoint)) return true
            if (Character.isISOControl(codePoint) && codePoint != '\n'.code && codePoint != '\r'.code) return true
            index += Character.charCount(codePoint)
        }
        return false
    }
}

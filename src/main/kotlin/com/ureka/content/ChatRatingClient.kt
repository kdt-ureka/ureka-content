package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.REQUEST_ID_HEADER
import com.ureka.common.currentRequestId
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RecommendationClick(val contentId: UUID, val firstClickedAt: Instant)
data class RecommendationClicks(val items: List<RecommendationClick>, val nextCursor: String?)

/**
 * chat의 추천 클릭 증명을 묻는다(INT-CHAT-001, INT-CHAT-002).
 *
 * 연결부터 본문 수신까지 합쳐 2초 안에 끝나지 않으면 포기하고, 다시 시도하지 않는다.
 * JDK의 HttpClient는 연결에 실패하거나 응답 전에 연결이 끊기면 GET을 스스로 한 번 더 보낸다.
 * 이 동작은 JVM 속성으로만 끌 수 있어서, 이 클래스를 처음 읽을 때 속성을 넣는다(아래 companion의 init).
 * 시간 초과, 연결 실패, 200이 아닌 응답, 형식이 다른 응답은 모두 503이다.
 * 하나만 예외다. 목록 조회에서 커서를 보냈는데 chat이 400으로 답하면 커서가 틀린 것이라 400이다.
 */
@Component
class ChatRatingClient(
    @Value("\${ureka.content.chat-base-url:}") baseUrl: String,
    @Value("\${ureka.security.internal-token:}") private val internalToken: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val baseUrl = baseUrl.trim().trimEnd('/')
    private val json = JsonMapper.builder().build()
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build()

    fun isEligible(actorId: UUID, contentId: UUID): Boolean {
        val (status, body) = get("/internal/v1/actors/$actorId/contents/$contentId/rating-eligibility")
        val eligible = body?.takeIf { status == OK && it.isObject }?.get("eligible")
        if (eligible == null || !eligible.isBoolean) throw unavailable("rating-eligibility", status)
        return eligible.booleanValue()
    }

    fun eligibleContents(actorId: UUID, cursor: String?): RecommendationClicks {
        val query = cursor?.let { "?cursor=" + URLEncoder.encode(it, Charsets.UTF_8) }.orEmpty()
        val (status, body) = get("/internal/v1/actors/$actorId/rating-eligible-contents$query")
        if (status == BAD_REQUEST && cursor != null) throw ApiException.invalid("cursor", "INVALID_VALUE")
        return body?.takeIf { status == OK }?.let(::clicksOrNull) ?: throw unavailable("rating-eligible-contents", status)
    }

    private fun clicksOrNull(body: JsonNode): RecommendationClicks? {
        val items = body.get("items")?.takeIf { it.isArray && it.size() <= MAX_ITEMS } ?: return null
        val nextCursor = body.get("nextCursor")?.takeIf { it.isNull || it.isTextual } ?: return null
        val clicks = items.map { item ->
            val contentId = item.get("contentId")?.takeIf { it.isTextual }?.textValue()?.takeIf(CANONICAL_UUID::matches) ?: return null
            val clickedAt = item.get("firstClickedAt")?.takeIf { it.isTextual }?.textValue()
                ?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() } ?: return null
            RecommendationClick(UUID.fromString(contentId), clickedAt)
        }
        return RecommendationClicks(clicks, nextCursor.textValue())
    }

    /** 상태 코드와 본문(JSON이 아니면 null)을 돌려준다. 응답을 받지 못하면 503을 던진다. */
    private fun get(path: String): Pair<Int, JsonNode?> {
        if (baseUrl.isEmpty()) {
            log.error("chat 주소(CHAT_BASE_URL)가 비어 있어 별점 자격을 확인하지 못한다")
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
        val request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(TIMEOUT).GET()
            .header("X-Internal-Token", internalToken)
            .apply { currentRequestId()?.let { header(REQUEST_ID_HEADER, it) } }
            .build()
        val pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        val response = try {
            // 요청별 timeout은 응답 헤더까지만 본다. 본문 수신까지 2초로 묶으려고 전체를 한 번 더 기다린다.
            pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            pending.cancel(true)
            Thread.currentThread().interrupt()
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        } catch (e: Exception) {
            pending.cancel(true)
            log.warn("chat 내부 호출 실패 path={} cause={}", path.substringBefore('?'), e.toString())
            throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
        }
        return response.statusCode() to runCatching { json.readTree(response.body()) }.getOrNull()
    }

    private fun unavailable(name: String, status: Int): ApiException {
        log.warn("chat 내부 응답을 쓸 수 없다 api={} status={}", name, status)
        return ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
    }

    private companion object {
        init {
            // 시도 횟수의 상한을 1로 둔다. HttpClient가 첫 요청을 보내기 전에 넣어야 적용된다.
            // JVM 전체에 적용되며, 이 서비스에서 HttpClient를 쓰는 곳은 이 클래스뿐이다.
            System.setProperty("jdk.httpclient.redirects.retrylimit", "1")
        }

        val TIMEOUT: Duration = Duration.ofSeconds(2)
        val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        const val OK = 200
        const val BAD_REQUEST = 400
        const val MAX_ITEMS = 20
    }
}

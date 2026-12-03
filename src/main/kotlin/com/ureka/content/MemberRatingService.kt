package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.common.Actor
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.Requests
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 평가 목록과 평가 가능 목록이 함께 쓰는 작품 카드다. */
data class RatingCard(val title: String, val posterUrl: String?, val releaseDate: String?)

data class MyRating(val contentId: String, val rating: Double, val reviewText: String?, val createdAt: Instant, val updatedAt: Instant)

data class MyRatingItem(
    val contentId: String,
    val rating: Double,
    val reviewText: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val content: RatingCard,
)

data class MyRatingPage(val items: List<MyRatingItem>, val page: Int, val pageSize: Int, val totalCount: Long)
data class RatingEligibleItem(val contentId: String, val firstClickedAt: Instant, val content: RatingCard)
data class RatingEligiblePage(val items: List<RatingEligibleItem>, val nextCursor: String?)

/** 별점·한줄평 저장, 내 평가 목록, 평가할 수 있는 작품 목록이다(API-CONTENT-012~014). */
@Service
class MemberRatingService(
    private val ratings: MemberRatingRepository,
    private val chat: ChatRatingClient,
    private val clock: Clock,
    transactions: PlatformTransactionManager,
) {
    private val write = TransactionTemplate(transactions)

    /** 건수와 목록을 같은 시점의 데이터로 읽는다. */
    private val snapshot = TransactionTemplate(transactions).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    private class RatingInput(val halfSteps: Int, val reviewText: String?, val keepReviewText: Boolean)

    /**
     * 첫 저장만 chat에 추천 클릭 기록을 묻는다. chat을 부르는 동안에는 트랜잭션도 잠금도 잡지 않는다.
     * 그래서 그 사이에 작품이 지워지거나 회원이 탈퇴하거나 다른 요청이 먼저 저장할 수 있고,
     * 마지막 트랜잭션에서 회원 단위 잠금을 잡은 뒤 세 가지를 다시 확인한다.
     */
    fun save(actor: Actor, rawContentId: String, body: JsonNode): MyRating {
        val userId = member(actor)
        // 이 API는 형식이 틀린 작품 ID도 입력 오류다(Validation 기준 문서 "평가").
        val contentId = Requests.bodyId(rawContentId, "contentId")
        val input = input(body)
        if (ratings.isBlocked(userId)) throw ApiException(ErrorCode.AUTH_FORBIDDEN)
        if (!ratings.contentExists(contentId)) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        val verified = !ratings.exists(userId, contentId)
        if (verified && !chat.isEligible(actor.actorId, contentId)) throw ApiException(ErrorCode.CONTENT_RATING_NOT_ELIGIBLE)
        val stored = write.execute {
            ratings.lockMember(userId)
            if (ratings.isBlocked(userId)) throw ApiException(ErrorCode.AUTH_FORBIDDEN)
            if (!ratings.lockContent(contentId)) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
            // 있던 평가가 그 사이에 없어졌으면 첫 저장인데 자격을 확인하지 않았다. 저장하지 않고 다시 요청하게 한다.
            if (!verified && !ratings.exists(userId, contentId)) throw ApiException(ErrorCode.COMMON_SERVICE_UNAVAILABLE)
            ratings.save(userId, contentId, input.halfSteps, input.reviewText, input.keepReviewText, clock.instant())
        }!!
        return MyRating(stored.contentId.toString(), stars(stored), stored.reviewText, stored.createdAt, stored.updatedAt)
    }

    fun list(actor: Actor, rawSort: String?, rawPage: String?): MyRatingPage {
        val userId = member(actor)
        val sort = if (rawSort == null) RatingSort.CREATED_DESC
        else RatingSort.entries.firstOrNull { it.param == rawSort } ?: throw ApiException.invalid("sort", "INVALID_VALUE")
        val page = if (rawPage == null) 1
        else rawPage.takeIf(PAGE_NUMBER::matches)?.toIntOrNull() ?: throw ApiException.invalid("page", "OUT_OF_RANGE")
        return snapshot.execute {
            val items = ratings.page(userId, sort, PAGE_SIZE, (page - 1).toLong() * PAGE_SIZE).map {
                val r = it.rating
                MyRatingItem(r.contentId.toString(), stars(r), r.reviewText, r.createdAt, r.updatedAt, it.card)
            }
            MyRatingPage(items, page, PAGE_SIZE, ratings.count(userId))
        }!!
    }

    /** chat이 준 후보의 순서를 지키고, 지워진 작품과 이미 평가한 작품만 뺀다. 커서는 chat의 값을 그대로 넘긴다. */
    fun eligible(actor: Actor, cursor: String?): RatingEligiblePage {
        val userId = member(actor)
        if (cursor != null && cursor.isEmpty()) throw ApiException.invalid("cursor", "INVALID_VALUE")
        val clicks = chat.eligibleContents(actor.actorId, cursor)
        val cards = ratings.unratedCards(userId, clicks.items.map { it.contentId })
        val items = clicks.items.mapNotNull { click ->
            cards[click.contentId]?.let { RatingEligibleItem(click.contentId.toString(), click.firstClickedAt, it) }
        }
        return RatingEligiblePage(items, clicks.nextCursor)
    }

    /** 토큰이 없거나 틀리면 앞의 필터가 401로 끝낸다. 여기까지 온 비회원은 403이다. */
    private fun member(actor: Actor): UUID = actor.takeIf { it.isMember }?.id ?: throw ApiException(ErrorCode.AUTH_FORBIDDEN)

    private fun stars(rating: StoredRating): Double = rating.halfSteps / 2.0

    private fun input(body: JsonNode): RatingInput {
        if (!body.isObject) throw ApiException.invalid("body", "UNREADABLE")
        body.fieldNames().forEach { if (it !in FIELDS) throw ApiException.invalid(it, "UNKNOWN_FIELD") }
        val rating = body.get("rating") ?: throw ApiException.invalid("rating", "REQUIRED")
        if (!rating.isNumber) throw ApiException.invalid("rating", "INVALID_FORMAT")
        // 0.5 단위는 두 배 하면 정수다. 범위 밖의 큰 수와 무한대는 정수 비교에서 걸러진다.
        val doubled = rating.doubleValue() * 2
        if (doubled != Math.rint(doubled) || doubled < MIN_HALF_STEPS || doubled > MAX_HALF_STEPS) {
            throw ApiException.invalid("rating", "OUT_OF_RANGE")
        }
        val review = body.get(ReviewTexts.FIELD)
        val reviewText = when {
            review == null || review.isNull -> null
            review.isTextual -> ReviewTexts.normalize(review.textValue())
            else -> throw ApiException.invalid(ReviewTexts.FIELD, "INVALID_FORMAT")
        }
        return RatingInput(doubled.toInt(), reviewText, keepReviewText = review == null)
    }

    private companion object {
        val FIELDS = setOf("rating", ReviewTexts.FIELD)
        val PAGE_NUMBER = Regex("^[1-9][0-9]*$")
        const val PAGE_SIZE = 5
        const val MIN_HALF_STEPS = 1
        const val MAX_HALF_STEPS = 10
    }
}

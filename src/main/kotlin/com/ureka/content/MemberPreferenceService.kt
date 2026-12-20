package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.common.Actor
import com.ureka.common.ApiException
import com.ureka.common.ErrorCode
import com.ureka.common.Requests
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

data class PreferenceClick(val contentId: String, val weight: Int)
data class ClickPreference(val version: String, val clicks: List<PreferenceClick>, val ignoredContentIds: List<String>, val computedAt: String)

@Service
class MemberPreferenceService(private val events: MemberPreferenceRepository, private val clock: Clock) {
    @Transactional
    fun detailView(actor: Actor, rawContentId: String, body: JsonNode) {
        val userId = actor.takeIf { it.isMember }?.id ?: throw ApiException(ErrorCode.AUTH_FORBIDDEN)
        val contentId = Requests.bodyId(rawContentId, "contentId")
        objectFields(body, setOf("screen"))
        val screen = requiredText(body, "screen")
        if (screen !in SCREENS) throw ApiException.invalid("screen", "INVALID_VALUE")
        events.lockMember(userId)
        if (events.isBlocked(userId)) throw ApiException(ErrorCode.AUTH_FORBIDDEN)
        if (!events.lockContent(contentId)) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        events.insert(userId, UUID.randomUUID().toString(), contentId, "DETAIL_VIEW", screen, clock.instant())
    }

    @Transactional
    fun notify(rawUserId: String, body: JsonNode) {
        val userId = Requests.bodyId(rawUserId, "userId")
        objectFields(body, setOf("eventId", "contentId", "action", "screen", "occurredAt"))
        val eventId = requiredText(body, "eventId")
        if (eventId.length !in 1..128) throw ApiException.invalid("eventId", "OUT_OF_RANGE")
        val contentId = Requests.bodyId(requiredText(body, "contentId"), "contentId")
        val action = requiredText(body, "action")
        val screen = requiredText(body, "screen")
        if (action !in setOf("WATCH_CLICK", "NOT_INTERESTED")) throw ApiException.invalid("action", "INVALID_VALUE")
        if ((action == "WATCH_CLICK" && screen !in setOf("CONTENT_DETAIL", "RECOMMENDATION")) ||
            (action == "NOT_INTERESTED" && screen != "RECOMMENDATION")) throw ApiException.invalid("screen", "INVALID_VALUE")
        val occurredAt = try { Instant.parse(requiredText(body, "occurredAt")) }
        catch (_: DateTimeParseException) { throw ApiException.invalid("occurredAt", "INVALID_FORMAT") }
        events.lockMember(userId)
        if (events.isBlocked(userId) || events.eventExists(userId, eventId)) return
        if (!events.lockContent(contentId)) throw ApiException(ErrorCode.COMMON_NOT_FOUND)
        if (action == "NOT_INTERESTED") {
            events.deleteWatchClicks(userId, contentId)
            events.upsertIgnored(userId, eventId, contentId, occurredAt)
        } else if (!events.hasIgnored(userId, contentId)) {
            events.insert(userId, eventId, contentId, action, screen, occurredAt)
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun summary(rawUserId: String): ClickPreference {
        val userId = Requests.bodyId(rawUserId, "userId")
        val now = clock.instant()
        val cutoff = now.atZone(ZoneOffset.UTC).minusMonths(3).toInstant()
        return ClickPreference("click-pref-v1", events.clicks(userId, cutoff), events.ignored(userId, cutoff),
            DateTimeFormatter.ISO_INSTANT.format(now.truncatedTo(ChronoUnit.SECONDS)))
    }

    private fun objectFields(body: JsonNode, allowed: Set<String>) {
        if (!body.isObject) throw ApiException.invalid("body", "UNREADABLE")
        body.fieldNames().forEach { if (it !in allowed) throw ApiException.invalid(it, "UNKNOWN_FIELD") }
    }

    private fun requiredText(body: JsonNode, field: String): String {
        val value = body.get(field) ?: throw ApiException.invalid(field, "REQUIRED")
        if (!value.isTextual) throw ApiException.invalid(field, "INVALID_FORMAT")
        return value.textValue()
    }

    private companion object {
        val SCREENS = setOf("HOME", "SEARCH", "CONTENT_DETAIL", "RECOMMENDATION", "DISCOVER", "ARTICLE", "SHORTS", "DIRECT")
    }
}

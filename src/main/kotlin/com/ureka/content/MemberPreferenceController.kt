package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.common.Actor
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
class MemberPreferenceController(private val service: MemberPreferenceService) {
    @PostMapping("/api/content/v1/contents/{contentId}/detail-views")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun detailView(@AuthenticationPrincipal actor: Actor, @PathVariable contentId: String, @RequestBody body: JsonNode) =
        service.detailView(actor, contentId, body)

    @PostMapping("/internal/v1/users/{userId}/preference-events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun notify(@PathVariable userId: String, @RequestBody body: JsonNode) = service.notify(userId, body)

    @GetMapping("/internal/v1/users/{userId}/click-preference")
    fun summary(@PathVariable userId: String): ClickPreference = service.summary(userId)
}

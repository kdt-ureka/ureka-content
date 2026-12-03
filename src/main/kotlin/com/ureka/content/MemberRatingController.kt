package com.ureka.content

import com.fasterxml.jackson.databind.JsonNode
import com.ureka.common.Actor
import com.ureka.common.ApiResponse
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class MemberRatingController(private val service: MemberRatingService) {
    /** 본문을 JSON 그대로 받는다. reviewText를 생략한 요청과 null로 보낸 요청을 구분해야 해서다. */
    @PutMapping("/api/content/v1/contents/{contentId}/my-rating")
    fun save(@AuthenticationPrincipal actor: Actor, @PathVariable contentId: String, @RequestBody body: JsonNode) =
        ApiResponse(service.save(actor, contentId, body))

    @GetMapping("/api/content/v1/users/me/ratings")
    fun list(
        @AuthenticationPrincipal actor: Actor,
        @RequestParam(required = false) sort: String?,
        @RequestParam(required = false) page: String?,
    ) = ApiResponse(service.list(actor, sort, page))

    @GetMapping("/api/content/v1/users/me/rating-eligible-contents")
    fun eligible(@AuthenticationPrincipal actor: Actor, @RequestParam(required = false) cursor: String?) =
        ApiResponse(service.eligible(actor, cursor))
}

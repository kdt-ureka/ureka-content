package com.ureka.content

import com.ureka.common.Actor
import com.ureka.common.ApiResponse
import com.ureka.common.Requests
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

data class RecentRequest(val query: String? = null)
data class ContentResponse(val content: ContentDetail)
data class ItemsResponse<T>(val items: List<T>)

data class SubjectCleanupRequest(
    val subjectKind: String? = null,
    val subjectId: String? = null,
    /** INT-USER-001 계약 필드. content 정리는 user_id(subjectId) 기준이라 값은 사용하지 않는다. */
    val actorId: String? = null,
)

@RestController
class ContentController(private val service: ContentService) {
    @GetMapping("/api/content/v1/catalogs")
    fun catalogs() = ApiResponse(service.catalogs())

    @GetMapping("/api/content/v1/contents/{contentId}")
    fun detail(@PathVariable contentId: String) = ApiResponse(ContentResponse(service.detail(contentId)))

    @GetMapping("/api/content/v1/search")
    fun search(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ) = ApiResponse(service.search(q, type, limit, cursor))

    @GetMapping("/api/content/v1/popular-searches")
    fun popularSearches() = ApiResponse(service.popularSearches())

    @GetMapping("/api/content/v1/contents/{contentId}/similar")
    fun similar(@PathVariable contentId: String) = ApiResponse(service.similar(contentId))

    @GetMapping("/api/content/v1/top-contents")
    fun topContents() = ApiResponse(service.topContents())

    @GetMapping("/api/content/v1/people/{personId}/contents")
    fun personContents(
        @PathVariable personId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ) = ApiResponse(service.personContents(personId, limit, cursor))

    @GetMapping("/api/content/v1/users/me/recent-searches")
    fun recent(@AuthenticationPrincipal actor: Actor) = ApiResponse(ItemsResponse(service.recent(actor)))

    @PostMapping("/api/content/v1/users/me/recent-searches")
    fun addRecent(@AuthenticationPrincipal actor: Actor, @RequestBody request: RecentRequest) =
        ApiResponse(ItemsResponse(service.addRecent(actor, request.query)))

    @DeleteMapping("/api/content/v1/users/me/recent-searches/{recentSearchId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteRecent(@AuthenticationPrincipal actor: Actor, @PathVariable recentSearchId: String) = service.deleteRecent(actor, recentSearchId)

    @DeleteMapping("/api/content/v1/users/me/recent-searches")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun clearRecent(@AuthenticationPrincipal actor: Actor) = service.clearRecent(actor)

    @GetMapping("/internal/v1/contents")
    fun cards(@RequestParam contentIds: List<String>, @RequestParam(required = false) ottProviderIds: List<String>?) =
        ItemsResponse(service.cards(contentIds, ottProviderIds.orEmpty()))

    /** INT-CONTENT-006. 체류시간 Agent(ureka-agent)가 회원이 누른 인물의 이름을 얻을 때 부른다. */
    @GetMapping("/internal/v1/people")
    fun people(@RequestParam personIds: List<String>) = ItemsResponse(service.people(personIds))

    @GetMapping("/internal/v1/contents/{contentId}/watch-links/{ottProviderId}")
    fun watchLink(@PathVariable contentId: String, @PathVariable ottProviderId: String) = service.watchLink(contentId, ottProviderId)

    // 탈퇴 처리가 INT-USER-001로 옮겨 가는 동안 둘 다 받는다. 인증 서비스가 새 경로로 바뀌면 지운다.
    @DeleteMapping("/internal/v1/actors/{actorId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteActor(@PathVariable actorId: String) = service.deleteActor(Requests.pathId(actorId))

    @PutMapping("/internal/v1/subject-cleanups/{cleanupRequestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun cleanupSubject(@PathVariable cleanupRequestId: String, @RequestBody request: SubjectCleanupRequest) =
        service.cleanupSubject(cleanupRequestId, request.subjectKind, request.subjectId)
}

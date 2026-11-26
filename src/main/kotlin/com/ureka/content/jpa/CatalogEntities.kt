package com.ureka.content.jpa

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import java.io.Serializable
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * catalog 스키마를 QueryDSL로 읽기 위한 매핑이다.
 *
 * 표 구조의 기준은 이 레포의 Flyway(`src/main/resources/db/migration`)다. 하이버네이트는
 * `ddl-auto: none`으로 표를 만들지 않는다. 그래서 여기에는 쿼리가 실제로 쓰는 열만 적는다.
 * 열을 더 적어야 쓰기가 되는 게 아니다 — 이 엔티티들로는 insert를 하지 않는다.
 * 넣기(upsert)는 ON CONFLICT가 필요해서 ContentRepository의 네이티브 SQL에 남아 있다.
 */
@Entity
@Table(name = "contents", schema = "catalog")
class ContentEntity(
    @Id @Column(name = "content_id") var contentId: UUID,
    @Column(name = "title") var title: String,
    @Column(name = "original_title") var originalTitle: String,
    @Column(name = "content_type") var contentType: String,
    @Column(name = "content_type_kind") var contentTypeKind: String?,
    @Column(name = "release_year") var releaseYear: Int?,
    @Column(name = "overview") var overview: String,
    @Column(name = "initial_release_date") var initialReleaseDate: LocalDate?,
    @Column(name = "poster_path") var posterPath: String?,
    @Column(name = "backdrop_path") var backdropPath: String?,
    @Column(name = "popularity") var popularity: Double,
    @Column(name = "is_searchable") var isSearchable: Boolean,
    @Column(name = "manual_hidden") var manualHidden: Boolean,
    @Column(name = "policy_excluded") var policyExcluded: Boolean,
)

/** 상영시간과 관람등급은 영화에만 있다. TV는 행이 없어서 조인 결과가 null이 된다. */
@Entity
@Table(name = "movie_details", schema = "catalog")
class MovieDetailEntity(
    @Id @Column(name = "content_id") var contentId: UUID,
    @Column(name = "runtime_minutes") var runtimeMinutes: Short?,
    @Column(name = "certification_kr_raw") var certificationKrRaw: String?,
    @Column(name = "certification_kr_normalized") var certificationKrNormalized: String?,
)

@Entity
@Table(name = "preference_options", schema = "catalog")
class PreferenceOptionEntity(
    @Id @Column(name = "option_id") var optionId: UUID,
    @Column(name = "kind") var kind: String,
    @Column(name = "code") var code: String,
    @Column(name = "label") var label: String,
    @Column(name = "parent_option_id") var parentOptionId: UUID?,
    @Column(name = "sort_order") var sortOrder: Int,
    @Column(name = "is_active") var isActive: Boolean,
    @Column(name = "is_available") var isAvailable: Boolean,
)

class ContentGenreId(var contentId: UUID? = null, var genreId: Int? = null) : Serializable {
    override fun equals(other: Any?) =
        other is ContentGenreId && contentId == other.contentId && genreId == other.genreId

    override fun hashCode() = (contentId?.hashCode() ?: 0) * 31 + (genreId?.hashCode() ?: 0)
}

/** genre_id는 TMDB 정수 장르 코드다(ERD v1.1). 화면 선택지 UUID와의 매핑은 PreferenceOptionGenreEntity를 거친다. */
@Entity
@IdClass(ContentGenreId::class)
@Table(name = "content_genres", schema = "catalog")
class ContentGenreEntity(
    @Id @Column(name = "content_id") var contentId: UUID,
    @Id @Column(name = "genre_id") var genreId: Int,
)

class PreferenceOptionGenreId(var optionId: UUID? = null, var genreId: Int? = null) : Serializable {
    override fun equals(other: Any?) =
        other is PreferenceOptionGenreId && optionId == other.optionId && genreId == other.genreId

    override fun hashCode() = (optionId?.hashCode() ?: 0) * 31 + (genreId?.hashCode() ?: 0)
}

/** 화면 GENRE 선택지 ↔ TMDB 장르 N:M 다리. */
@Entity
@IdClass(PreferenceOptionGenreId::class)
@Table(name = "preference_option_genres", schema = "catalog")
class PreferenceOptionGenreEntity(
    @Id @Column(name = "option_id") var optionId: UUID,
    @Id @Column(name = "genre_id") var genreId: Int,
)

/** person_id는 TMDB 인물 번호다. 이름이 없는 행이 있어서 원어 이름으로 대신한다. */
@Entity
@Table(name = "people", schema = "catalog")
class PersonEntity(
    @Id @Column(name = "person_id") var personId: Long,
    @Column(name = "name") var name: String?,
    @Column(name = "original_name") var originalName: String?,
)

class ContentCreditId(var contentId: UUID? = null, var personId: Long? = null, var role: String? = null) : Serializable {
    override fun equals(other: Any?) =
        other is ContentCreditId && contentId == other.contentId && personId == other.personId && role == other.role

    override fun hashCode(): Int {
        var result = contentId?.hashCode() ?: 0
        result = result * 31 + (personId?.hashCode() ?: 0)
        return result * 31 + (role?.hashCode() ?: 0)
    }
}

/** role은 ERD 표기(cast/director/creator)다. API의 actor는 cast를 바꿔 부르는 이름이다. */
@Entity
@IdClass(ContentCreditId::class)
@Table(name = "content_credits", schema = "catalog")
class ContentCreditEntity(
    @Id @Column(name = "content_id") var contentId: UUID,
    @Id @Column(name = "person_id") var personId: Long,
    @Id @Column(name = "role") var role: String,
    @Column(name = "billing_order") var billingOrder: Short?,
)

@Entity
@Table(name = "ott_providers", schema = "catalog")
class OttProviderEntity(
    @Id @Column(name = "ott_provider_id") var ottProviderId: UUID,
    @Column(name = "code") var code: String,
    @Column(name = "name") var name: String,
    @Column(name = "is_active") var isActive: Boolean,
    @Column(name = "home_url") var homeUrl: String?,
)

class ContentOttAvailabilityId(
    var contentId: UUID? = null,
    var ottProviderId: UUID? = null,
    var region: String? = null,
    var offerType: String? = null,
) : Serializable {
    override fun equals(other: Any?) = other is ContentOttAvailabilityId &&
        contentId == other.contentId && ottProviderId == other.ottProviderId &&
        region == other.region && offerType == other.offerType

    override fun hashCode(): Int {
        var result = contentId?.hashCode() ?: 0
        result = result * 31 + (ottProviderId?.hashCode() ?: 0)
        result = result * 31 + (region?.hashCode() ?: 0)
        return result * 31 + (offerType?.hashCode() ?: 0)
    }
}

@Entity
@IdClass(ContentOttAvailabilityId::class)
@Table(name = "content_ott_availability", schema = "catalog")
class ContentOttAvailabilityEntity(
    @Id @Column(name = "content_id") var contentId: UUID,
    @Id @Column(name = "ott_provider_id") var ottProviderId: UUID,
    @Id @Column(name = "region") var region: String,
    @Id @Column(name = "offer_type") var offerType: String,
    @Column(name = "is_available") var isAvailable: Boolean,
    @Column(name = "external_url") var externalUrl: String?,
)

class SearchDailyCountId(var searchDate: LocalDate? = null, var query: String? = null) : Serializable {
    override fun equals(other: Any?) =
        other is SearchDailyCountId && searchDate == other.searchDate && query == other.query

    override fun hashCode() = (searchDate?.hashCode() ?: 0) * 31 + (query?.hashCode() ?: 0)
}

@Entity
@IdClass(SearchDailyCountId::class)
@Table(name = "search_daily_counts", schema = "catalog")
class SearchDailyCountEntity(
    @Id @Column(name = "search_date") var searchDate: LocalDate,
    @Id @Column(name = "query") var query: String,
    @Column(name = "search_count") var searchCount: Long,
)

@Entity
@Table(name = "recent_searches", schema = "catalog")
class RecentSearchEntity(
    @Id @Column(name = "recent_search_id") var recentSearchId: UUID,
    @Column(name = "user_id") var userId: UUID,
    @Column(name = "query") var query: String,
    @Column(name = "searched_at") var searchedAt: Instant,
)

class SubjectCleanupReceiptId(var subjectKind: String? = null, var subjectId: UUID? = null) : Serializable {
    override fun equals(other: Any?) =
        other is SubjectCleanupReceiptId && subjectKind == other.subjectKind && subjectId == other.subjectId

    override fun hashCode() = (subjectKind?.hashCode() ?: 0) * 31 + (subjectId?.hashCode() ?: 0)
}

@Entity
@IdClass(SubjectCleanupReceiptId::class)
@Table(name = "subject_cleanup_receipts", schema = "catalog")
class SubjectCleanupReceiptEntity(
    @Id @Column(name = "subject_kind") var subjectKind: String,
    @Id @Column(name = "subject_id") var subjectId: UUID,
    @Column(name = "cleanup_request_id") var cleanupRequestId: UUID,
    @Column(name = "status") var status: String,
    @Column(name = "blocked_at") var blockedAt: Instant,
    @Column(name = "completed_at") var completedAt: Instant?,
)

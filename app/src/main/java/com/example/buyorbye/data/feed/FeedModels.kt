package com.example.buyorbye.data.feed

import java.time.Instant

enum class FeedScope {
    Public,
    Friends
}

enum class WishCategory {
    Electronics,
    Beauty,
    Fashion,
    Home,
    Food,
    Hobby,
    Other
}

enum class WishCardVariant {
    AccentContrast,
    SoftDualTone
}

enum class VoteChoice {
    Buy,
    Bye
}

data class Wish(
    val id: String,
    val authorNickname: String,
    val scope: FeedScope,
    val category: WishCategory,
    val title: String,
    val priceMinorUnits: Long,
    val currencyCode: String,
    val commentCount: Int,
    val buyVotes: Int,
    val byeVotes: Int,
    val createdAt: Instant,
    val endsAt: Instant? = null,
    val cardVariant: WishCardVariant = WishCardVariant.AccentContrast,
    val description: String = "",
    val photoUriStrings: List<String> = emptyList(),
    val localVote: VoteChoice? = null,
    val authorUserId: String? = null,
    val aiCommentSummary: String = "",
    val aiSummaryUpdatedAt: Instant? = null
) {
    val totalVotes: Long
        get() = buyVotes.toLong() + byeVotes.toLong()
}

data class WishComment(
    val id: String,
    val wishId: String,
    val authorNickname: String,
    val content: String,
    val isOwnedByCurrentUser: Boolean = false
)

enum class FeedSortOption {
    EndingSoon,
    Newest,
    MostVotes,
    FewestVotes,
    PriceHighToLow,
    PriceLowToHigh
}

enum class PurchaseStatus {
    Voting,
    Bought,
    NotBought
}

/** A comment written by the current user, paired with the wish it belongs to (My comments screen). */
data class OwnedComment(
    val commentId: String,
    val wish: Wish,
    val content: String,
    val createdAt: Instant
)

/** A wish whose author has posted the final purchase result. */
data class PurchaseReview(
    val wishId: String,
    val productName: String,
    val status: PurchaseStatus,
    val satisfactionRating: Float,
    val review: String
)

/** Data for a user profile screen: their wishes and their posted purchase reviews. */
data class UserWishesAndReviews(
    val wishes: List<Wish>,
    val reviews: List<PurchaseReview>
)
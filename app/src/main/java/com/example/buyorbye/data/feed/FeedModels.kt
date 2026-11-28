package com.example.buyorbye.data.feed

import java.time.Instant

/**
 * Who can see a wish. Stored in Firestore `wishes.visibility` as "ALL" (Everyone) / "FRIENDS" (Followers).
 * - Everyone: every signed-in user.
 * - Followers: the author and the users who follow the author.
 */
enum class WishVisibility {
    Everyone,
    Followers
}

/**
 * Home feed tabs. Only wishes that are still open for voting appear on either tab.
 * - Following: wishes by users I follow (any visibility), excluding my own.
 * - All: every wish I can see, including my own.
 */
enum class HomeFeedTab {
    Following,
    All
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
    val visibility: WishVisibility,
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
    val aiSummaryUpdatedAt: Instant? = null,
    /** Voting while the result is pending; Bought / NotBought once the author posts the result. */
    val purchaseStatus: PurchaseStatus = PurchaseStatus.Voting,
    /**
     * False when the viewer can no longer open this wish (a Followers wish whose author they no
     * longer follow). Lists such as My votes keep showing the row, but it must not open the detail.
     */
    val isAccessible: Boolean = true,
    val isLikedByCurrentUser: Boolean = false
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
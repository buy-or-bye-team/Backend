package com.example.buyorbye.data.feed

import com.example.buyorbye.data.model.CommentDto

/*
 * Pure (Firebase-free) feed rules shared by the repositories and covered by JVM unit tests.
 */

/**
 * Sorts wishes using the same rules as the frontend `sortWishes`.
 * Wishes without an end time go last for EndingSoon; ties are broken by id for a stable order.
 */
fun sortWishes(
    wishes: List<Wish>,
    sort: FeedSortOption
): List<Wish> {
    val comparator = when (sort) {
        FeedSortOption.EndingSoon -> compareBy<Wish> { it.endsAt == null }.thenBy { it.endsAt }
        FeedSortOption.Newest -> compareByDescending<Wish> { it.createdAt }
        FeedSortOption.MostVotes -> compareByDescending<Wish> { it.totalVotes }
        FeedSortOption.FewestVotes -> compareBy<Wish> { it.totalVotes }
        FeedSortOption.PriceHighToLow -> compareByDescending<Wish> { it.priceMinorUnits }
        FeedSortOption.PriceLowToHigh -> compareBy<Wish> { it.priceMinorUnits }
    }.thenBy { it.id }

    return wishes.sortedWith(comparator)
}

/** Count changes produced by casting or switching a vote. */
data class VoteDelta(
    val buyDelta: Long,
    val byeDelta: Long,
    val isFirstVote: Boolean
) {
    val isNoOp: Boolean get() = buyDelta == 0L && byeDelta == 0L
}

/**
 * - null -> X: first vote, +1 on X.
 * - X -> Y (Y != X): switch, -1 on X and +1 on Y.
 * - X -> X: no-op.
 */
fun computeVoteDelta(previous: VoteChoice?, next: VoteChoice): VoteDelta {
    if (previous == next) return VoteDelta(buyDelta = 0L, byeDelta = 0L, isFirstVote = false)

    var buyDelta = 0L
    var byeDelta = 0L
    when (previous) {
        VoteChoice.Buy -> buyDelta -= 1L
        VoteChoice.Bye -> byeDelta -= 1L
        null -> Unit
    }
    when (next) {
        VoteChoice.Buy -> buyDelta += 1L
        VoteChoice.Bye -> byeDelta += 1L
    }
    return VoteDelta(buyDelta = buyDelta, byeDelta = byeDelta, isFirstVote = previous == null)
}

/** Applies a delta to current counts, never letting a count go below zero. */
fun applyVoteDelta(buyCount: Int, byeCount: Int, delta: VoteDelta): Pair<Int, Int> =
    (buyCount + delta.buyDelta).coerceAtLeast(0L).toInt() to
        (byeCount + delta.byeDelta).coerceAtLeast(0L).toInt()

/** Authors cannot vote on their own wishes. A blank author id (legacy data) never matches. */
fun isOwnWish(authorId: String, voterId: String): Boolean =
    authorId.isNotBlank() && authorId == voterId

/** A deadline of 0 means the wish has no end time and never closes. */
fun isVotingClosed(deadlineMillis: Long, nowMillis: Long): Boolean =
    deadlineMillis > 0L && nowMillis >= deadlineMillis

/** The author has posted the purchase result (Bought / NotBought). */
fun isResultPosted(status: PurchaseStatus): Boolean = status != PurchaseStatus.Voting

/**
 * A wish is closed once its deadline passes or its result is posted. Closed wishes accept no
 * votes or vote changes and leave the home feed. Comments follow [isResultPosted] only: they can be
 * written, edited, deleted and restored after the deadline until the result is posted.
 */
fun isWishClosed(status: PurchaseStatus, deadlineMillis: Long, nowMillis: Long): Boolean =
    isResultPosted(status) || isVotingClosed(deadlineMillis, nowMillis)

/**
 * Viewing permission, decided by a single direction: does the viewer follow the author?
 * - Everyone: any signed-in viewer.
 * - Followers: the author and the users who follow the author.
 */
fun canViewWish(
    visibility: WishVisibility,
    authorId: String,
    viewerId: String?,
    viewerFollowingIds: Set<String>
): Boolean = when (visibility) {
    WishVisibility.Everyone -> true
    WishVisibility.Followers -> !viewerId.isNullOrBlank() &&
        (authorId == viewerId || authorId in viewerFollowingIds)
}

/**
 * Home feed rule for one wish (hidden wishes are filtered separately).
 * - Only open wishes appear: closed or result-posted wishes stay on profiles and My page lists.
 * - Following: wishes by users the viewer follows, any visibility, never the viewer's own.
 * - All: every wish the viewer can see, including their own.
 */
fun isShownInHomeFeed(
    tab: HomeFeedTab,
    visibility: WishVisibility,
    authorId: String,
    status: PurchaseStatus,
    deadlineMillis: Long,
    viewerId: String?,
    viewerFollowingIds: Set<String>,
    nowMillis: Long
): Boolean {
    if (isWishClosed(status, deadlineMillis, nowMillis)) return false
    return when (tab) {
        HomeFeedTab.Following -> authorId.isNotBlank() &&
            authorId != viewerId &&
            authorId in viewerFollowingIds
        HomeFeedTab.All -> canViewWish(visibility, authorId, viewerId, viewerFollowingIds)
    }
}

/**
 * RESULT alerts go only to voters who can still open the wish when the result is posted:
 * every voter of an Everyone wish, and only the author's current followers for a Followers wish.
 * The author never receives one.
 */
fun shouldReceiveResultAlert(
    visibility: WishVisibility,
    authorId: String,
    voterId: String,
    authorFollowerIds: Set<String>
): Boolean {
    if (voterId.isBlank() || voterId == authorId) return false
    return when (visibility) {
        WishVisibility.Everyone -> true
        WishVisibility.Followers -> voterId in authorFollowerIds
    }
}

/** Points earned for a vote: only the first vote on a wish is rewarded (switching earns nothing). */
fun votePointsFor(
    delta: VoteDelta,
    hasComment: Boolean,
    voteRewardPoints: Int,
    commentBonusPoints: Int
): Int {
    if (!delta.isFirstVote) return 0
    return voteRewardPoints + if (hasComment) commentBonusPoints else 0
}

/** Whether a voter's choice matched the final result (Buy <-> BOUGHT, Bye <-> NOT_BOUGHT). */
fun isVoteMatch(choice: VoteChoice, status: PurchaseStatus): Boolean = when (status) {
    PurchaseStatus.Bought -> choice == VoteChoice.Buy
    PurchaseStatus.NotBought -> choice == VoteChoice.Bye
    PurchaseStatus.Voting -> false
}

fun buildVoteAlertMessage(actorNickname: String, choice: VoteChoice): String =
    "@${actorNickname.removePrefix("@")} voted ${choice.name} on your wish"

fun buildResultAlertMessage(authorNickname: String, wishTitle: String): String =
    "@${authorNickname.removePrefix("@")} posted the result for $wishTitle"

/** A cached summary is fresh when it exists and no comment is newer than it. */
fun isCommentSummaryFresh(
    summary: String,
    summaryUpdatedAt: Long,
    latestCommentAt: Long
): Boolean = summary.isNotBlank() && summaryUpdatedAt > 0L && summaryUpdatedAt >= latestCommentAt

/**
 * Turns comments into a summary. The default is a local stub; replace it with an
 * external AI API client later without changing FirebaseFeedRepository.
 */
fun interface CommentSummarizer {
    suspend fun summarize(wishTitle: String, comments: List<CommentDto>): String
}

object StubCommentSummarizer : CommentSummarizer {
    const val EMPTY_SUMMARY = "No comments to summarize yet."
    private const val MAX_QUOTE_LENGTH = 80

    override suspend fun summarize(wishTitle: String, comments: List<CommentDto>): String =
        buildStubSummary(comments)

    fun buildStubSummary(comments: List<CommentDto>): String {
        val visible = comments.filter { it.content.isNotBlank() }
        if (visible.isEmpty()) return EMPTY_SUMMARY

        val buyCount = visible.count { it.voteChoice.equals("BUY", ignoreCase = true) }
        val byeCount = visible.count { it.voteChoice.equals("BYE", ignoreCase = true) }
        val latest = visible.maxBy { it.createdAt }.content.trim()
        val quote = if (latest.length > MAX_QUOTE_LENGTH) {
            latest.take(MAX_QUOTE_LENGTH).trimEnd() + "..."
        } else {
            latest
        }
        val noun = if (visible.size == 1) "comment" else "comments"
        return "${visible.size} $noun (Buy $buyCount · Bye $byeCount). Latest: \"$quote\""
    }
}

/** A user's vote on one wish, as stored in users/{uid}/userVotes/{wishId}. */
data class UserVoteRecord(
    val wishId: String,
    val choice: VoteChoice,
    val votedAtMillis: Long
)

/** When the vote was last cast or switched (updatedAt is 0 until the first switch). */
fun lastVotedAtMillis(createdAt: Long, updatedAt: Long): Long = maxOf(createdAt, updatedAt)

/**
 * Orders "My votes": latest vote first (ties broken by wish id for a stable order),
 * dropping votes whose wish no longer exists.
 */
fun latestVotesFirst(records: List<UserVoteRecord>, existingWishIds: Set<String>): List<UserVoteRecord> =
    records
        .filter { it.wishId in existingWishIds }
        .sortedWith(compareByDescending<UserVoteRecord> { it.votedAtMillis }.thenBy { it.wishId })

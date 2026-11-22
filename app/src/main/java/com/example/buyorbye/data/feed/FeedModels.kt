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
    val authorUserId: String? = null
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
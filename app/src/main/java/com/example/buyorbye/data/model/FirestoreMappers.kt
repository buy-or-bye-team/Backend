package com.example.buyorbye.data.model

import com.example.buyorbye.data.feed.FeedScope
import com.example.buyorbye.data.feed.VoteChoice
import com.example.buyorbye.data.feed.Wish
import com.example.buyorbye.data.feed.WishCardVariant
import com.example.buyorbye.data.feed.WishCategory
import com.example.buyorbye.data.feed.WishComment
import com.google.firebase.firestore.DocumentSnapshot
import java.time.Instant
import kotlin.math.roundToLong

fun WishDto.toWish(
    currentUserId: String? = null,
    localVote: VoteChoice? = null
): Wish {
    return Wish(
        id = wishId,
        authorNickname = authorNickname.ifBlank { "익명" },
        scope = parseFeedScope(visibility),
        category = parseWishCategory(category),
        title = title,
        priceMinorUnits = price.roundToLong(),
        currencyCode = "KRW",
        commentCount = commentCount,
        buyVotes = buyCount,
        byeVotes = byeCount,
        createdAt = if (createdAt > 0L) Instant.ofEpochMilli(createdAt) else Instant.EPOCH,
        endsAt = if (deadlineMillis > 0L) Instant.ofEpochMilli(deadlineMillis) else null,
        cardVariant = if (isUrgent) WishCardVariant.AccentContrast else WishCardVariant.SoftDualTone,
        description = description,
        photoUriStrings = if (imageUrl.isNotBlank()) listOf(imageUrl) else emptyList(),
        localVote = localVote,
        authorUserId = authorId.ifBlank { null }
    )
}

fun Wish.toWishDto(
    authorProfileUrl: String = "",
    likedUserIds: List<String> = emptyList(),
    status: String = "VOTING",
    satisfactionRating: Float = 0f,
    purchaseReview: String = ""
): WishDto {
    return WishDto(
        wishId = id,
        authorId = authorUserId.orEmpty(),
        authorNickname = authorNickname,
        authorProfileUrl = authorProfileUrl,
        title = title,
        price = priceMinorUnits.toDouble(),
        category = category.toDtoCategory(),
        description = description,
        imageUrl = photoUriStrings.firstOrNull().orEmpty(),
        visibility = scope.toDtoVisibility(),
        isUrgent = cardVariant == WishCardVariant.AccentContrast,
        deadlineMillis = endsAt?.toEpochMilli() ?: 0L,
        buyCount = buyVotes,
        byeCount = byeVotes,
        commentCount = commentCount,
        likedUserIds = likedUserIds,
        status = status,
        satisfactionRating = satisfactionRating,
        purchaseReview = purchaseReview,
        createdAt = createdAt.toEpochMilli()
    )
}

fun DocumentSnapshot.toWishOrNull(
    currentUserId: String? = null,
    localVote: VoteChoice? = null
): Wish? {
    val dto = toObject(WishDto::class.java) ?: return null
    val resolvedId = dto.wishId.ifBlank { id }
    if (resolvedId.isBlank()) return null
    return dto.copy(wishId = resolvedId).toWish(
        currentUserId = currentUserId,
        localVote = localVote
    )
}

fun CommentDto.toWishComment(
    currentUserId: String? = null
): WishComment {
    return WishComment(
        id = commentId,
        wishId = wishId,
        authorNickname = authorNickname.ifBlank { "익명" },
        content = content,
        isOwnedByCurrentUser = currentUserId != null && authorId == currentUserId
    )
}

fun WishComment.toCommentDto(
    authorId: String,
    authorProfileUrl: String = "",
    voteChoice: VoteChoice? = null,
    createdAt: Long = System.currentTimeMillis()
): CommentDto {
    return CommentDto(
        commentId = id,
        wishId = wishId,
        authorId = authorId,
        authorNickname = authorNickname,
        authorProfileUrl = authorProfileUrl,
        voteChoice = voteChoice?.toDtoChoice().orEmpty(),
        content = content,
        createdAt = createdAt
    )
}

fun DocumentSnapshot.toWishCommentOrNull(
    defaultWishId: String? = null,
    currentUserId: String? = null
): WishComment? {
    val dto = toObject(CommentDto::class.java) ?: return null
    val resolvedCommentId = dto.commentId.ifBlank { id }
    val resolvedWishId = dto.wishId.ifBlank {
        reference.parent.parent?.id ?: defaultWishId.orEmpty()
    }
    if (resolvedCommentId.isBlank() || resolvedWishId.isBlank()) return null

    return dto.copy(
        commentId = resolvedCommentId,
        wishId = resolvedWishId
    ).toWishComment(currentUserId = currentUserId)
}

fun VoteDto.toVoteChoiceOrNull(): VoteChoice? = parseVoteChoice(choice)

fun VoteChoice.toVoteDto(
    userId: String,
    createdAt: Long = System.currentTimeMillis()
): VoteDto {
    return VoteDto(
        userId = userId,
        choice = toDtoChoice(),
        createdAt = createdAt
    )
}

private fun parseFeedScope(raw: String): FeedScope {
    return when (raw.trim().uppercase()) {
        "FRIENDS", "FRIEND", "친구" -> FeedScope.Friends
        else -> FeedScope.Public
    }
}

private fun FeedScope.toDtoVisibility(): String {
    return when (this) {
        FeedScope.Friends -> "FRIENDS"
        FeedScope.Public -> "ALL"
    }
}

private fun parseWishCategory(raw: String): WishCategory {
    return when (raw.trim().uppercase()) {
        "전자", "ELECTRONICS" -> WishCategory.Electronics
        "화장품", "뷰티", "BEAUTY" -> WishCategory.Beauty
        "옷", "패션", "FASHION" -> WishCategory.Fashion
        "인테리어", "홈", "HOME" -> WishCategory.Home
        "음식", "식품", "FOOD" -> WishCategory.Food
        "취미", "HOBBY" -> WishCategory.Hobby
        else -> WishCategory.Other
    }
}

private fun WishCategory.toDtoCategory(): String {
    return when (this) {
        WishCategory.Electronics -> "전자"
        WishCategory.Beauty -> "화장품"
        WishCategory.Fashion -> "옷"
        WishCategory.Home -> "인테리어"
        WishCategory.Food -> "음식"
        WishCategory.Hobby -> "취미"
        WishCategory.Other -> "그외"
    }
}

private fun parseVoteChoice(raw: String): VoteChoice? {
    return when (raw.trim().uppercase()) {
        "BUY" -> VoteChoice.Buy
        "BYE" -> VoteChoice.Bye
        else -> null
    }
}

private fun VoteChoice.toDtoChoice(): String {
    return when (this) {
        VoteChoice.Buy -> "BUY"
        VoteChoice.Bye -> "BYE"
    }
}
package com.example.buyorbye.data.model

import com.example.buyorbye.data.feed.PurchaseReview
import com.example.buyorbye.data.feed.PurchaseStatus
import com.example.buyorbye.data.feed.VoteChoice
import com.example.buyorbye.data.feed.Wish
import com.example.buyorbye.data.feed.WishCardVariant
import com.example.buyorbye.data.feed.WishCategory
import com.example.buyorbye.data.feed.WishComment
import com.example.buyorbye.data.feed.WishVisibility
import com.google.firebase.firestore.DocumentSnapshot
import java.time.Instant
import kotlin.math.roundToLong

/**
 * @param isAccessible pass the result of `canViewWish` for lists that keep rows the viewer can no
 * longer open (My votes, My comments, Liked, Not interested).
 */
fun WishDto.toWish(
    currentUserId: String? = null,
    localVote: VoteChoice? = null,
    isAccessible: Boolean = true
): Wish {
    val resolvedPhotos = when {
        imageUrls.isNotEmpty() -> imageUrls.filter { it.isNotBlank() }.take(5)
        imageUrl.isNotBlank() -> listOf(imageUrl)
        else -> emptyList()
    }

    return Wish(
        id = wishId,
        authorNickname = authorNickname.ifBlank { "Anonymous" },
        visibility = parseWishVisibility(visibility),
        category = parseWishCategory(category),
        title = title,
        priceMinorUnits = price.roundToLong(),
        currencyCode = currencyCode.ifBlank { "USD" },
        commentCount = commentCount,
        buyVotes = buyCount,
        byeVotes = byeCount,
        createdAt = if (createdAt > 0L) Instant.ofEpochMilli(createdAt) else Instant.EPOCH,
        endsAt = if (deadlineMillis > 0L) Instant.ofEpochMilli(deadlineMillis) else null,
        cardVariant = if (isUrgent) WishCardVariant.AccentContrast else WishCardVariant.SoftDualTone,
        description = description,
        photoUriStrings = resolvedPhotos,
        localVote = localVote,
        authorUserId = authorId.ifBlank { null },
        aiCommentSummary = aiCommentSummary,
        aiSummaryUpdatedAt = if (aiSummaryUpdatedAt > 0L) Instant.ofEpochMilli(aiSummaryUpdatedAt) else null,
        purchaseStatus = toPurchaseStatus(),
        isAccessible = isAccessible,
        isLikedByCurrentUser = !currentUserId.isNullOrBlank() && currentUserId in likedUserIds
    )
}

fun Wish.toWishDto(
    authorProfileUrl: String = "",
    likedUserIds: List<String> = emptyList(),
    status: String = purchaseStatus.toDtoStatus(),
    satisfactionRating: Float = 0f,
    purchaseReview: String = ""
): WishDto {
    val limitedPhotos = photoUriStrings.filter { it.isNotBlank() }.take(5)

    return WishDto(
        wishId = id,
        authorId = authorUserId.orEmpty(),
        authorNickname = authorNickname,
        authorProfileUrl = authorProfileUrl,
        title = title,
        price = priceMinorUnits.toDouble(),
        currencyCode = currencyCode.ifBlank { "USD" },
        category = category.toDtoCategory(),
        description = description,
        imageUrl = limitedPhotos.firstOrNull().orEmpty(),
        imageUrls = limitedPhotos,
        visibility = visibility.toDtoVisibility(),
        isUrgent = cardVariant == WishCardVariant.AccentContrast,
        deadlineMillis = endsAt?.toEpochMilli() ?: 0L,
        buyCount = buyVotes,
        byeCount = byeVotes,
        commentCount = commentCount,
        likedUserIds = likedUserIds,
        status = status,
        satisfactionRating = satisfactionRating,
        purchaseReview = purchaseReview,
        aiCommentSummary = aiCommentSummary,
        aiSummaryUpdatedAt = aiSummaryUpdatedAt?.toEpochMilli() ?: 0L,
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
        authorNickname = authorNickname.ifBlank { "Anonymous" },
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

fun WishDto.toPurchaseStatus(): PurchaseStatus = parsePurchaseStatus(status)

/** Returns null while the wish is still in voting, so only posted results become reviews. */
fun WishDto.toPurchaseReviewOrNull(): PurchaseReview? {
    val purchaseStatus = toPurchaseStatus()
    if (purchaseStatus == PurchaseStatus.Voting) return null
    return PurchaseReview(
        wishId = wishId,
        productName = title,
        status = purchaseStatus,
        satisfactionRating = satisfactionRating,
        review = purchaseReview
    )
}

fun parsePurchaseStatus(raw: String): PurchaseStatus {
    return when (raw.trim().uppercase()) {
        "BOUGHT" -> PurchaseStatus.Bought
        "NOT_BOUGHT" -> PurchaseStatus.NotBought
        else -> PurchaseStatus.Voting
    }
}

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

/** "FRIENDS" is the stored value for Followers wishes (kept to avoid a data migration). */
fun parseWishVisibility(raw: String): WishVisibility {
    return when (raw.trim().uppercase()) {
        "FRIENDS", "FRIEND", "FOLLOWERS", "친구" -> WishVisibility.Followers
        else -> WishVisibility.Everyone
    }
}

fun WishVisibility.toDtoVisibility(): String {
    return when (this) {
        WishVisibility.Followers -> "FRIENDS"
        WishVisibility.Everyone -> "ALL"
    }
}

fun PurchaseStatus.toDtoStatus(): String {
    return when (this) {
        PurchaseStatus.Voting -> "VOTING"
        PurchaseStatus.Bought -> "BOUGHT"
        PurchaseStatus.NotBought -> "NOT_BOUGHT"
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
        WishCategory.Electronics -> "Electronics"
        WishCategory.Beauty -> "Beauty"
        WishCategory.Fashion -> "Fashion"
        WishCategory.Home -> "Home"
        WishCategory.Food -> "Food"
        WishCategory.Hobby -> "Hobby"
        WishCategory.Other -> "Other"
    }
}

fun parseVoteChoice(raw: String): VoteChoice? {
    return when (raw.trim().uppercase()) {
        "BUY" -> VoteChoice.Buy
        "BYE" -> VoteChoice.Bye
        else -> null
    }
}

fun VoteChoice.toDtoChoice(): String {
    return when (this) {
        VoteChoice.Buy -> "BUY"
        VoteChoice.Bye -> "BYE"
    }
}
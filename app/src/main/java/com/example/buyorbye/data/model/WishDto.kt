package com.example.buyorbye.data.model

import com.google.firebase.firestore.PropertyName

data class WishDto(
    val wishId: String = "",
    val authorId: String = "",
    val authorNickname: String = "",
    val authorProfileUrl: String = "",
    val title: String = "",
    // Stored in minor units (cents), matching Wish.priceMinorUnits.
    val price: Double = 0.0,
    val currencyCode: String = "USD",
    val category: String = "Other",
    val description: String = "",
    val imageUrl: String = "",
    val imageUrls: List<String> = emptyList(),
    val visibility: String = "ALL", // "ALL" = WishVisibility.Everyone, "FRIENDS" = WishVisibility.Followers
    // Without @PropertyName, Firestore strips the "is" prefix and stores this as "urgent".
    @get:PropertyName("isUrgent")
    val isUrgent: Boolean = false,
    val deadlineMillis: Long = 0L,
    val buyCount: Int = 0,
    val byeCount: Int = 0,
    val commentCount: Int = 0,
    val likedUserIds: List<String> = emptyList(),
    val status: String = "VOTING",
    val satisfactionRating: Float = 0f,
    val purchaseReview: String = "",
    // Cached AI comment summary; aiSummaryUpdatedAt is 0 when no summary has been generated.
    val aiCommentSummary: String = "",
    val aiSummaryUpdatedAt: Long = 0L,
    // Set by the sendEndingAlerts Cloud Function once the author got the "ends in 1 hour" alert.
    val endingAlertSent: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

package com.example.buyorbye.data.model

data class WishDto(
    val wishId: String = "",
    val authorId: String = "",
    val authorNickname: String = "",
    val authorProfileUrl: String = "",
    val title: String = "",
    val price: Double = 0.0,
    val currencyCode: String = "USD",
    val category: String = "Other",
    val description: String = "",
    val imageUrl: String = "",
    val imageUrls: List<String> = emptyList(),
    val visibility: String = "ALL",
    val isUrgent: Boolean = false,
    val deadlineMillis: Long = 0L,
    val buyCount: Int = 0,
    val byeCount: Int = 0,
    val commentCount: Int = 0,
    val likedUserIds: List<String> = emptyList(),
    val status: String = "VOTING",
    val satisfactionRating: Float = 0f,
    val purchaseReview: String = "",
    val createdAt: Long = System.currentTimeMillis()
)
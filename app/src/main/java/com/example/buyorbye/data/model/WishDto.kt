package com.example.buyorbye.data.model

data class WishDto(
    val wishId: String = "",
    val authorId: String = "",
    val authorNickname: String = "",
    val authorProfileUrl: String = "",
    val title: String = "",
    val price: Double = 0.0,
    val category: String = "그외", // 전자, 옷, 화장품, 잡화, 인테리어, 그외
    val description: String = "",
    val imageUrl: String = "",
    val visibility: String = "ALL", // ALL(전체) 또는 FRIENDS(친구)
    val isUrgent: Boolean = false,
    val deadlineMillis: Long = 0L, // 마감 시간 (밀리초)
    val buyCount: Int = 0,
    val byeCount: Int = 0,
    val commentCount: Int = 0,
    val likedUserIds: List<String> = emptyList(),
    val status: String = "VOTING", // VOTING(투표중), BOUGHT(구매함), NOT_BOUGHT(안삼)
    val satisfactionRating: Float = 0f, // 1.0 ~ 5.0 별점
    val purchaseReview: String = "",
    val createdAt: Long = System.currentTimeMillis()
)
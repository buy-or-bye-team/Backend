package com.example.buyorbye.data.model

data class PointHistoryDto(
    val historyId: String = "",
    val amount: Int = 0, // 적립이면 +10, +20 / 차감이면 -30 등
    val reason: String = "", // 예: "투표 참여", "코멘트 작성", "위시리스트 등록"
    val createdAt: Long = System.currentTimeMillis()
)

data class AlertDto(
    val alertId: String = "",
    val targetUserId: String = "", // 알림을 받을 유저 UID
    val wishId: String = "",
    val wishTitle: String = "",
    val message: String = "", // 예: "투표했던 '애플워치'의 구매 결과가 등록되었습니다!"
    val resultStatus: String = "", // "BOUGHT" 또는 "NOT_BOUGHT"
    val satisfactionRating: Float = 0f,
    val isRead: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)
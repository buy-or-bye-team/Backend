package com.example.buyorbye.data.model

data class UserDto(
    val uid: String = "",
    val email: String = "",
    val nickname: String = "",
    val profileImageUrl: String = "",
    val points: Int = 100, // 가입 시 기본 포인트
    val followingIds: List<String> = emptyList(),
    val followerIds: List<String> = emptyList(),
    val fcmToken: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

/** nicknames/{nicknameKey}: reserves a nickname (case-insensitive) for a single user. */
data class NicknameDto(
    val uid: String = "",
    val nickname: String = "", // Display form as entered by the user
    val createdAt: Long = System.currentTimeMillis()
)
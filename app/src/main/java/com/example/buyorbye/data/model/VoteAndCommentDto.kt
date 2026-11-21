package com.example.buyorbye.data.model

data class VoteDto(
    val userId: String = "",
    val choice: String = "", // "BUY" 또는 "BYE"
    val createdAt: Long = System.currentTimeMillis()
)

data class CommentDto(
    val commentId: String = "",
    val wishId: String = "",
    val authorId: String = "",
    val authorNickname: String = "",
    val authorProfileUrl: String = "",
    val voteChoice: String = "", // 댓글 작성자의 투표 선택 ("BUY", "BYE", 또는 "")
    val content: String = "",
    val createdAt: Long = System.currentTimeMillis()
)
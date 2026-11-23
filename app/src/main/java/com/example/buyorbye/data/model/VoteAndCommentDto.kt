package com.example.buyorbye.data.model

data class VoteDto(
    val userId: String = "",
    val choice: String = "", // "BUY" or "BYE"
    val createdAt: Long = System.currentTimeMillis(), // Time of the first vote
    val updatedAt: Long = 0L // Time of the last Buy <-> Bye switch (0 if never switched)
)

data class CommentDto(
    val commentId: String = "",
    val wishId: String = "",
    val authorId: String = "",
    val authorNickname: String = "",
    val authorProfileUrl: String = "",
    val voteChoice: String = "", // Commenter's vote at the time of writing ("BUY", "BYE", or "")
    val content: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

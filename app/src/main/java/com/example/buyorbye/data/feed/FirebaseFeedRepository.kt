package com.example.buyorbye.data.feed

import android.net.Uri
import com.example.buyorbye.data.model.CommentDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.example.buyorbye.data.model.VoteDto
import com.example.buyorbye.data.model.WishDto
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.UUID

class FirebaseFeedRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val storage: FirebaseStorage = FirebaseStorage.getInstance()
) {
    private val usersCollection = db.collection("users")
    private val wishesCollection = db.collection("wishes")

    // 1. 위시리스트 상품 이미지 Storage 업로드 후 다운로드 URL 반환
    suspend fun uploadWishImage(userId: String, imageUri: Uri): Result<String> {
        return try {
            val fileName = "wish_images/$userId/${UUID.randomUUID()}.jpg"
            val ref = storage.reference.child(fileName)
            ref.putFile(imageUri).await()
            val downloadUrl = ref.downloadUrl.await().toString()
            Result.success(downloadUrl)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 2. 위시리스트 등록 + 포인트 차감 (트랜잭션으로 원자성 보장)
    suspend fun createWishWithPointDeduction(
        wish: WishDto,
        pointCost: Int = 30
    ): Result<String> {
        return try {
            val newWishRef = wishesCollection.document()
            val userRef = usersCollection.document(wish.authorId)
            val historyRef = userRef.collection("pointHistory").document()

            db.runTransaction { transaction ->
                val userSnapshot = transaction.get(userRef)
                val userDto = userSnapshot.toObject(UserDto::class.java)
                    ?: throw IllegalStateException("사용자 정보를 찾을 수 없습니다.")

                if (userDto.points < pointCost) {
                    throw IllegalStateException("포인트가 부족합니다. (보유: ${userDto.points}P, 필요: ${pointCost}P)")
                }

                val wishToSave = wish.copy(
                    wishId = newWishRef.id,
                    createdAt = System.currentTimeMillis()
                )

                val historyDto = PointHistoryDto(
                    historyId = historyRef.id,
                    amount = -pointCost,
                    reason = "위시리스트 등록 (${wish.title})"
                )

                transaction.update(userRef, "points", FieldValue.increment(-pointCost.toLong()))
                transaction.set(newWishRef, wishToSave)
                transaction.set(historyRef, historyDto)
            }.await()

            Result.success(newWishRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 3. 피드 실시간 조회 (카테고리 필터링 + 정렬)
    fun observeWishes(
        category: String? = null,
        sortByPopular: Boolean = false
    ): Flow<List<WishDto>> = callbackFlow {
        var query: Query = wishesCollection

        if (!category.isNullOrBlank() && category != "전체") {
            query = query.whereEqualTo("category", category)
        }

        query = if (sortByPopular) {
            query.orderBy("buyCount", Query.Direction.DESCENDING)
        } else {
            query.orderBy("createdAt", Query.Direction.DESCENDING)
        }

        val listener = query.addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            val list = snapshot?.documents?.mapNotNull { it.toObject(WishDto::class.java) }.orEmpty()
            trySend(list)
        }

        awaitClose { listener.remove() }
    }

    // 4. 좋아요 토글
    suspend fun toggleLikeWish(wishId: String, userId: String): Result<Boolean> {
        return try {
            val wishRef = wishesCollection.document(wishId)
            var isLikedNow = false

            db.runTransaction { transaction ->
                val snapshot = transaction.get(wishRef)
                val wish = snapshot.toObject(WishDto::class.java)
                    ?: throw IllegalStateException("위시리스트를 찾을 수 없습니다.")

                val currentLikes = wish.likedUserIds.toMutableList()
                if (currentLikes.contains(userId)) {
                    currentLikes.remove(userId)
                    isLikedNow = false
                } else {
                    currentLikes.add(userId)
                    isLikedNow = true
                }

                transaction.update(wishRef, "likedUserIds", currentLikes)
            }.await()

            Result.success(isLikedNow)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 5. 살/말 투표 + 코멘트(선택) + 포인트 차등 적립 (중복 투표 방지 트랜잭션)
    suspend fun submitVoteAndComment(
        wishId: String,
        voterId: String,
        voterNickname: String,
        voterProfileUrl: String,
        choice: String, // "BUY" 또는 "BYE"
        commentText: String = "",
        voteRewardPoints: Int = 10,
        commentBonusPoints: Int = 10
    ): Result<Int> {
        return try {
            require(choice == "BUY" || choice == "BYE") { "투표 선택값은 BUY 또는 BYE여야 합니다." }

            val wishRef = wishesCollection.document(wishId)
            val voteRef = wishRef.collection("votes").document(voterId)
            val voterRef = usersCollection.document(voterId)
            val historyRef = voterRef.collection("pointHistory").document()

            val hasComment = commentText.isNotBlank()
            val totalEarnedPoints = if (hasComment) {
                voteRewardPoints + commentBonusPoints
            } else {
                voteRewardPoints
            }

            db.runTransaction { transaction ->
                val existingVote = transaction.get(voteRef)
                if (existingVote.exists()) {
                    throw IllegalStateException("이미 이 위시리스트에 투표하셨습니다.")
                }

                val wishSnapshot = transaction.get(wishRef)
                if (!wishSnapshot.exists()) {
                    throw IllegalStateException("위시리스트가 존재하지 않습니다.")
                }

                val voteDto = VoteDto(
                    userId = voterId,
                    choice = choice
                )
                transaction.set(voteRef, voteDto)

                if (choice == "BUY") {
                    transaction.update(wishRef, "buyCount", FieldValue.increment(1))
                } else {
                    transaction.update(wishRef, "byeCount", FieldValue.increment(1))
                }

                if (hasComment) {
                    val commentRef = wishRef.collection("comments").document()
                    val commentDto = CommentDto(
                        commentId = commentRef.id,
                        wishId = wishId,
                        authorId = voterId,
                        authorNickname = voterNickname,
                        authorProfileUrl = voterProfileUrl,
                        voteChoice = choice,
                        content = commentText.trim()
                    )
                    transaction.set(commentRef, commentDto)
                    transaction.update(wishRef, "commentCount", FieldValue.increment(1))
                }

                val reasonText = if (hasComment) {
                    "투표 및 코멘트 참여"
                } else {
                    "투표 참여"
                }
                val historyDto = PointHistoryDto(
                    historyId = historyRef.id,
                    amount = totalEarnedPoints,
                    reason = reasonText
                )

                transaction.update(voterRef, "points", FieldValue.increment(totalEarnedPoints.toLong()))
                transaction.set(historyRef, historyDto)
            }.await()

            Result.success(totalEarnedPoints)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
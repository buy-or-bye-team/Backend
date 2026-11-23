package com.example.buyorbye.data.feed

import android.net.Uri
import com.example.buyorbye.data.model.CommentDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.example.buyorbye.data.model.VoteDto
import com.example.buyorbye.data.model.WishDto
import com.example.buyorbye.data.model.toVoteChoiceOrNull
import com.example.buyorbye.data.model.toWish
import com.example.buyorbye.data.model.toWishCommentOrNull
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await
import java.util.UUID

class FirebaseFeedRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val storage: FirebaseStorage = FirebaseStorage.getInstance()
) {
    private val usersCollection = db.collection("users")
    private val wishesCollection = db.collection("wishes")

    private data class UserVoteItem(
        val wishId: String,
        val choice: VoteChoice
    )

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

    // 3-A. 피드 원본 DTO 실시간 조회
    fun observeWishes(
        category: String? = null,
        sortByPopular: Boolean = false
    ): Flow<List<WishDto>> = callbackFlow {
        val listener = wishesCollection
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                var list = snapshot?.documents
                    ?.mapNotNull { doc ->
                        doc.toObject(WishDto::class.java)?.let { dto ->
                            if (dto.wishId.isBlank()) dto.copy(wishId = doc.id) else dto
                        }
                    }
                    .orEmpty()

                if (!category.isNullOrBlank() && category != "전체") {
                    list = list.filter { it.category == category }
                }

                if (sortByPopular) {
                    list = list.sortedByDescending { it.buyCount + it.byeCount }
                }

                trySend(list)
            }

        awaitClose { listener.remove() }
    }

    // 3-B. UI(Wish 도메인 모델)용 통합 피드 실시간 조회
    fun observeWishFeed(
        currentUserId: String?,
        scope: FeedScope? = null,
        category: WishCategory? = null,
        sortByPopular: Boolean = false
    ): Flow<List<Wish>> {
        val wishesFlow: Flow<List<WishDto>> = observeWishes(category = null, sortByPopular = false)
        val userVotesFlow: Flow<List<UserVoteItem>> = if (!currentUserId.isNullOrBlank()) {
            observeUserVotes(currentUserId)
        } else {
            flowOf<List<UserVoteItem>>(emptyList())
        }
        val hiddenIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeHiddenWishIds(currentUserId)
        } else {
            flowOf<Set<String>>(emptySet())
        }
        val followingIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeFollowingIds(currentUserId)
        } else {
            flowOf<Set<String>>(emptySet())
        }

        return combine(
            wishesFlow,
            userVotesFlow,
            hiddenIdsFlow,
            followingIdsFlow
        ) { wishDtos: List<WishDto>, voteItems: List<UserVoteItem>, hiddenIds: Set<String>, followingIds: Set<String> ->
            val votesMap = voteItems.associate { it.wishId to it.choice }

            var mapped = wishDtos
                .asSequence()
                .filter { it.wishId !in hiddenIds }
                .filter { dto ->
                    val isFriendPost = dto.visibility.equals("FRIENDS", ignoreCase = true)
                    val isAllowedFriend = !currentUserId.isNullOrBlank() &&
                            (dto.authorId == currentUserId || dto.authorId in followingIds)

                    when (scope) {
                        FeedScope.Friends -> isFriendPost && isAllowedFriend
                        FeedScope.Public -> !isFriendPost
                        null -> !isFriendPost || isAllowedFriend
                    }
                }
                .map { dto ->
                    dto.toWish(
                        currentUserId = currentUserId,
                        localVote = votesMap[dto.wishId]
                    )
                }
                .toList()

            if (category != null) {
                mapped = mapped.filter { it.category == category }
            }

            if (sortByPopular) {
                mapped.sortedByDescending { it.totalVotes }
            } else {
                mapped.sortedByDescending { it.createdAt }
            }
        }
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

    // 5. 살/말 투표 + 코멘트(선택) + 마감 체크 + 포인트 차등 적립
    suspend fun submitVoteAndComment(
        wishId: String,
        voterId: String,
        voterNickname: String,
        voterProfileUrl: String,
        choice: String,
        commentText: String = "",
        voteRewardPoints: Int = 10,
        commentBonusPoints: Int = 10
    ): Result<Int> {
        return try {
            val normalizedChoice = choice.trim().uppercase()
            require(normalizedChoice == "BUY" || normalizedChoice == "BYE") {
                "투표 선택값은 BUY 또는 BYE여야 합니다."
            }

            val wishRef = wishesCollection.document(wishId)
            val voteRef = wishRef.collection("votes").document(voterId)
            val voterRef = usersCollection.document(voterId)
            val userVoteRef = voterRef.collection("userVotes").document(wishId)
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

                val deadlineMillis = wishSnapshot.getLong("deadlineMillis") ?: 0L
                if (deadlineMillis > 0L && System.currentTimeMillis() > deadlineMillis) {
                    throw IllegalStateException("투표가 마감된 위시리스트입니다.")
                }

                val now = System.currentTimeMillis()
                val voteDto = VoteDto(
                    userId = voterId,
                    choice = normalizedChoice,
                    createdAt = now
                )
                transaction.set(voteRef, voteDto)
                transaction.set(userVoteRef, voteDto)

                if (normalizedChoice == "BUY") {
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
                        voteChoice = normalizedChoice,
                        content = commentText.trim(),
                        createdAt = now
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

    // 6. 특정 위시리스트 댓글 목록 실시간 조회
    fun observeComments(
        wishId: String,
        currentUserId: String? = null
    ): Flow<List<WishComment>> = callbackFlow {
        val listener = wishesCollection
            .document(wishId)
            .collection("comments")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val comments = snapshot?.documents
                    ?.mapNotNull { it.toWishCommentOrNull(defaultWishId = wishId, currentUserId = currentUserId) }
                    .orEmpty()
                trySend(comments)
            }

        awaitClose { listener.remove() }
    }

    // 7. 댓글 단독 작성 (commentCount 동기화)
    suspend fun addComment(
        wishId: String,
        authorId: String,
        authorNickname: String,
        authorProfileUrl: String = "",
        content: String,
        voteChoice: String = ""
    ): Result<String> {
        return try {
            val trimmed = content.trim()
            require(trimmed.isNotEmpty()) { "댓글 내용을 입력해 주세요." }

            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document()

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                if (!wishSnap.exists()) {
                    throw IllegalStateException("위시리스트가 존재하지 않습니다.")
                }

                val commentDto = CommentDto(
                    commentId = commentRef.id,
                    wishId = wishId,
                    authorId = authorId,
                    authorNickname = authorNickname,
                    authorProfileUrl = authorProfileUrl,
                    voteChoice = voteChoice,
                    content = trimmed,
                    createdAt = System.currentTimeMillis()
                )
                transaction.set(commentRef, commentDto)
                transaction.update(wishRef, "commentCount", FieldValue.increment(1))
            }.await()

            Result.success(commentRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 8. 본인 댓글 수정
    suspend fun updateComment(
        wishId: String,
        commentId: String,
        authorId: String,
        newContent: String
    ): Result<Unit> {
        return try {
            val trimmed = newContent.trim()
            require(trimmed.isNotEmpty()) { "수정할 댓글 내용을 입력해 주세요." }

            val commentRef = wishesCollection
                .document(wishId)
                .collection("comments")
                .document(commentId)

            db.runTransaction { transaction ->
                val snap = transaction.get(commentRef)
                val existing = snap.toObject(CommentDto::class.java)
                    ?: throw IllegalStateException("댓글을 찾을 수 없습니다.")

                if (existing.authorId != authorId) {
                    throw IllegalStateException("본인이 작성한 댓글만 수정할 수 있습니다.")
                }

                transaction.update(commentRef, "content", trimmed)
            }.await()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 9. 본인 댓글 삭제 (commentCount 차감 동기화)
    suspend fun deleteComment(
        wishId: String,
        commentId: String,
        authorId: String
    ): Result<Unit> {
        return try {
            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document(commentId)

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                val commentSnap = transaction.get(commentRef)
                val existing = commentSnap.toObject(CommentDto::class.java)
                    ?: throw IllegalStateException("댓글을 찾을 수 없습니다.")

                if (existing.authorId != authorId) {
                    throw IllegalStateException("본인이 작성한 댓글만 삭제할 수 있습니다.")
                }

                val currentCount = (wishSnap.getLong("commentCount") ?: 0L).toInt()
                val nextCount = (currentCount - 1).coerceAtLeast(0)

                transaction.delete(commentRef)
                if (wishSnap.exists()) {
                    transaction.update(wishRef, "commentCount", nextCount)
                }
            }.await()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 10. 본인 위시리스트 삭제
    suspend fun deleteWish(wishId: String, authorId: String): Result<Unit> {
        return try {
            val wishRef = wishesCollection.document(wishId)

            db.runTransaction { transaction ->
                val snap = transaction.get(wishRef)
                val wish = snap.toObject(WishDto::class.java)
                    ?: throw IllegalStateException("위시리스트를 찾을 수 없습니다.")

                if (wish.authorId != authorId) {
                    throw IllegalStateException("본인이 작성한 위시리스트만 삭제할 수 있습니다.")
                }

                transaction.delete(wishRef)
            }.await()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun observeUserVotes(userId: String): Flow<List<UserVoteItem>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection("userVotes")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(emptyList())
                    return@addSnapshotListener
                }
                val items = snapshot?.documents?.mapNotNull { doc ->
                    val dto = doc.toObject(VoteDto::class.java)
                    val choice = dto?.toVoteChoiceOrNull()
                    if (choice != null) {
                        UserVoteItem(wishId = doc.id, choice = choice)
                    } else {
                        null
                    }
                }.orEmpty()
                trySend(items)
            }

        awaitClose { listener.remove() }
    }

    private fun observeHiddenWishIds(userId: String): Flow<Set<String>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection("hiddenWishes")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(emptySet())
                    return@addSnapshotListener
                }
                val ids = snapshot?.documents?.map { it.id }?.toSet().orEmpty()
                trySend(ids)
            }

        awaitClose { listener.remove() }
    }

    private fun observeFollowingIds(userId: String): Flow<Set<String>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(emptySet())
                    return@addSnapshotListener
                }
                val user = snapshot?.toObject(UserDto::class.java)
                trySend(user?.followingIds?.toSet().orEmpty())
            }

        awaitClose { listener.remove() }
    }

    suspend fun voteWish(
        wishId: String,
        voterId: String,
        newChoice: VoteChoice
    ): Result<Unit> = runCatching {
        val wishRef = wishesCollection.document(wishId)
        val voteRef = wishRef.collection("votes").document(voterId)
        val userVoteRef = usersCollection.document(voterId).collection("userVotes").document(wishId)

        db.runTransaction { tx ->
            val wishSnap = tx.get(wishRef)
            require(wishSnap.exists()) { "Wish not found." }

            val voteSnap = tx.get(voteRef)
            val prevChoiceStr = if (voteSnap.exists()) voteSnap.getString("choice") else null
            val isSameChoice = prevChoiceStr != null && prevChoiceStr.equals(newChoice.name, ignoreCase = true)
            if (isSameChoice) {
                return@runTransaction
            }

            var buyDelta = 0L
            var byeDelta = 0L

            if (prevChoiceStr != null) {
                if (prevChoiceStr.equals("BUY", ignoreCase = true)) {
                    buyDelta -= 1L
                } else if (prevChoiceStr.equals("BYE", ignoreCase = true)) {
                    byeDelta -= 1L
                }
            }

            if (newChoice.name.equals("BUY", ignoreCase = true)) {
                buyDelta += 1L
            } else if (newChoice.name.equals("BYE", ignoreCase = true)) {
                byeDelta += 1L
            }

            val now = System.currentTimeMillis()
            val voteData = mapOf(
                "userId" to voterId,
                "choice" to newChoice.name.uppercase(),
                "updatedAt" to now
            )

            tx.set(voteRef, voteData)
            tx.set(userVoteRef, voteData)

            val updates = mutableMapOf<String, Any>()
            if (buyDelta != 0L) updates["buyCount"] = FieldValue.increment(buyDelta)
            if (byeDelta != 0L) updates["byeCount"] = FieldValue.increment(byeDelta)
            if (updates.isNotEmpty()) {
                tx.update(wishRef, updates)
            }
        }.await()
    }

    data class DeletedCommentSnapshot(
        val wishId: String,
        val commentId: String,
        val data: Map<String, Any?>
    )

    suspend fun restoreComment(snapshot: DeletedCommentSnapshot): Result<Unit> = runCatching {
        val wishRef = wishesCollection.document(snapshot.wishId)
        val commentRef = wishRef.collection("comments").document(snapshot.commentId)

        db.runTransaction { tx ->
            val wishSnap = tx.get(wishRef)
            require(wishSnap.exists()) { "Wish not found." }

            tx.set(commentRef, snapshot.data)
            tx.update(
                wishRef,
                "commentCount",
                FieldValue.increment(1L)
            )
        }.await()
    }
}
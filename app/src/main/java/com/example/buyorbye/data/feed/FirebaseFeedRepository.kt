package com.example.buyorbye.data.feed

import android.net.Uri
import com.example.buyorbye.data.model.AlertDto
import com.example.buyorbye.data.model.AlertType
import com.example.buyorbye.data.model.CommentDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.example.buyorbye.data.model.VoteDto
import com.example.buyorbye.data.model.WishDto
import com.example.buyorbye.data.model.parseVoteChoice
import com.example.buyorbye.data.model.toDtoChoice
import com.example.buyorbye.data.model.toPurchaseReviewOrNull
import com.example.buyorbye.data.model.toVoteChoiceOrNull
import com.example.buyorbye.data.model.toWish
import com.example.buyorbye.data.model.toWishCommentOrNull
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageMetadata
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await
import java.time.Instant
import java.util.UUID

class FirebaseFeedRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val storage: FirebaseStorage = FirebaseStorage.getInstance(),
    private val commentSummarizer: CommentSummarizer = StubCommentSummarizer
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
            // storage.rules accepts only image/* content types, so set it explicitly.
            val metadata = StorageMetadata.Builder().setContentType("image/jpeg").build()
            ref.putFile(imageUri, metadata).await()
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
                    ?: throw IllegalStateException("User profile not found.")

                if (userDto.points < pointCost) {
                    throw IllegalStateException(
                        "Not enough points. (Balance: ${userDto.points}P, required: ${pointCost}P)"
                    )
                }

                val limitedImages = wish.imageUrls.filter { it.isNotBlank() }.take(MAX_IMAGES)
                val wishToSave = wish.copy(
                    wishId = newWishRef.id,
                    imageUrls = limitedImages,
                    imageUrl = limitedImages.firstOrNull() ?: wish.imageUrl,
                    currencyCode = wish.currencyCode.ifBlank { "USD" },
                    createdAt = System.currentTimeMillis()
                )

                val historyDto = PointHistoryDto(
                    historyId = historyRef.id,
                    amount = -pointCost,
                    reason = "Wish posted (${wish.title})"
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
                    ?.mapNotNull { it.toWishDtoOrNull() }
                    .orEmpty()

                if (!category.isNullOrBlank() && !category.equals("All", ignoreCase = true)) {
                    list = list.filter { it.category.equals(category, ignoreCase = true) }
                }

                if (sortByPopular) {
                    list = list.sortedByDescending { it.buyCount + it.byeCount }
                }

                trySend(list)
            }

        awaitClose { listener.remove() }
    }

    // 3-B. UI(Wish 도메인 모델)용 통합 피드 실시간 조회 (FeedSortOption 6종 정렬 적용)
    fun observeWishFeed(
        currentUserId: String?,
        scope: FeedScope? = null,
        category: WishCategory? = null,
        sort: FeedSortOption = FeedSortOption.Newest
    ): Flow<List<Wish>> {
        val wishesFlow: Flow<List<WishDto>> = observeWishes(category = null, sortByPopular = false)
        val userVotesFlow: Flow<List<UserVoteItem>> = if (!currentUserId.isNullOrBlank()) {
            observeUserVotes(currentUserId)
        } else {
            flowOf(emptyList())
        }
        val hiddenIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeHiddenWishIds(currentUserId)
        } else {
            flowOf(emptySet())
        }
        val followingIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeFollowingIds(currentUserId)
        } else {
            flowOf(emptySet())
        }

        return combine(
            wishesFlow,
            userVotesFlow,
            hiddenIdsFlow,
            followingIdsFlow
        ) { wishDtos, voteItems, hiddenIds, followingIds ->
            val votesMap = voteItems.associate { it.wishId to it.choice }

            val mapped = wishDtos
                .asSequence()
                .filter { it.wishId !in hiddenIds }
                .filter { dto ->
                    val isFriendPost = dto.isFriendsOnly()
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
                .filter { category == null || it.category == category }
                .toList()

            sortWishes(mapped, sort)
        }
    }

    // 3-C. 위시 상세 단건 실시간 구독 (현재 사용자의 localVote 포함). 위시가 삭제되면 null.
    fun observeWishById(wishId: String, currentUserId: String?): Flow<Wish?> {
        val wishFlow: Flow<WishDto?> = callbackFlow {
            val listener = wishesCollection
                .document(wishId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        close(error)
                        return@addSnapshotListener
                    }
                    trySend(snapshot?.takeIf { it.exists() }?.toWishDtoOrNull())
                }
            awaitClose { listener.remove() }
        }
        val voteFlow: Flow<VoteChoice?> = if (!currentUserId.isNullOrBlank()) {
            observeUserVote(currentUserId, wishId)
        } else {
            flowOf(null)
        }

        return combine(wishFlow, voteFlow) { dto, vote ->
            dto?.toWish(currentUserId = currentUserId, localVote = vote)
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
                    ?: throw IllegalStateException("Wish not found.")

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

    /**
     * 5. Buy/Bye 투표(+ 선택 댓글)
     * - 최초 투표: 카운트 +1, 포인트 적립(댓글 포함 시 보너스), 작성자에게 VOTE 알림 생성
     * - Buy <-> Bye 전환: 이전 선택 -1 / 새 선택 +1, 포인트 미적립, 알림 없음
     * - 같은 선택 재투표: 카운트 변화 없음
     * - 마감(deadlineMillis) 이후: 투표 불가
     * - 작성자 본인 위시: 투표 불가
     *
     * @return 이번 호출로 적립된 포인트 (전환/동일 선택 시 0)
     */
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
            val newChoice = parseVoteChoice(choice)
                ?: throw IllegalArgumentException("Vote choice must be BUY or BYE.")

            val wishRef = wishesCollection.document(wishId)
            val voteRef = wishRef.collection("votes").document(voterId)
            val voterRef = usersCollection.document(voterId)
            val userVoteRef = voterRef.collection("userVotes").document(wishId)
            val historyRef = voterRef.collection("pointHistory").document()
            val trimmedComment = commentText.trim()
            val hasComment = trimmedComment.isNotEmpty()

            val earned = db.runTransaction { transaction ->
                // Firestore 트랜잭션은 모든 읽기를 쓰기보다 먼저 수행해야 한다.
                val wishSnapshot = transaction.get(wishRef)
                val voteSnapshot = transaction.get(voteRef)
                val voterSnapshot = transaction.get(voterRef)

                val wish = wishSnapshot.toObject(WishDto::class.java)
                    ?: throw IllegalStateException("Wish not found.")

                val now = System.currentTimeMillis()
                if (isOwnWish(wish.authorId, voterId)) {
                    throw IllegalStateException("You cannot vote on your own wish.")
                }
                if (isVotingClosed(wish.deadlineMillis, now)) {
                    throw IllegalStateException("Voting has ended for this wish.")
                }

                val previousVote = if (voteSnapshot.exists()) {
                    voteSnapshot.toObject(VoteDto::class.java)
                } else {
                    null
                }
                val delta = computeVoteDelta(previousVote?.toVoteChoiceOrNull(), newChoice)
                val earnedPoints = votePointsFor(delta, hasComment, voteRewardPoints, commentBonusPoints)
                val resolvedNickname = voterNickname
                    .ifBlank { voterSnapshot.getString("nickname").orEmpty() }
                    .ifBlank { DEFAULT_NICKNAME }

                if (!delta.isNoOp) {
                    val voteDto = VoteDto(
                        userId = voterId,
                        choice = newChoice.toDtoChoice(),
                        createdAt = previousVote?.createdAt?.takeIf { it > 0L } ?: now,
                        updatedAt = if (delta.isFirstVote) 0L else now
                    )
                    transaction.set(voteRef, voteDto)
                    transaction.set(userVoteRef, voteDto)

                    val (nextBuy, nextBye) = applyVoteDelta(wish.buyCount, wish.byeCount, delta)
                    transaction.update(
                        wishRef,
                        mapOf("buyCount" to nextBuy, "byeCount" to nextBye)
                    )
                }

                if (hasComment) {
                    val commentRef = wishRef.collection("comments").document()
                    val commentDto = CommentDto(
                        commentId = commentRef.id,
                        wishId = wishId,
                        authorId = voterId,
                        authorNickname = resolvedNickname,
                        authorProfileUrl = voterProfileUrl,
                        voteChoice = newChoice.toDtoChoice(),
                        content = trimmedComment,
                        createdAt = now
                    )
                    transaction.set(commentRef, commentDto)
                    transaction.update(wishRef, "commentCount", FieldValue.increment(1))
                }

                if (earnedPoints > 0) {
                    val historyDto = PointHistoryDto(
                        historyId = historyRef.id,
                        amount = earnedPoints,
                        reason = if (hasComment) "Voted and commented" else "Voted"
                    )
                    transaction.update(voterRef, "points", FieldValue.increment(earnedPoints.toLong()))
                    transaction.set(historyRef, historyDto)
                }

                // 최초 투표 시에만 작성자에게 VOTE 알림 (본인 글 투표는 위에서 차단됨)
                if (delta.isFirstVote && wish.authorId.isNotBlank()) {
                    val alertRef = usersCollection.document(wish.authorId).collection("alerts").document()
                    val alert = AlertDto(
                        alertId = alertRef.id,
                        targetUserId = wish.authorId,
                        type = AlertType.VOTE,
                        actorId = voterId,
                        actorNickname = resolvedNickname,
                        wishId = wishId,
                        wishTitle = wish.title,
                        message = buildVoteAlertMessage(resolvedNickname, newChoice),
                        voterChoice = newChoice.toDtoChoice(),
                        createdAt = now
                    )
                    transaction.set(alertRef, alert)
                }

                earnedPoints
            }.await()

            Result.success(earned)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 5-B. 댓글 없이 투표만 (전환 허용, 최초 1회 적립, 마감 후 불가) — submitVoteAndComment와 동일 규칙
    suspend fun voteWish(
        wishId: String,
        voterId: String,
        newChoice: VoteChoice,
        voterNickname: String = ""
    ): Result<Int> = submitVoteAndComment(
        wishId = wishId,
        voterId = voterId,
        voterNickname = voterNickname,
        voterProfileUrl = "",
        choice = newChoice.toDtoChoice()
    )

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
            require(trimmed.isNotEmpty()) { "Please enter a comment." }

            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document()

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                if (!wishSnap.exists()) {
                    throw IllegalStateException("Wish not found.")
                }

                val commentDto = CommentDto(
                    commentId = commentRef.id,
                    wishId = wishId,
                    authorId = authorId,
                    authorNickname = authorNickname.ifBlank { DEFAULT_NICKNAME },
                    authorProfileUrl = authorProfileUrl,
                    voteChoice = voteChoice.trim().uppercase(),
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

    // 8. 본인 댓글 수정 (AI 요약 캐시 무효화)
    suspend fun updateComment(
        wishId: String,
        commentId: String,
        authorId: String,
        newContent: String
    ): Result<Unit> {
        return try {
            val trimmed = newContent.trim()
            require(trimmed.isNotEmpty()) { "Please enter the updated comment." }

            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document(commentId)

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                val snap = transaction.get(commentRef)
                val existing = snap.toObject(CommentDto::class.java)
                    ?: throw IllegalStateException("Comment not found.")

                if (existing.authorId != authorId) {
                    throw IllegalStateException("You can only edit your own comments.")
                }

                transaction.update(commentRef, "content", trimmed)
                if (wishSnap.exists()) {
                    transaction.update(wishRef, "aiSummaryUpdatedAt", 0L)
                }
            }.await()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    data class DeletedCommentSnapshot(
        val wishId: String,
        val commentId: String,
        val data: Map<String, Any?>
    )

    // 9. 본인 댓글 삭제 (commentCount 차감 동기화) — Undo 복구용 스냅샷 반환
    suspend fun deleteComment(
        wishId: String,
        commentId: String,
        authorId: String
    ): Result<DeletedCommentSnapshot> {
        return try {
            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document(commentId)

            val snapshot = db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                val commentSnap = transaction.get(commentRef)
                val existing = commentSnap.toObject(CommentDto::class.java)
                    ?: throw IllegalStateException("Comment not found.")

                if (existing.authorId != authorId) {
                    throw IllegalStateException("You can only delete your own comments.")
                }

                val currentCount = (wishSnap.getLong("commentCount") ?: 0L).toInt()
                val nextCount = (currentCount - 1).coerceAtLeast(0)

                transaction.delete(commentRef)
                if (wishSnap.exists()) {
                    transaction.update(
                        wishRef,
                        mapOf("commentCount" to nextCount, "aiSummaryUpdatedAt" to 0L)
                    )
                }

                DeletedCommentSnapshot(
                    wishId = wishId,
                    commentId = commentId,
                    data = commentSnap.data.orEmpty()
                )
            }.await()

            Result.success(snapshot)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 9-B. 삭제 직후 Undo — 본인 댓글만, 이미 복구된 경우 중복 증가 없이 무시
    suspend fun restoreComment(
        snapshot: DeletedCommentSnapshot,
        requesterId: String
    ): Result<Unit> {
        return try {
            require(snapshot.data["authorId"] == requesterId) {
                "You can only restore your own comments."
            }

            val wishRef = wishesCollection.document(snapshot.wishId)
            val commentRef = wishRef.collection("comments").document(snapshot.commentId)

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                if (!wishSnap.exists()) {
                    throw IllegalStateException("Wish not found.")
                }
                val commentSnap = transaction.get(commentRef)
                if (!commentSnap.exists()) {
                    transaction.set(commentRef, snapshot.data)
                    transaction.update(
                        wishRef,
                        mapOf(
                            "commentCount" to FieldValue.increment(1L),
                            "aiSummaryUpdatedAt" to 0L
                        )
                    )
                }
                null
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
                    ?: throw IllegalStateException("Wish not found.")

                if (wish.authorId != authorId) {
                    throw IllegalStateException("You can only delete your own wishes.")
                }

                transaction.delete(wishRef)
            }.await()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 11. 숨김(Not interested) 처리한 위시 목록 — 최근 숨김 순
    suspend fun getHiddenWishes(userId: String): Result<List<Wish>> {
        return try {
            val hiddenSnapshot = usersCollection
                .document(userId)
                .collection("hiddenWishes")
                .get()
                .await()
            val orderedIds = hiddenSnapshot.documents
                .sortedByDescending { it.getLong("hiddenAt") ?: 0L }
                .map { it.id }

            val dtosById = fetchWishesByIds(orderedIds)
            val votes = fetchUserVotes(userId)
            val wishes = orderedIds.mapNotNull { id ->
                dtosById[id]?.toWish(currentUserId = userId, localVote = votes[id])
            }
            Result.success(wishes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 12. 내가 쓴 댓글 목록 (My comments) — 최신순.
     * collectionGroup("comments")의 authorId 단일 필드 인덱스(컬렉션 그룹 범위)가 필요하다.
     * 삭제된 위시에 달린 댓글은 제외한다.
     */
    suspend fun getMyComments(userId: String): Result<List<OwnedComment>> {
        return try {
            val commentSnapshot = db.collectionGroup("comments")
                .whereEqualTo("authorId", userId)
                .get()
                .await()

            val comments = commentSnapshot.documents.mapNotNull { doc ->
                val dto = doc.toObject(CommentDto::class.java) ?: return@mapNotNull null
                val wishId = dto.wishId.ifBlank { doc.reference.parent.parent?.id.orEmpty() }
                if (wishId.isBlank()) null else dto.copy(commentId = dto.commentId.ifBlank { doc.id }, wishId = wishId)
            }

            val dtosById = fetchWishesByIds(comments.map { it.wishId }.distinct())
            val votes = fetchUserVotes(userId)
            val owned = comments
                .sortedByDescending { it.createdAt }
                .mapNotNull { comment ->
                    val wishDto = dtosById[comment.wishId] ?: return@mapNotNull null
                    OwnedComment(
                        commentId = comment.commentId,
                        wish = wishDto.toWish(currentUserId = userId, localVote = votes[comment.wishId]),
                        content = comment.content,
                        createdAt = Instant.ofEpochMilli(comment.createdAt)
                    )
                }
            Result.success(owned)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 13. 특정 유저 프로필용 위시 목록 + 구매 후기 목록 (최신순).
     * 친구 공개 글은 본인 또는 해당 유저를 팔로우 중인 viewer에게만 노출한다 (피드와 동일 규칙).
     */
    suspend fun getUserWishesAndReviews(
        userId: String,
        viewerId: String?
    ): Result<UserWishesAndReviews> {
        return try {
            val wishSnapshot = wishesCollection
                .whereEqualTo("authorId", userId)
                .get()
                .await()

            val canSeeFriendsPosts = when {
                viewerId.isNullOrBlank() -> false
                viewerId == userId -> true
                else -> {
                    val viewer = usersCollection.document(viewerId).get().await()
                        .toObject(UserDto::class.java)
                    viewer?.followingIds?.contains(userId) == true
                }
            }

            val visibleDtos = wishSnapshot.documents
                .mapNotNull { it.toWishDtoOrNull() }
                .filter { canSeeFriendsPosts || !it.isFriendsOnly() }
                .sortedByDescending { it.createdAt }

            val votes = if (viewerId.isNullOrBlank()) emptyMap() else fetchUserVotes(viewerId)
            val result = UserWishesAndReviews(
                wishes = visibleDtos.map { it.toWish(currentUserId = viewerId, localVote = votes[it.wishId]) },
                reviews = visibleDtos.mapNotNull { it.toPurchaseReviewOrNull() }
            )
            Result.success(result)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 14. AI 댓글 요약 (Stub).
     * 캐시(aiCommentSummary)가 최신 댓글보다 새로우면 그대로 반환하고, 아니면 commentSummarizer로
     * 다시 생성해 Firestore에 저장한다. 외부 AI API 연동 시 CommentSummarizer 구현만 교체하면 된다.
     */
    suspend fun summarizeWishComments(
        wishId: String,
        forceRefresh: Boolean = false
    ): Result<String> {
        return try {
            val wishRef = wishesCollection.document(wishId)
            val wish = wishRef.get().await().toObject(WishDto::class.java)
                ?: throw IllegalStateException("Wish not found.")

            val comments = wishRef.collection("comments")
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .get()
                .await()
                .documents
                .mapNotNull { it.toObject(CommentDto::class.java) }
            val latestCommentAt = comments.maxOfOrNull { it.createdAt } ?: 0L

            if (!forceRefresh &&
                isCommentSummaryFresh(wish.aiCommentSummary, wish.aiSummaryUpdatedAt, latestCommentAt)
            ) {
                return Result.success(wish.aiCommentSummary)
            }

            val summary = commentSummarizer.summarize(wish.title, comments)
            wishRef.update(
                mapOf(
                    "aiCommentSummary" to summary,
                    "aiSummaryUpdatedAt" to System.currentTimeMillis()
                )
            ).await()

            Result.success(summary)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 13. 내가 투표한 위시 목록 (My votes) — 최근 투표(전환 포함)순.
     * users/{userId}/userVotes 기준이며, 삭제된 위시는 제외한다.
     */
    suspend fun getMyVotedWishes(userId: String): Result<List<Wish>> {
        return try {
            val snapshot = usersCollection.document(userId).collection("userVotes").get().await()
            val records = snapshot.documents.mapNotNull { doc ->
                val vote = doc.toObject(VoteDto::class.java) ?: return@mapNotNull null
                val choice = vote.toVoteChoiceOrNull() ?: return@mapNotNull null
                UserVoteRecord(
                    wishId = doc.id,
                    choice = choice,
                    votedAtMillis = lastVotedAtMillis(vote.createdAt, vote.updatedAt)
                )
            }

            val dtosById = fetchWishesByIds(records.map { it.wishId })
            val wishes = latestVotesFirst(records, dtosById.keys).mapNotNull { record ->
                dtosById[record.wishId]?.toWish(currentUserId = userId, localVote = record.choice)
            }
            Result.success(wishes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchWishesByIds(ids: List<String>): Map<String, WishDto> {
        if (ids.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, WishDto>()
        ids.distinct().chunked(WHERE_IN_LIMIT).forEach { chunk ->
            val snapshot = wishesCollection
                .whereIn(FieldPath.documentId(), chunk)
                .get()
                .await()
            snapshot.documents.forEach { doc ->
                doc.toWishDtoOrNull()?.let { result[it.wishId] = it }
            }
        }
        return result
    }

    private suspend fun fetchUserVotes(userId: String): Map<String, VoteChoice> {
        val snapshot = usersCollection.document(userId).collection("userVotes").get().await()
        return snapshot.documents.mapNotNull { doc ->
            doc.toObject(VoteDto::class.java)?.toVoteChoiceOrNull()?.let { doc.id to it }
        }.toMap()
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
                    doc.toObject(VoteDto::class.java)?.toVoteChoiceOrNull()?.let { choice ->
                        UserVoteItem(wishId = doc.id, choice = choice)
                    }
                }.orEmpty()
                trySend(items)
            }

        awaitClose { listener.remove() }
    }

    private fun observeUserVote(userId: String, wishId: String): Flow<VoteChoice?> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection("userVotes")
            .document(wishId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    trySend(null)
                    return@addSnapshotListener
                }
                val choice = snapshot?.takeIf { it.exists() }
                    ?.toObject(VoteDto::class.java)
                    ?.toVoteChoiceOrNull()
                trySend(choice)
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

    private fun DocumentSnapshot.toWishDtoOrNull(): WishDto? =
        toObject(WishDto::class.java)?.let { dto ->
            if (dto.wishId.isBlank()) dto.copy(wishId = id) else dto
        }

    private fun WishDto.isFriendsOnly(): Boolean = visibility.equals("FRIENDS", ignoreCase = true)

    private companion object {
        const val MAX_IMAGES = 5
        const val WHERE_IN_LIMIT = 30
        const val DEFAULT_NICKNAME = "Anonymous"
    }
}

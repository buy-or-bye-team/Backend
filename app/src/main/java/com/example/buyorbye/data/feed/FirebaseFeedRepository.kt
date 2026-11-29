package com.example.buyorbye.data.feed

import android.net.Uri
import com.example.buyorbye.data.model.AlertDto
import com.example.buyorbye.data.model.AlertType
import com.example.buyorbye.data.model.CommentDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.example.buyorbye.data.model.VoteDto
import com.example.buyorbye.data.model.WishDto
import com.example.buyorbye.data.model.parsePurchaseStatus
import com.example.buyorbye.data.model.parseVoteChoice
import com.example.buyorbye.data.model.parseWishVisibility
import com.example.buyorbye.data.model.toDtoChoice
import com.example.buyorbye.data.model.toPurchaseReviewOrNull
import com.example.buyorbye.data.model.toVoteChoiceOrNull
import com.example.buyorbye.data.model.toWish
import com.example.buyorbye.data.model.toWishCommentOrNull
import com.example.buyorbye.data.storage.imageFileExtensionFor
import com.example.buyorbye.data.storage.imageMimeTypeOf
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Transaction
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageMetadata
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await
import java.time.Instant
import java.util.UUID

class FirebaseFeedRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val storage: FirebaseStorage = FirebaseStorage.getInstance(),
    private val commentSummaryService: CommentSummaryService = CloudFunctionsCommentSummaryService()
) {
    private val usersCollection = db.collection("users")
    private val wishesCollection = db.collection("wishes")

    private data class UserVoteItem(
        val wishId: String,
        val choice: VoteChoice
    )

    // 1. 위시리스트 상품 이미지 Storage 업로드 후 다운로드 URL 반환 (JPEG·PNG·WebP 등 원본 형식 유지)
    suspend fun uploadWishImage(userId: String, imageUri: Uri): Result<String> {
        return try {
            val imageType = imageMimeTypeOf(storage.app.applicationContext.contentResolver, imageUri)
                ?: throw IllegalArgumentException(ERROR_NOT_AN_IMAGE)
            val fileName = "wish_images/$userId/${UUID.randomUUID()}.${imageFileExtensionFor(imageType)}"
            val ref = storage.reference.child(fileName)
            // storage.rules accepts only image/* content types, so set it explicitly.
            val metadata = StorageMetadata.Builder().setContentType(imageType).build()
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
                    createdAt = System.currentTimeMillis(),
                    // Only the summarizeWishComments Cloud Function writes the summary (firestore.rules).
                    aiCommentSummary = "",
                    aiSummaryUpdatedAt = 0L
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

    /**
     * 3-B. 홈 피드 실시간 조회 (FeedSortOption 6종 정렬 적용)
     * - Following 탭: 내가 팔로우한 사람의 글 (공개 범위 무관, 내 글 제외)
     * - All 탭: 내가 볼 수 있는 모든 글 (Everyone 글 + 팔로우한 사람의 Followers 글 + 내 글)
     * - 두 탭 모두 마감됐거나 구매 결과가 등록된 글, 숨긴 글, 신고한 유저의 글은 제외한다.
     * - 마감 시각이 지난 글이 1분 안에 빠지도록 주기적으로 다시 계산한다.
     */
    fun observeWishFeed(
        currentUserId: String?,
        tab: HomeFeedTab = HomeFeedTab.All,
        category: WishCategory? = null,
        sort: FeedSortOption = FeedSortOption.Newest
    ): Flow<List<Wish>> {
        val wishesFlow: Flow<List<WishDto>> = observeWishes(category = null, sortByPopular = false)
        val userVotesFlow: Flow<List<UserVoteItem>> = if (!currentUserId.isNullOrBlank()) {
            observeUserVotes(currentUserId)
        } else {
            flowOf(emptyList())
        }
        val excludedFlow: Flow<Pair<Set<String>, Set<String>>> = if (!currentUserId.isNullOrBlank()) {
            combine(
                observeIdSet(currentUserId, "hiddenWishes"),
                observeIdSet(currentUserId, "reportedUsers")
            ) { hiddenIds, reportedUserIds -> hiddenIds to reportedUserIds }
        } else {
            flowOf(emptySet<String>() to emptySet())
        }
        val followingIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeFollowingIds(currentUserId)
        } else {
            flowOf(emptySet())
        }

        return combine(
            wishesFlow,
            userVotesFlow,
            excludedFlow,
            followingIdsFlow,
            clockFlow()
        ) { wishDtos, voteItems, (hiddenIds, reportedUserIds), followingIds, nowMillis ->
            val votesMap = voteItems.associate { it.wishId to it.choice }

            val mapped = wishDtos
                .asSequence()
                .filter { it.wishId !in hiddenIds }
                .filter { !isByReportedAuthor(it.authorId, currentUserId, reportedUserIds) }
                .filter { dto ->
                    isShownInHomeFeed(
                        tab = tab,
                        visibility = parseWishVisibility(dto.visibility),
                        authorId = dto.authorId,
                        status = parsePurchaseStatus(dto.status),
                        deadlineMillis = dto.deadlineMillis,
                        viewerId = currentUserId,
                        viewerFollowingIds = followingIds,
                        nowMillis = nowMillis
                    )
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

    /**
     * 3-C. 위시 상세 단건 실시간 구독 (현재 사용자의 localVote 포함). 위시가 삭제되면 null.
     * 언팔 등으로 더 볼 수 없게 된 Followers 글이면 isAccessible = false 로 내려준다.
     */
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

        val followingIdsFlow: Flow<Set<String>> = if (!currentUserId.isNullOrBlank()) {
            observeFollowingIds(currentUserId)
        } else {
            flowOf(emptySet())
        }

        return combine(wishFlow, voteFlow, followingIdsFlow) { dto, vote, followingIds ->
            dto?.toWish(
                currentUserId = currentUserId,
                localVote = vote,
                isAccessible = dto.isViewableBy(currentUserId, followingIds)
            )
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
     * - 최초 투표: 카운트 +1, 투표 포인트 적립, 작성자에게 VOTE 알림 생성
     * - 댓글 포함 시: addComment와 같은 규칙으로 이 위시의 첫 댓글이면 댓글 포인트를 따로 적립
     *   (투표·댓글 포인트는 내역이 각각 "Voted" / "Commented"로 남는다)
     * - Buy <-> Bye 전환: 이전 선택 -1 / 새 선택 +1, 포인트 미적립, 알림 없음
     * - 같은 선택 재투표: 카운트 변화 없음
     * - 마감(deadlineMillis) 이후 또는 구매 결과 등록 후: 신규 투표·투표 변경 불가
     * - 작성자 본인 위시: 투표 불가
     * - 볼 수 없는 Followers 글(작성자를 팔로우하지 않음): 투표 불가
     *
     * @return 이번 호출로 적립된 포인트 합계 (투표 + 댓글. 첫 투표·첫 댓글이 아니면 0)
     */
    suspend fun submitVoteAndComment(
        wishId: String,
        voterId: String,
        voterNickname: String,
        voterProfileUrl: String,
        choice: String,
        commentText: String = "",
        voteRewardPoints: Int = 10,
        commentRewardPoints: Int = 10
    ): Result<Int> {
        return try {
            val newChoice = parseVoteChoice(choice)
                ?: throw IllegalArgumentException("Vote choice must be BUY or BYE.")

            val wishRef = wishesCollection.document(wishId)
            val voteRef = wishRef.collection("votes").document(voterId)
            val voterRef = usersCollection.document(voterId)
            val userVoteRef = voterRef.collection("userVotes").document(wishId)
            val commentRewardRef = voterRef.collection("commentRewards").document(wishId)
            val trimmedComment = commentText.trim()
            val hasComment = trimmedComment.isNotEmpty()
            // 트랜잭션 안에서는 쿼리를 실행할 수 없으므로 기존 댓글 여부는 미리 조회한다.
            val hasEarlierComment = hasComment && hasCommentBy(wishRef, voterId)

            val earned = db.runTransaction { transaction ->
                // Firestore 트랜잭션은 모든 읽기를 쓰기보다 먼저 수행해야 한다.
                val wishSnapshot = transaction.get(wishRef)
                val voteSnapshot = transaction.get(voteRef)
                val voterSnapshot = transaction.get(voterRef)
                val commentRewardSnapshot = if (hasComment) transaction.get(commentRewardRef) else null

                val wish = wishSnapshot.toObject(WishDto::class.java)
                    ?: throw IllegalStateException("Wish not found.")

                val now = System.currentTimeMillis()
                if (isOwnWish(wish.authorId, voterId)) {
                    throw IllegalStateException("You cannot vote on your own wish.")
                }
                val voterFollowingIds = voterSnapshot.toObject(UserDto::class.java)
                    ?.followingIds?.toSet().orEmpty()
                if (!wish.isViewableBy(voterId, voterFollowingIds)) {
                    throw IllegalStateException(ERROR_FOLLOWERS_ONLY)
                }
                if (isResultPosted(parsePurchaseStatus(wish.status))) {
                    throw IllegalStateException(ERROR_VOTE_RESULT_POSTED)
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
                val votePoints = votePointsFor(delta, voteRewardPoints)
                val commentPoints = if (hasComment) {
                    commentPointsFor(
                        wishAuthorId = wish.authorId,
                        commenterId = voterId,
                        alreadyRewarded = hasEarlierComment || commentRewardSnapshot?.exists() == true,
                        commentRewardPoints = commentRewardPoints
                    )
                } else {
                    0
                }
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
                    // Reset the AI summary cache: createdAt is device time, so it cannot be trusted to be newer.
                    transaction.update(
                        wishRef,
                        mapOf("commentCount" to FieldValue.increment(1), "aiSummaryUpdatedAt" to 0L)
                    )
                }

                transaction.awardPoints(voterRef, votePoints, REASON_VOTED)
                if (commentPoints > 0) {
                    transaction.set(commentRewardRef, commentRewardRecord(wishId, now))
                }
                transaction.awardPoints(voterRef, commentPoints, REASON_COMMENTED)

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

                votePoints + commentPoints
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

    /**
     * 7. 댓글 단독 작성 (commentCount 동기화)
     * - 이 위시에 처음 쓰는 댓글이면 포인트 적립 ("Commented"). 투표 여부·순서와 무관
     * - 댓글을 삭제하고 다시 써도, 본인 위시에 써도 적립하지 않는다 (users/{uid}/commentRewards/{wishId})
     * - 구매 결과 등록 후: 작성 불가
     * - 마감 후라도 결과 등록 전이면 작성 가능하고, 위시 작성자 본인도 작성 가능
     * - 볼 수 없는 Followers 글: 작성 불가
     */
    suspend fun addComment(
        wishId: String,
        authorId: String,
        authorNickname: String,
        authorProfileUrl: String = "",
        content: String,
        voteChoice: String = "",
        commentRewardPoints: Int = 10
    ): Result<String> {
        return try {
            val trimmed = content.trim()
            require(trimmed.isNotEmpty()) { "Please enter a comment." }

            val wishRef = wishesCollection.document(wishId)
            val commentRef = wishRef.collection("comments").document()
            val authorRef = usersCollection.document(authorId)
            val commentRewardRef = authorRef.collection("commentRewards").document(wishId)
            // 트랜잭션 안에서는 쿼리를 실행할 수 없으므로 기존 댓글 여부는 미리 조회한다.
            val hasEarlierComment = hasCommentBy(wishRef, authorId)

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                val authorSnap = transaction.get(authorRef)
                val commentRewardSnap = transaction.get(commentRewardRef)
                val wish = wishSnap.toWishDtoOrNull()
                    ?: throw IllegalStateException("Wish not found.")

                val authorFollowingIds = authorSnap.toObject(UserDto::class.java)
                    ?.followingIds?.toSet().orEmpty()
                if (!wish.isViewableBy(authorId, authorFollowingIds)) {
                    throw IllegalStateException(ERROR_FOLLOWERS_ONLY)
                }
                if (isResultPosted(parsePurchaseStatus(wish.status))) {
                    throw IllegalStateException(ERROR_COMMENT_RESULT_POSTED)
                }

                val now = System.currentTimeMillis()
                val commentDto = CommentDto(
                    commentId = commentRef.id,
                    wishId = wishId,
                    authorId = authorId,
                    authorNickname = authorNickname.ifBlank { DEFAULT_NICKNAME },
                    authorProfileUrl = authorProfileUrl,
                    voteChoice = voteChoice.trim().uppercase(),
                    content = trimmed,
                    createdAt = now
                )
                transaction.set(commentRef, commentDto)
                // Reset the AI summary cache: createdAt is device time, so it cannot be trusted to be newer.
                transaction.update(
                    wishRef,
                    mapOf("commentCount" to FieldValue.increment(1), "aiSummaryUpdatedAt" to 0L)
                )

                val commentPoints = commentPointsFor(
                    wishAuthorId = wish.authorId,
                    commenterId = authorId,
                    alreadyRewarded = hasEarlierComment || commentRewardSnap.exists(),
                    commentRewardPoints = commentRewardPoints
                )
                if (commentPoints > 0) {
                    transaction.set(commentRewardRef, commentRewardRecord(wishId, now))
                }
                transaction.awardPoints(authorRef, commentPoints, REASON_COMMENTED)
            }.await()

            Result.success(commentRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 8. 본인 댓글 수정 (AI 요약 캐시 무효화). 구매 결과 등록 후에는 불가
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
                if (wishSnap.toWishDtoOrNull()?.hasPostedResult() == true) {
                    throw IllegalStateException(ERROR_COMMENT_EDIT_RESULT_POSTED)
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

    // 9. 본인 댓글 삭제 (commentCount 차감 동기화) — Undo 복구용 스냅샷 반환. 구매 결과 등록 후에는 불가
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
                if (wishSnap.toWishDtoOrNull()?.hasPostedResult() == true) {
                    throw IllegalStateException(ERROR_COMMENT_DELETE_RESULT_POSTED)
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

    // 9-B. 삭제 직후 Undo — 본인 댓글만, 이미 복구된 경우 중복 증가 없이 무시. 구매 결과 등록 후에는 불가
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
                val wish = wishSnap.toWishDtoOrNull()
                    ?: throw IllegalStateException("Wish not found.")
                val commentSnap = transaction.get(commentRef)
                if (!commentSnap.exists() && wish.hasPostedResult()) {
                    throw IllegalStateException(ERROR_COMMENT_RESTORE_RESULT_POSTED)
                }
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

    // 11. 숨김(Not interested) 처리한 위시 목록 — 최근 숨김 순. 볼 수 없게 된 글은 isAccessible = false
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
            val followingIds = fetchFollowingIds(userId)
            val reportedUserIds = fetchReportedUserIds(userId)
            val wishes = orderedIds.mapNotNull { id ->
                dtosById[id]
                    ?.takeUnless { isByReportedAuthor(it.authorId, userId, reportedUserIds) }
                    ?.toWishFor(userId, followingIds, votes[id])
            }
            Result.success(wishes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 12. 내가 쓴 댓글 목록 (My comments) — 최신순.
     * collectionGroup("comments")의 authorId 단일 필드 인덱스(컬렉션 그룹 범위)가 필요하다.
     * 삭제된 위시에 달린 댓글은 제외한다. 볼 수 없게 된 위시의 댓글은 남기고 wish.isAccessible = false.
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
            val followingIds = fetchFollowingIds(userId)
            val owned = comments
                .sortedByDescending { it.createdAt }
                .mapNotNull { comment ->
                    val wishDto = dtosById[comment.wishId] ?: return@mapNotNull null
                    OwnedComment(
                        commentId = comment.commentId,
                        wish = wishDto.toWishFor(userId, followingIds, votes[comment.wishId]),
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
     * viewer가 신고한 유저의 프로필이면 위시·후기 모두 빈 목록이다.
     */
    suspend fun getUserWishesAndReviews(
        userId: String,
        viewerId: String?
    ): Result<UserWishesAndReviews> {
        return try {
            if (!viewerId.isNullOrBlank() &&
                isByReportedAuthor(userId, viewerId, fetchReportedUserIds(viewerId))
            ) {
                return Result.success(UserWishesAndReviews(wishes = emptyList(), reviews = emptyList()))
            }

            val wishSnapshot = wishesCollection
                .whereEqualTo("authorId", userId)
                .get()
                .await()

            val viewerFollowingIds = when {
                viewerId.isNullOrBlank() || viewerId == userId -> emptySet()
                else -> fetchFollowingIds(viewerId)
            }

            val visibleDtos = wishSnapshot.documents
                .mapNotNull { it.toWishDtoOrNull() }
                .filter { it.isViewableBy(viewerId, viewerFollowingIds) }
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
     * 14. AI 댓글 요약 (OpenAI, Cloud Function summarizeWishComments).
     * 서버가 캐시(aiCommentSummary)를 관리한다: 최신 댓글보다 새로우면 그대로 반환하고, 아니면 다시 생성해 저장한다.
     * forceRefresh는 마지막 요약 후 1분이 지나야 다시 생성한다. 실패 시 서버의 에러 메시지가 그대로 전달된다.
     */
    suspend fun summarizeWishComments(
        wishId: String,
        forceRefresh: Boolean = false
    ): Result<String> {
        return try {
            Result.success(commentSummaryService.summarize(wishId, forceRefresh))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 13. 내가 투표한 위시 목록 (My votes) — 최근 투표(전환 포함)순.
     * users/{userId}/userVotes 기준이며, 삭제된 위시는 제외한다.
     * 언팔 등으로 볼 수 없게 된 위시도 목록에 남기고 isAccessible = false 로 내려준다 (상세 이동 금지).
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

            val reportedUserIds = fetchReportedUserIds(userId)
            val dtosById = fetchWishesByIds(records.map { it.wishId })
                .filterValues { !isByReportedAuthor(it.authorId, userId, reportedUserIds) }
            val followingIds = fetchFollowingIds(userId)
            val wishes = latestVotesFirst(records, dtosById.keys).mapNotNull { record ->
                dtosById[record.wishId]?.toWishFor(userId, followingIds, record.choice)
            }
            Result.success(wishes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 15. 내가 좋아요한 위시 목록 (My page > Liked) — 위시 작성 최신순.
     * 좋아요 시각은 저장하지 않으므로 좋아요한 순서가 아니라 위시 작성 시각 기준이다.
     * 삭제된 위시는 자연히 빠지고, 볼 수 없게 된 위시는 isAccessible = false 로 내려준다.
     */
    suspend fun getLikedWishes(userId: String): Result<List<Wish>> {
        return try {
            val snapshot = wishesCollection
                .whereArrayContains("likedUserIds", userId)
                .get()
                .await()
            val votes = fetchUserVotes(userId)
            val followingIds = fetchFollowingIds(userId)
            val reportedUserIds = fetchReportedUserIds(userId)
            val wishes = snapshot.documents
                .mapNotNull { it.toWishDtoOrNull() }
                .filter { !isByReportedAuthor(it.authorId, userId, reportedUserIds) }
                .sortedWith(compareByDescending<WishDto> { it.createdAt }.thenBy { it.wishId })
                .map { it.toWishFor(userId, followingIds, votes[it.wishId]) }
            Result.success(wishes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Adds points and the matching pointHistory entry in the same transaction. No-op for 0. */
    private fun Transaction.awardPoints(userRef: DocumentReference, amount: Int, reason: String) {
        if (amount <= 0) return
        val historyRef = userRef.collection("pointHistory").document()
        update(userRef, "points", FieldValue.increment(amount.toLong()))
        set(historyRef, PointHistoryDto(historyId = historyRef.id, amount = amount, reason = reason))
    }

    /** Comments written before commentRewards existed also count as already rewarded. */
    private suspend fun hasCommentBy(wishRef: DocumentReference, userId: String): Boolean =
        !wishRef.collection("comments").whereEqualTo("authorId", userId).limit(1).get().await().isEmpty

    private fun commentRewardRecord(wishId: String, now: Long): Map<String, Any> =
        mapOf("wishId" to wishId, "rewardedAt" to now)

    private suspend fun fetchFollowingIds(userId: String): Set<String> =
        usersCollection.document(userId).get().await()
            .toObject(UserDto::class.java)
            ?.followingIds?.toSet().orEmpty()

    private suspend fun fetchReportedUserIds(userId: String): Set<String> =
        usersCollection.document(userId).collection("reportedUsers").get().await()
            .documents.map { it.id }.toSet()

    private fun WishDto.toWishFor(
        viewerId: String,
        viewerFollowingIds: Set<String>,
        localVote: VoteChoice?
    ): Wish = toWish(
        currentUserId = viewerId,
        localVote = localVote,
        isAccessible = isViewableBy(viewerId, viewerFollowingIds)
    )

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

    /** Document ids of users/{userId}/{subcollection} (hiddenWishes = wish ids, reportedUsers = user ids). */
    private fun observeIdSet(userId: String, subcollection: String): Flow<Set<String>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection(subcollection)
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

    private fun WishDto.isViewableBy(viewerId: String?, viewerFollowingIds: Set<String>): Boolean =
        canViewWish(parseWishVisibility(visibility), authorId, viewerId, viewerFollowingIds)

    private fun WishDto.hasPostedResult(): Boolean = isResultPosted(parsePurchaseStatus(status))

    /** Emits the current time now and then every minute, so deadline-based filters re-run. */
    private fun clockFlow(): Flow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(CLOCK_TICK_MILLIS)
        }
    }

    private companion object {
        const val MAX_IMAGES = 5
        const val WHERE_IN_LIMIT = 30
        const val DEFAULT_NICKNAME = "Anonymous"
        const val CLOCK_TICK_MILLIS = 60_000L

        const val REASON_VOTED = "Voted"
        const val REASON_COMMENTED = "Commented"

        const val ERROR_NOT_AN_IMAGE = "Please choose an image file."
        const val ERROR_FOLLOWERS_ONLY = "This wish is only visible to followers."
        const val ERROR_VOTE_RESULT_POSTED = "Voting is closed because the result has been posted."
        const val ERROR_COMMENT_RESULT_POSTED = "Comments are closed because the result has been posted."
        const val ERROR_COMMENT_EDIT_RESULT_POSTED = "Comments can no longer be edited after the result is posted."
        const val ERROR_COMMENT_DELETE_RESULT_POSTED = "Comments can no longer be deleted after the result is posted."
        const val ERROR_COMMENT_RESTORE_RESULT_POSTED = "Comments can no longer be restored after the result is posted."
    }
}

package com.example.buyorbye.data.social

import com.example.buyorbye.data.feed.PurchaseStatus
import com.example.buyorbye.data.feed.buildResultAlertMessage
import com.example.buyorbye.data.feed.shouldReceiveResultAlert
import com.example.buyorbye.data.model.AlertDto
import com.example.buyorbye.data.model.AlertType
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.example.buyorbye.data.model.VoteDto
import com.example.buyorbye.data.model.WishDto
import com.example.buyorbye.data.model.parsePurchaseStatus
import com.example.buyorbye.data.model.parseWishVisibility
import com.example.buyorbye.data.model.toDtoChoice
import com.example.buyorbye.data.model.toVoteChoiceOrNull
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

class FirebaseSocialRepository(
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    private val usersCollection = db.collection("users")
    private val wishesCollection = db.collection("wishes")
    private val reportsCollection = db.collection("reports")

    // 1. 팔로우 / 언팔로우 토글 (양쪽 사용자 배열 트랜잭션 동기화)
    suspend fun toggleFollow(currentUserId: String, targetUserId: String): Result<Boolean> {
        return try {
            require(currentUserId != targetUserId) { "You cannot follow yourself." }

            val currentUserRef = usersCollection.document(currentUserId)
            val targetUserRef = usersCollection.document(targetUserId)
            var isFollowingNow = false

            db.runTransaction { transaction ->
                val currentSnap = transaction.get(currentUserRef)
                val targetSnap = transaction.get(targetUserRef)

                val currentUser = currentSnap.toObject(UserDto::class.java)
                    ?: throw IllegalStateException("Current user profile not found.")
                val targetUser = targetSnap.toObject(UserDto::class.java)
                    ?: throw IllegalStateException("Target user profile not found.")

                val myFollowing = currentUser.followingIds.toMutableList()
                val theirFollowers = targetUser.followerIds.toMutableList()

                if (myFollowing.contains(targetUserId)) {
                    myFollowing.remove(targetUserId)
                    theirFollowers.remove(currentUserId)
                    isFollowingNow = false
                } else {
                    myFollowing.add(targetUserId)
                    theirFollowers.add(currentUserId)
                    isFollowingNow = true
                }

                transaction.update(currentUserRef, "followingIds", myFollowing)
                transaction.update(targetUserRef, "followerIds", theirFollowers)
            }.await()

            Result.success(isFollowingNow)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 2. ID 목록으로 사용자 프로필들 조회 (팔로잉 / 팔로워 화면용)
    suspend fun getUsersByIds(userIds: List<String>): Result<List<UserDto>> {
        return try {
            if (userIds.isEmpty()) {
                return Result.success(emptyList())
            }

            val resultList = mutableListOf<UserDto>()
            userIds.chunked(30).forEach { chunk ->
                val snapshot = usersCollection
                    .whereIn("uid", chunk)
                    .get()
                    .await()
                resultList.addAll(snapshot.documents.mapNotNull { it.toObject(UserDto::class.java) })
            }

            Result.success(resultList)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 3. 포인트 내역 실시간 조회 (최신순)
    fun observePointHistory(userId: String): Flow<List<PointHistoryDto>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection("pointHistory")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(PointHistoryDto::class.java) }
                    .orEmpty()
                trySend(list)
            }

        awaitClose { listener.remove() }
    }

    /**
     * 4. 구매 확정(BOUGHT / NOT_BOUGHT) 및 별점/후기 등록
     * - 작성자 본인만 등록 가능
     * - 마감일이 없거나 마감 전인 위시도 작성자가 원하는 시점에 등록 가능
     * - 최초 등록 시에만 보너스 포인트 적립 + RESULT 알림 생성 (이후 호출은 후기 수정, 포인트·재알림 없음)
     * - RESULT 알림은 등록 시점에 위시를 볼 수 있는 투표자에게만 보낸다
     *   (Everyone 글: 투표자 전원 / Followers 글: 작성자의 현재 팔로워인 투표자)
     * - 등록 후에는 투표·투표 변경·새 댓글이 막힌다 (FirebaseFeedRepository + Firestore 규칙)
     *
     * @return 이번 호출로 적립된 포인트 (수정 시 0)
     */
    suspend fun completePurchaseReview(
        wishId: String,
        authorId: String,
        satisfactionRating: Float,
        purchaseReview: String,
        bonusPoints: Int = 15,
        finalStatus: String = "BOUGHT"
    ): Result<Int> {
        return try {
            val normalizedStatus = finalStatus.trim().uppercase()
            require(normalizedStatus == "BOUGHT" || normalizedStatus == "NOT_BOUGHT") {
                "Final status must be BOUGHT or NOT_BOUGHT."
            }

            val wishRef = wishesCollection.document(wishId)
            val userRef = usersCollection.document(authorId)
            val historyRef = userRef.collection("pointHistory").document()

            // 트랜잭션 안에서는 쿼리를 실행할 수 없으므로 투표자 목록은 미리 조회한다.
            val voters = wishRef.collection("votes").get().await().documents.mapNotNull { doc ->
                val vote = doc.toObject(VoteDto::class.java) ?: return@mapNotNull null
                val voterId = vote.userId.ifBlank { doc.id }
                val choice = vote.toVoteChoiceOrNull() ?: return@mapNotNull null
                voterId to choice
            }

            val earned = db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                val authorSnap = transaction.get(userRef)
                val wish = wishSnap.toObject(WishDto::class.java)
                    ?: throw IllegalStateException("Wish not found.")

                if (wish.authorId != authorId) {
                    throw IllegalStateException("Only the author can post the purchase result.")
                }

                val isFirstResult = parsePurchaseStatus(wish.status) == PurchaseStatus.Voting
                val trimmedReview = purchaseReview.trim()
                val now = System.currentTimeMillis()

                transaction.update(
                    wishRef,
                    mapOf(
                        "status" to normalizedStatus,
                        "satisfactionRating" to satisfactionRating,
                        "purchaseReview" to trimmedReview
                    )
                )

                if (!isFirstResult) return@runTransaction 0

                val earnedPoints = bonusPoints.coerceAtLeast(0)
                if (earnedPoints > 0) {
                    val historyDto = PointHistoryDto(
                        historyId = historyRef.id,
                        amount = earnedPoints,
                        reason = "Purchase review bonus"
                    )
                    transaction.update(userRef, "points", FieldValue.increment(earnedPoints.toLong()))
                    transaction.set(historyRef, historyDto)
                }

                val authorNickname = wish.authorNickname.ifBlank { "Anonymous" }
                val visibility = parseWishVisibility(wish.visibility)
                val authorFollowerIds = authorSnap.toObject(UserDto::class.java)
                    ?.followerIds?.toSet().orEmpty()
                voters
                    .filter { (voterId, _) ->
                        shouldReceiveResultAlert(visibility, authorId, voterId, authorFollowerIds)
                    }
                    .forEach { (voterId, choice) ->
                        val alertRef = usersCollection.document(voterId).collection("alerts").document()
                        transaction.set(
                            alertRef,
                            AlertDto(
                                alertId = alertRef.id,
                                targetUserId = voterId,
                                type = AlertType.RESULT,
                                actorId = authorId,
                                actorNickname = authorNickname,
                                wishId = wishId,
                                wishTitle = wish.title,
                                message = buildResultAlertMessage(authorNickname, wish.title),
                                voterChoice = choice.toDtoChoice(),
                                resultStatus = normalizedStatus,
                                satisfactionRating = satisfactionRating,
                                purchaseReview = trimmedReview,
                                createdAt = now
                            )
                        )
                    }

                earnedPoints
            }.await()

            Result.success(earned)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 5. 알림 내역 실시간 조회 (users/{userId}/alerts 최신순)
    fun observeAlerts(userId: String): Flow<List<AlertDto>> = callbackFlow {
        val listener = usersCollection
            .document(userId)
            .collection("alerts")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val list = snapshot?.documents
                    ?.mapNotNull { it.toObject(AlertDto::class.java) }
                    .orEmpty()
                trySend(list)
            }

        awaitClose { listener.remove() }
    }

    // 6. 알림 읽음 처리
    suspend fun markAlertAsRead(userId: String, alertId: String): Result<Unit> {
        return try {
            usersCollection
                .document(userId)
                .collection("alerts")
                .document(alertId)
                .update("isRead", true)
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 7. 게시글 숨김 처리 (내 피드에서만 제외)
    suspend fun hideWish(userId: String, wishId: String): Result<Unit> {
        return try {
            usersCollection
                .document(userId)
                .collection("hiddenWishes")
                .document(wishId)
                .set(
                    mapOf(
                        "wishId" to wishId,
                        "hiddenAt" to System.currentTimeMillis()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 8. 게시글 숨김 해제
    suspend fun unhideWish(userId: String, wishId: String): Result<Unit> {
        return try {
            usersCollection
                .document(userId)
                .collection("hiddenWishes")
                .document(wishId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 9. 게시글/댓글 신고 접수
     * 게시글(WISH) 신고는 그 위시 작성자를 users/{reporterId}/reportedUsers 에 기록해
     * 신고자 화면에서 작성자의 모든 위시를 숨긴다 (피드·프로필·Liked·My votes).
     * 신고는 Not interested(hiddenWishes)에 넣지 않으며 되돌릴 수 없다.
     * 본인 위시는 신고할 수 없다. 댓글(COMMENT) 신고는 아무것도 숨기지 않는다.
     */
    suspend fun reportTarget(
        reporterId: String,
        targetType: String,
        targetId: String,
        wishId: String = "",
        reason: String
    ): Result<String> {
        return try {
            val trimmedReason = reason.trim()
            require(trimmedReason.isNotEmpty()) { "Please enter a reason for the report." }

            val normalizedType = targetType.trim().uppercase()
            val reportedWishId = if (normalizedType == "WISH") wishId.ifBlank { targetId } else ""
            // A deleted wish has no author left to hide; the report itself is still recorded.
            val reportedUserId = if (reportedWishId.isNotBlank()) {
                wishesCollection.document(reportedWishId).get().await().getString("authorId").orEmpty()
            } else {
                ""
            }
            if (reportedUserId == reporterId) {
                throw IllegalStateException("You cannot report your own wish.")
            }

            val now = System.currentTimeMillis()
            val reportRef = reportsCollection.document()
            val batch = db.batch()
            batch.set(
                reportRef,
                mapOf(
                    "reportId" to reportRef.id,
                    "reporterId" to reporterId,
                    "targetType" to normalizedType,
                    "targetId" to targetId,
                    "wishId" to wishId,
                    "reportedUserId" to reportedUserId,
                    "reason" to trimmedReason,
                    "status" to "PENDING",
                    "createdAt" to now
                )
            )

            if (reportedUserId.isNotBlank()) {
                val reportedUserRef = usersCollection.document(reporterId)
                    .collection("reportedUsers")
                    .document(reportedUserId)
                batch.set(reportedUserRef, mapOf("userId" to reportedUserId, "reportedAt" to now))
            }
            batch.commit().await()

            Result.success(reportRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
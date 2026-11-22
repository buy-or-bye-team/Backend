package com.example.buyorbye.data.social

import com.example.buyorbye.data.model.AlertDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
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
            require(currentUserId != targetUserId) { "자기 자신을 팔로우할 수 없습니다." }

            val currentUserRef = usersCollection.document(currentUserId)
            val targetUserRef = usersCollection.document(targetUserId)
            var isFollowingNow = false

            db.runTransaction { transaction ->
                val currentSnap = transaction.get(currentUserRef)
                val targetSnap = transaction.get(targetUserRef)

                val currentUser = currentSnap.toObject(UserDto::class.java)
                    ?: throw IllegalStateException("현재 사용자 정보를 찾을 수 없습니다.")
                val targetUser = targetSnap.toObject(UserDto::class.java)
                    ?: throw IllegalStateException("대상 사용자 정보를 찾을 수 없습니다.")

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

    // 4. 구매 확정(BOUGHT / NOT_BOUGHT) 및 별점/후기 등록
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
                "최종 상태값은 BOUGHT 또는 NOT_BOUGHT여야 합니다."
            }

            val wishRef = wishesCollection.document(wishId)
            val userRef = usersCollection.document(authorId)
            val historyRef = userRef.collection("pointHistory").document()

            db.runTransaction { transaction ->
                val wishSnap = transaction.get(wishRef)
                if (!wishSnap.exists()) {
                    throw IllegalStateException("위시리스트를 찾을 수 없습니다.")
                }

                transaction.update(
                    wishRef,
                    mapOf(
                        "status" to normalizedStatus,
                        "satisfactionRating" to satisfactionRating,
                        "purchaseReview" to purchaseReview.trim()
                    )
                )

                if (bonusPoints > 0) {
                    val historyDto = PointHistoryDto(
                        historyId = historyRef.id,
                        amount = bonusPoints,
                        reason = "구매 후기 작성 보너스"
                    )
                    transaction.update(userRef, "points", FieldValue.increment(bonusPoints.toLong()))
                    transaction.set(historyRef, historyDto)
                }
            }.await()

            Result.success(bonusPoints)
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

    // 9. 게시글/댓글 신고 접수
    suspend fun reportTarget(
        reporterId: String,
        targetType: String,
        targetId: String,
        wishId: String = "",
        reason: String
    ): Result<String> {
        return try {
            val trimmedReason = reason.trim()
            require(trimmedReason.isNotEmpty()) { "신고 사유를 입력해 주세요." }

            val reportRef = reportsCollection.document()
            reportRef.set(
                mapOf(
                    "reportId" to reportRef.id,
                    "reporterId" to reporterId,
                    "targetType" to targetType.trim().uppercase(),
                    "targetId" to targetId,
                    "wishId" to wishId,
                    "reason" to trimmedReason,
                    "status" to "PENDING",
                    "createdAt" to System.currentTimeMillis()
                )
            ).await()

            Result.success(reportRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
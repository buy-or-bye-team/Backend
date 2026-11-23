package com.example.buyorbye.data.auth

import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

class FirebaseAuthRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    private val usersCollection = db.collection("users")

    // 현재 로그인된 FirebaseUser 반환
    fun getCurrentFirebaseUser(): FirebaseUser? = auth.currentUser

    // 현재 로그인된 사용자 UID 반환
    fun getCurrentUserId(): String? = auth.currentUser?.uid

    // 1. 이메일 & 비밀번호 회원가입 + Firestore 유저 문서 및 가입 축하 포인트(100P) 생성
    suspend fun signUpWithEmail(
        email: String,
        password: String,
        nickname: String,
        profileImageUrl: String = ""
    ): Result<UserDto> {
        return try {
            val authResult = auth.createUserWithEmailAndPassword(email, password).await()
            val firebaseUser = authResult.user
                ?: return Result.failure(Exception("Could not load the user after sign up."))

            val newUser = UserDto(
                uid = firebaseUser.uid,
                email = email,
                nickname = nickname,
                profileImageUrl = profileImageUrl,
                points = 100
            )

            // Batch 작업으로 유저 문서 생성 + 가입 축하 포인트 내역 기록을 동시에 처리
            val batch = db.batch()
            val userRef = usersCollection.document(firebaseUser.uid)
            batch.set(userRef, newUser)

            val historyRef = userRef.collection("pointHistory").document()
            val welcomeHistory = PointHistoryDto(
                historyId = historyRef.id,
                amount = 100,
                reason = "Sign-up welcome bonus"
            )
            batch.set(historyRef, welcomeHistory)

            batch.commit().await()
            Result.success(newUser)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 2. 이메일 & 비밀번호 로그인
    suspend fun signInWithEmail(email: String, password: String): Result<UserDto> {
        return try {
            val authResult = auth.signInWithEmailAndPassword(email, password).await()
            val uid = authResult.user?.uid
                ?: return Result.failure(Exception("Sign in failed."))

            val userSnapshot = usersCollection.document(uid).get().await()
            val userDto = userSnapshot.toObject(UserDto::class.java)
                ?: return Result.failure(Exception("User profile not found."))

            Result.success(userDto)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 3. Google 소셜 로그인 (idToken을 받아 Firebase 인증 및 최초 로그인 시 DB 자동 등록)
    suspend fun signInWithGoogle(idToken: String): Result<UserDto> {
        return try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            val authResult = auth.signInWithCredential(credential).await()
            val firebaseUser = authResult.user
                ?: return Result.failure(Exception("Google sign in failed."))

            val userRef = usersCollection.document(firebaseUser.uid)
            val snapshot = userRef.get().await()

            val userDto = if (snapshot.exists()) {
                snapshot.toObject(UserDto::class.java)
                    ?: return Result.failure(Exception("User profile not found."))
            } else {
                // 최초 소셜 로그인 시 신규 유저 문서 + 축하 포인트 생성
                val defaultNickname = firebaseUser.displayName
                    ?: firebaseUser.email?.substringBefore("@")
                    ?: "User_${firebaseUser.uid.take(5)}"

                val newUser = UserDto(
                    uid = firebaseUser.uid,
                    email = firebaseUser.email ?: "",
                    nickname = defaultNickname,
                    profileImageUrl = firebaseUser.photoUrl?.toString() ?: "",
                    points = 100
                )

                val batch = db.batch()
                batch.set(userRef, newUser)

                val historyRef = userRef.collection("pointHistory").document()
                batch.set(
                    historyRef,
                    PointHistoryDto(
                        historyId = historyRef.id,
                        amount = 100,
                        reason = "Sign-up welcome bonus"
                    )
                )
                batch.commit().await()
                newUser
            }

            Result.success(userDto)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 4. 로그아웃
    fun signOut() {
        auth.signOut()
    }

    // 5. FCM 토큰 업데이트 (로그인 직후 호출하여 푸시 알림 수신 대상 등록)
    suspend fun updateFcmToken(token: String): Result<Unit> {
        return try {
            val uid = getCurrentUserId() ?: return Result.failure(Exception("You are not signed in."))
            usersCollection.document(uid).update("fcmToken", token).await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // 6. 내 유저 정보 실시간 감지 (포인트 변동, 팔로잉 변경 시 UI 자동 반영용)
    fun observeCurrentUser(): Flow<UserDto?> = callbackFlow {
        val uid = getCurrentUserId()
        if (uid == null) {
            trySend(null)
            close()
            return@callbackFlow
        }

        val listener = usersCollection.document(uid).addSnapshotListener { snapshot, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            trySend(snapshot?.toObject(UserDto::class.java))
        }
        awaitClose { listener.remove() }
    }

    suspend fun checkNickname(nickname: String): Result<Boolean> {
        return runCatching {
            val trimmed = nickname.trim()
            require(trimmed.length in 2..10) { "Nickname must be 2 to 10 characters." }
            val snapshot = db.collection("users")
                .whereEqualTo("nickname", trimmed)
                .limit(1)
                .get()
                .await()
            snapshot.isEmpty
        }
    }
}
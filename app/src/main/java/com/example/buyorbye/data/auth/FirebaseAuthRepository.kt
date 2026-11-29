package com.example.buyorbye.data.auth

import android.net.Uri
import android.webkit.MimeTypeMap
import com.example.buyorbye.data.model.NicknameDto
import com.example.buyorbye.data.model.PointHistoryDto
import com.example.buyorbye.data.model.UserDto
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Transaction
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.StorageReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.UUID

class FirebaseAuthRepository(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance(),
    private val storage: FirebaseStorage = FirebaseStorage.getInstance()
) {
    private val usersCollection = db.collection("users")
    private val nicknamesCollection = db.collection("nicknames")

    // 현재 로그인된 FirebaseUser 반환
    fun getCurrentFirebaseUser(): FirebaseUser? = auth.currentUser

    // 현재 로그인된 사용자 UID 반환
    fun getCurrentUserId(): String? = auth.currentUser?.uid

    /**
     * 1. 이메일 & 비밀번호 회원가입
     * users/{uid} + 가입 축하 포인트(200P) 내역 + nicknames/{key} 예약을 하나의 트랜잭션으로 생성한다.
     * profileImageUri가 있으면 Auth 계정 생성 직후 profile_images/{uid}/ 에 업로드하고 그 URL을 저장한다.
     * (Storage 규칙상 로그인 후에만 업로드할 수 있어 가입 과정 안에서 처리한다.)
     * 사진 업로드 실패 · 닉네임 선점 등으로 실패하면 방금 만든 Auth 계정과 업로드한 사진을 삭제해 롤백한다.
     * 롤백 삭제는 네트워크 오류 등으로 실패할 수 있다. 이때 남은 Auth 계정(users 문서 없음)은
     * 같은 이메일·비밀번호로 다시 가입하면 이어받아 가입을 마무리한다 (createOrResumeAuthUser).
     */
    suspend fun signUpWithEmail(
        email: String,
        password: String,
        nickname: String,
        profileImageUri: Uri? = null
    ): Result<UserDto> {
        return try {
            val trimmedNickname = nickname.trim()
            val nicknameKey = NicknamePolicy.requireKey(trimmedNickname)
            // Checked before creating the Auth account so a non-image file needs no rollback.
            val imageType = profileImageUri?.let { imageTypeOf(it) }

            // Auth 계정을 만들기 전에 한 번 확인해 불필요한 계정 생성/롤백을 줄인다.
            if (nicknamesCollection.document(nicknameKey).get().await().exists()) {
                throw IllegalStateException(NicknamePolicy.ERROR_TAKEN)
            }

            val firebaseUser = createOrResumeAuthUser(email, password)

            var uploadedImage: StorageReference? = null
            try {
                // The user picked a photo, so a failed upload fails the sign-up instead of
                // silently creating an account without it.
                val profileImageUrl = if (profileImageUri != null && imageType != null) {
                    val ref = newProfileImageRef(firebaseUser.uid, imageType)
                    uploadedImage = ref
                    uploadProfileImageOrThrow(ref, profileImageUri, imageType)
                } else {
                    ""
                }

                val newUser = UserDto(
                    uid = firebaseUser.uid,
                    email = email,
                    nickname = trimmedNickname,
                    profileImageUrl = profileImageUrl,
                    points = WELCOME_POINTS
                )

                db.runTransaction { transaction ->
                    val nicknameRef = nicknamesCollection.document(nicknameKey)
                    val owner = transaction.get(nicknameRef).getString("uid")
                    if (owner != null && owner != firebaseUser.uid) {
                        throw IllegalStateException(NicknamePolicy.ERROR_TAKEN)
                    }
                    createUserDocuments(transaction, newUser, nicknameKey)
                }.await()

                Result.success(newUser)
            } catch (e: Exception) {
                // Delete the photo first: Storage rules only let the signed-in owner delete it.
                uploadedImage?.let { ref -> runCatching { ref.delete().await() } }
                runCatching { firebaseUser.delete().await() }
                throw e
            }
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

            reserveLegacyNickname(userDto)
            Result.success(userDto)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 3. Google 소셜 로그인 (idToken을 받아 Firebase 인증 및 최초 로그인 시 DB 자동 등록)
     * 최초 로그인 시 displayName/이메일 기반 후보 중 비어 있는 닉네임을 트랜잭션 안에서 예약한다.
     */
    suspend fun signInWithGoogle(idToken: String): Result<UserDto> {
        return try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            val authResult = auth.signInWithCredential(credential).await()
            val firebaseUser = authResult.user
                ?: return Result.failure(Exception("Google sign in failed."))

            val userRef = usersCollection.document(firebaseUser.uid)
            val snapshot = userRef.get().await()

            val userDto = if (snapshot.exists()) {
                val existing = snapshot.toObject(UserDto::class.java)
                    ?: return Result.failure(Exception("User profile not found."))
                reserveLegacyNickname(existing)
                existing
            } else {
                val candidates = NicknamePolicy.defaultCandidates(
                    displayName = firebaseUser.displayName,
                    email = firebaseUser.email,
                    uid = firebaseUser.uid
                )

                db.runTransaction { transaction ->
                    val chosen = candidates.firstOrNull { candidate ->
                        val owner = transaction
                            .get(nicknamesCollection.document(NicknamePolicy.toKey(candidate)))
                            .getString("uid")
                        owner == null || owner == firebaseUser.uid
                    } ?: throw IllegalStateException("Could not assign a unique nickname. Please try again.")

                    val newUser = UserDto(
                        uid = firebaseUser.uid,
                        email = firebaseUser.email.orEmpty(),
                        nickname = chosen,
                        profileImageUrl = firebaseUser.photoUrl?.toString().orEmpty(),
                        points = WELCOME_POINTS
                    )
                    createUserDocuments(transaction, newUser, NicknamePolicy.toKey(chosen))
                    newUser
                }.await()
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

    /**
     * 7. 닉네임 사용 가능 여부 (로그인 전 회원가입 화면에서도 호출 가능)
     * nicknames/{key} 단건 조회만 사용하므로 users 컬렉션(이메일 등)을 노출하지 않는다.
     * @return true = 사용 가능, false = 이미 사용 중 (본인이 예약한 닉네임은 사용 가능으로 본다)
     */
    suspend fun checkNickname(nickname: String): Result<Boolean> {
        return try {
            val key = NicknamePolicy.requireKey(nickname)
            val owner = nicknamesCollection.document(key).get().await().getString("uid")
            Result.success(owner == null || owner == getCurrentUserId())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 8. 닉네임 변경 — 새 닉네임 예약 + 기존 예약 해제 + users 문서 갱신을 하나의 트랜잭션으로 처리.
     * 대소문자만 바꾸는 경우(같은 key)는 예약 문서를 그대로 둔다.
     */
    suspend fun updateNickname(newNickname: String): Result<String> {
        return try {
            val uid = getCurrentUserId() ?: throw IllegalStateException("You are not signed in.")
            val trimmed = newNickname.trim()
            val newKey = NicknamePolicy.requireKey(trimmed)
            val userRef = usersCollection.document(uid)
            val newNicknameRef = nicknamesCollection.document(newKey)

            db.runTransaction { transaction ->
                val user = transaction.get(userRef).toObject(UserDto::class.java)
                    ?: throw IllegalStateException("User profile not found.")
                val oldKey = NicknamePolicy.toKey(user.nickname)
                val oldNicknameRef = nicknamesCollection.document(oldKey).takeIf {
                    oldKey.isNotEmpty() && oldKey != newKey && NicknamePolicy.validate(user.nickname) == null
                }

                val newOwner = transaction.get(newNicknameRef).getString("uid")
                val oldOwner = oldNicknameRef?.let { transaction.get(it).getString("uid") }

                if (newOwner != null && newOwner != uid) {
                    throw IllegalStateException(NicknamePolicy.ERROR_TAKEN)
                }

                if (newOwner == null) {
                    transaction.set(newNicknameRef, NicknameDto(uid = uid, nickname = trimmed))
                }
                if (oldNicknameRef != null && oldOwner == uid) {
                    transaction.delete(oldNicknameRef)
                }
                transaction.update(userRef, "nickname", trimmed)
            }.await()

            Result.success(trimmed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 9. 프로필 사진 변경 — profile_images/{uid}/ 에 업로드 후 users/{uid}.profileImageUrl 갱신.
     * 저장에 실패하면 방금 올린 사진을 지운다.
     * 이전 사진은 지우지 않는다: 이미 작성한 위시·댓글의 authorProfileUrl이 그 URL을 계속 가리키기 때문.
     * @return 새 프로필 사진 URL
     */
    suspend fun updateProfileImage(imageUri: Uri): Result<String> {
        return try {
            val uid = getCurrentUserId() ?: throw IllegalStateException("You are not signed in.")
            val imageType = imageTypeOf(imageUri)

            val newRef = newProfileImageRef(uid, imageType)
            val newUrl = uploadProfileImageOrThrow(newRef, imageUri, imageType)
            try {
                usersCollection.document(uid).update("profileImageUrl", newUrl).await()
            } catch (e: Exception) {
                runCatching { newRef.delete().await() }
                throw e
            }

            Result.success(newUrl)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Creates the Auth account, or resumes one left behind by an earlier sign-up whose rollback
     * failed (e.g. offline): same email and password, but no users/{uid} profile yet.
     * Any other existing account keeps the original "email already in use" error.
     */
    private suspend fun createOrResumeAuthUser(email: String, password: String): FirebaseUser {
        try {
            return auth.createUserWithEmailAndPassword(email, password).await().user
                ?: throw IllegalStateException("Could not load the user after sign up.")
        } catch (collision: FirebaseAuthUserCollisionException) {
            val user = runCatching { auth.signInWithEmailAndPassword(email, password).await().user }
                .getOrNull()
                ?: throw collision
            val hasProfile = try {
                usersCollection.document(user.uid).get().await().exists()
            } catch (e: Exception) {
                auth.signOut()
                throw e
            }
            if (hasProfile) {
                auth.signOut()
                throw collision
            }
            return user
        }
    }

    /** The real MIME type of the picked file (JPEG, PNG, WebP, HEIC, ...). Non-images are rejected. */
    private fun imageTypeOf(uri: Uri): String {
        val type = runCatching { storage.app.applicationContext.contentResolver.getType(uri) }.getOrNull()
            ?: MimeTypeMap.getFileExtensionFromUrl(uri.toString())
                ?.takeIf { it.isNotBlank() }
                ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase()) }
        return type?.lowercase()?.takeIf { it.startsWith("image/") }
            ?: throw IllegalArgumentException(ERROR_NOT_AN_IMAGE)
    }

    private fun newProfileImageRef(uid: String, imageType: String): StorageReference {
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(imageType) ?: "img"
        return storage.reference.child("profile_images/$uid/${UUID.randomUUID()}.$extension")
    }

    private suspend fun uploadProfileImageOrThrow(ref: StorageReference, imageUri: Uri, imageType: String): String {
        return try {
            // Keep the original format; storage.rules accepts only image/* content types.
            val metadata = StorageMetadata.Builder().setContentType(imageType).build()
            ref.putFile(imageUri, metadata).await()
            ref.downloadUrl.await().toString()
        } catch (e: Exception) {
            throw IllegalStateException(ERROR_PROFILE_UPLOAD, e)
        }
    }

    private fun createUserDocuments(transaction: Transaction, user: UserDto, nicknameKey: String) {
        val userRef = usersCollection.document(user.uid)
        val historyRef = userRef.collection("pointHistory").document()

        transaction.set(nicknamesCollection.document(nicknameKey), NicknameDto(uid = user.uid, nickname = user.nickname))
        transaction.set(userRef, user)
        transaction.set(
            historyRef,
            PointHistoryDto(
                historyId = historyRef.id,
                amount = WELCOME_POINTS,
                reason = "Sign-up welcome bonus"
            )
        )
    }

    /**
     * nicknames 컬렉션 도입 이전에 가입한 계정의 닉네임을 로그인 시 예약한다.
     * 이미 다른 사람이 예약했거나 형식이 맞지 않으면 건너뛴다. 로그인 자체를 막지 않도록 실패는 무시한다.
     */
    private suspend fun reserveLegacyNickname(user: UserDto) {
        if (user.uid.isBlank() || NicknamePolicy.validate(user.nickname) != null) return
        val ref = nicknamesCollection.document(NicknamePolicy.toKey(user.nickname))
        runCatching {
            db.runTransaction { transaction ->
                if (!transaction.get(ref).exists()) {
                    transaction.set(ref, NicknameDto(uid = user.uid, nickname = user.nickname.trim()))
                }
                null
            }.await()
        }
    }

    private companion object {
        const val WELCOME_POINTS = 200
        const val ERROR_PROFILE_UPLOAD = "Could not upload the profile photo. Please try again."
        const val ERROR_NOT_AN_IMAGE = "Please choose an image file for your profile photo."
    }
}

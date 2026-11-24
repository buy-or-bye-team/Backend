# Backend Integration Guide (프론트엔드 연동 명세서)

> 대상 브랜치: `feat/backend-social` · Firebase 프로젝트: `buy-or-bye-12a4b`
> 대상 독자: 프론트엔드(ViewModel / UI) 담당자
> 관련 문서: [BACKEND_QA_GUIDE.md](BACKEND_QA_GUIDE.md)

이 문서는 프론트엔드 레포의 `MockFeedRepository` / `MockCommentRepository` / `MockSignUpRepository`를
실제 Firebase 기반 Repository(`FirebaseAuthRepository`, `FirebaseFeedRepository`, `FirebaseSocialRepository`)로
교체할 때 필요한 정보를 정리합니다.

---

## 목차

1. [환경 설정 주의사항](#1-환경-설정-주의사항)
2. [모델 통합 시 주의 (중복 선언)](#2-모델-통합-시-주의-중복-선언)
3. [신규/수정 모델 및 필드](#3-신규수정-모델-및-필드)
4. [Repository 메서드 시그니처 전체 목록](#4-repository-메서드-시그니처-전체-목록)
5. [UI 연결 시 반드시 지켜야 할 호출 규약](#5-ui-연결-시-반드시-지켜야-할-호출-규약)
6. [에러 메시지 목록](#6-에러-메시지-목록)
7. [Firestore 데이터 구조 요약](#7-firestore-데이터-구조-요약)
8. [알려진 제약 / 추후 작업](#8-알려진-제약--추후-작업)

---

## 1. 환경 설정 주의사항

### 1-1. `app/google-services.json` 복구

`app/google-services.json`은 커밋 `3113f0d`부터 **Git 추적에서 제외**되었습니다(`.gitignore` 등록).
이 브랜치를 pull 하면 Git이 작업 폴더의 파일을 **삭제**할 수 있습니다. 빌드 시 `File google-services.json is missing` 오류가 나면 아래 중 하나로 복구하세요.

```bash
# 방법 1) 추적 해제 직전 커밋에서 복구 (권장)
git show 06897b8:app/google-services.json > app/google-services.json

# 방법 2) Firebase 콘솔 > 프로젝트 설정 > 내 앱(Android) > google-services.json 다운로드 후 app/ 에 배치
```

- 복구한 파일은 `.gitignore`에 의해 다시 커밋되지 않습니다. **절대 `git add -f` 하지 마세요.**
- CI에서 빌드한다면 이 파일을 Secret으로 주입해야 합니다.

### 1-2. Firebase Storage 업로드 경로 및 제한

| 용도 | 경로 | 업로드 API |
|---|---|---|
| 위시 이미지 | `wish_images/{userId}/{uuid}.jpg` | `FirebaseFeedRepository.uploadWishImage(userId, uri)` |
| 프로필 이미지 (예약 경로) | `profile_images/{userId}/{fileName}` | 아직 업로드 API 없음 |

`storage.rules` 정책:

- **읽기**: 로그인한 사용자만 가능 → 이미지 로딩(Coil 등) 시 다운로드 URL을 그대로 사용하면 됩니다(다운로드 URL에는 토큰이 포함됨).
- **업로드/수정**: 경로의 `{userId}`가 로그인 사용자 UID와 같아야 함.
- **파일 조건**: `image/*` 타입 + **5MB 미만**. 초과 시 `StorageException`(권한 거부)으로 실패합니다.
  → 업로드 전에 **리사이즈/압축(JPEG)** 을 권장합니다.
- `uploadWishImage`는 `contentType = image/jpeg`로 업로드합니다.

### 1-3. 인증 필수

Firestore 보안 규칙상 **로그인하지 않으면 피드/댓글/유저 정보를 읽을 수 없습니다.**
예외는 `nicknames/{key}` 단건 조회(회원가입 화면 닉네임 확인)뿐입니다.
→ 로그인 전 화면에서 `observeWishFeed`를 구독하지 마세요(권한 오류로 Flow가 종료됩니다).

---

## 2. 모델 통합 시 주의 (중복 선언)

백엔드 `data/feed/FeedModels.kt`와 프론트 `data/feed/Wish.kt`, `WishComment.kt`는 **같은 패키지(`com.example.buyorbye.data.feed`)에 같은 이름**을 선언합니다. 두 레포를 합칠 때 **한쪽만 남겨야** 컴파일됩니다.

| 타입 | 프론트 | 백엔드 | 통합 권장안 |
|---|---|---|---|
| `Wish` | `init` 검증 있음, `endsAt`/`cardVariant` 기본값 없음 | 검증 없음, `aiCommentSummary`, `aiSummaryUpdatedAt` 추가 | **프론트 `Wish.kt`를 유지**하고 두 AI 필드(기본값 포함)만 추가 |
| `WishComment` | `init` 검증 있음 | 동일 필드 | 프론트 유지 |
| `FeedScope`, `WishCategory`, `VoteChoice`, `WishCardVariant`, `FeedSortOption` | 있음 | 동일 값 | 프론트 유지, 백엔드 쪽 선언 삭제 |
| `FeedCategoryFilter` | 있음 | 없음 | 프론트 유지 |
| `PurchaseStatus`, `OwnedComment`, `PurchaseReview`, `UserWishesAndReviews` | 없음 | 있음 | 백엔드 `FeedModels.kt`에 남김 |
| `sortWishes()` | `FeedRepository.kt` | `FeedLogic.kt` (동일 규칙) | 한 곳만 남김 (동작 동일) |
| `DeletedCommentSnapshot` | top-level `(comment, originalIndex)` | `FirebaseFeedRepository.DeletedCommentSnapshot` (중첩 클래스) | 이름 충돌 없음. Firebase 연동 시 **백엔드 것**을 사용 |

> 백엔드 매퍼는 프론트 `Wish.init` 검증(사진 ≤ 5장, 빈 URI 없음, 음수 없음)을 항상 만족하도록 값을 정리해서 넘깁니다.

---

## 3. 신규/수정 모델 및 필드

### 3-1. `FeedSortOption` (6종)

| 값 | 정렬 기준 | 비고 |
|---|---|---|
| `EndingSoon` | `endsAt` 오름차순 | **마감 없음(`endsAt == null`)은 맨 뒤** |
| `Newest` | `createdAt` 내림차순 | 기본값 |
| `MostVotes` | `buyVotes + byeVotes` 내림차순 | |
| `FewestVotes` | 총 투표수 오름차순 | |
| `PriceHighToLow` | `priceMinorUnits` 내림차순 | |
| `PriceLowToHigh` | `priceMinorUnits` 오름차순 | |

모든 정렬은 동점일 때 `id` 오름차순으로 정렬해 결과가 항상 같습니다. (프론트 `sortWishes`와 동일)

### 3-2. `WishDto` (Firestore `wishes/{wishId}`)

| 필드 | 타입 | 설명 |
|---|---|---|
| `price` | `Double` | **센트(minor units)** 단위. `$249.00` → `24900.0`. `Wish.priceMinorUnits`와 1:1 |
| `currencyCode` | `String` | 기본 `"USD"`. 빈 값이면 매퍼가 `"USD"`로 보정 |
| `imageUrls` | `List<String>` | **최대 5장**. 빈 문자열 제외 |
| `imageUrl` | `String` | 레거시 대표 이미지(= `imageUrls[0]`). `imageUrls`가 비어 있을 때만 사용 |
| `visibility` | `String` | `"ALL"` ↔ `FeedScope.Public`, `"FRIENDS"` ↔ `FeedScope.Friends` |
| `isUrgent` | `Boolean` | `true` ↔ `WishCardVariant.AccentContrast`. Firestore 필드명 `isUrgent` |
| `deadlineMillis` | `Long` | `0` = 마감 없음(`endsAt = null`) |
| `status` | `String` | `"VOTING"` / `"BOUGHT"` / `"NOT_BOUGHT"` |
| `satisfactionRating`, `purchaseReview` | `Float`, `String` | 구매 확정 시 입력 |
| **`aiCommentSummary`** | `String` | **신규.** 댓글 요약 캐시 (현재 Stub) |
| **`aiSummaryUpdatedAt`** | `Long` | **신규.** 요약 생성 시각. `0` = 없음/무효화됨 |

`Wish` 도메인에는 `aiCommentSummary: String = ""`, `aiSummaryUpdatedAt: Instant? = null`로 매핑됩니다.

### 3-3. `DeletedCommentSnapshot` (댓글 Undo)

```kotlin
// FirebaseFeedRepository 내부 중첩 클래스
data class DeletedCommentSnapshot(
    val wishId: String,
    val commentId: String,
    val data: Map<String, Any?>   // 삭제 직전 Firestore 원본 문서
)
```

프론트 Mock의 `originalIndex`는 필요 없습니다. 복구된 댓글은 **원래 `commentId`와 `createdAt`을 그대로 유지**하므로, `observeComments`(createdAt 오름차순)에서 자동으로 원래 위치에 다시 나타납니다.

### 3-4. `AlertDto` (Firestore `users/{uid}/alerts/{alertId}`)

| 필드 | VOTE 알림 | RESULT 알림 |
|---|---|---|
| `type` | `"VOTE"` | `"RESULT"` |
| `targetUserId` | 위시 작성자 | 투표 참여자 |
| `actorId` / `actorNickname` | 투표한 사람 | 위시 작성자 |
| `message` | `"@jisoo voted Buy on your wish"` | `"@mina posted the result for AirPods Pro (2nd gen)"` |
| `voterChoice` | 투표한 사람의 선택 (`BUY`/`BYE`) | **알림 받는 사람이 했던 투표** |
| `resultStatus` | `""` | `"BOUGHT"` / `"NOT_BOUGHT"` |
| `satisfactionRating`, `purchaseReview` | 비어 있음 | 작성자가 입력한 값 |
| `isRead` | `false` (Firestore 필드명 `isRead`) | 동일 |
| `wishId`, `wishTitle`, `createdAt` | 공통 | 공통 |

`AlertType.ENDING` 상수는 정의되어 있지만 **아직 백엔드에서 생성하지 않습니다** (§8 참고).

프론트 `AlertItem` 매핑 예시:

```kotlin
fun AlertDto.toAlertItem(timeLabel: String): AlertItem {
    val kind = when (type) {
        AlertType.RESULT -> AlertKind.Result
        AlertType.ENDING -> AlertKind.Ending
        else -> AlertKind.Vote
    }
    val detail = if (kind == AlertKind.Result) {
        val choice = parseVoteChoice(voterChoice)                // data.model
        val status = parsePurchaseStatus(resultStatus)          // data.model
        val matched = choice != null && isVoteMatch(choice, status) // data.feed.FeedLogic
        AlertResultDetail(
            bought = status == PurchaseStatus.Bought,
            rating = satisfactionRating.toInt().takeIf { it > 0 },
            review = purchaseReview,
            voteMatch = "You voted ${choice?.name ?: "-"} · ${if (matched) "matched" else "unmatched"} the result",
            isVoteMatch = matched,
        )
    } else null

    return AlertItem(
        id = alertId,
        kind = kind,
        message = message,
        actorNickname = actorNickname.takeIf { it.isNotBlank() }?.let { "@$it" },
        timeLabel = timeLabel,
        initiallyUnread = !isRead,
        resultDetail = detail,
    )
}
```

### 3-5. 기타 신규 모델

```kotlin
enum class PurchaseStatus { Voting, Bought, NotBought }

data class OwnedComment(          // MyCommentsScreen 의 OwnedCommentUiData 대응
    val commentId: String,
    val wish: Wish,
    val content: String,
    val createdAt: Instant
)

data class PurchaseReview(        // UserProfileReviewUiData 대응
    val wishId: String,
    val productName: String,
    val status: PurchaseStatus,
    val satisfactionRating: Float,
    val review: String
)

data class UserWishesAndReviews(val wishes: List<Wish>, val reviews: List<PurchaseReview>)

// Firestore nicknames/{nicknameKey}
data class NicknameDto(val uid: String = "", val nickname: String = "", val createdAt: Long = ...)

// VoteDto 에 updatedAt 추가 (Buy <-> Bye 전환 시각, 0 = 전환 이력 없음)
```

---

## 4. Repository 메서드 시그니처 전체 목록

표기: 🆕 신규 · ✏️ 시그니처/동작 변경 · (표시 없음) 기존 유지.
모든 `suspend` 메서드는 예외를 던지지 않고 **`Result`로 실패를 반환**합니다. 실패 메시지는 `result.exceptionOrNull()?.message`(영문)입니다.

### 4-1. `FirebaseAuthRepository`

```kotlin
fun getCurrentFirebaseUser(): FirebaseUser?
fun getCurrentUserId(): String?
✏️ suspend fun signUpWithEmail(email: String, password: String, nickname: String, profileImageUrl: String = ""): Result<UserDto>
✏️ suspend fun signInWithEmail(email: String, password: String): Result<UserDto>
✏️ suspend fun signInWithGoogle(idToken: String): Result<UserDto>
fun signOut()
suspend fun updateFcmToken(token: String): Result<Unit>
fun observeCurrentUser(): Flow<UserDto?>
✏️ suspend fun checkNickname(nickname: String): Result<Boolean>      // true = 사용 가능
🆕 suspend fun updateNickname(newNickname: String): Result<String>   // 성공 시 저장된 닉네임
```

### 4-2. `FirebaseFeedRepository`

```kotlin
✏️ suspend fun uploadWishImage(userId: String, imageUri: Uri): Result<String>          // 다운로드 URL
suspend fun createWishWithPointDeduction(wish: WishDto, pointCost: Int = 30): Result<String> // 새 wishId
fun observeWishes(category: String? = null, sortByPopular: Boolean = false): Flow<List<WishDto>>
✏️ fun observeWishFeed(
       currentUserId: String?,
       scope: FeedScope? = null,
       category: WishCategory? = null,
       sort: FeedSortOption = FeedSortOption.Newest          // sortByPopular: Boolean 대체
   ): Flow<List<Wish>>
🆕 fun observeWishById(wishId: String, currentUserId: String?): Flow<Wish?>             // WishDetailScreen, localVote 포함, 삭제 시 null
suspend fun toggleLikeWish(wishId: String, userId: String): Result<Boolean>            // true = 좋아요 상태
✏️ suspend fun submitVoteAndComment(
       wishId: String, voterId: String, voterNickname: String, voterProfileUrl: String,
       choice: String,                 // "BUY" | "BYE" (대소문자 무관)
       commentText: String = "", voteRewardPoints: Int = 10, commentBonusPoints: Int = 10
   ): Result<Int>                       // 이번 호출로 적립된 포인트
✏️ suspend fun voteWish(wishId: String, voterId: String, newChoice: VoteChoice, voterNickname: String = ""): Result<Int>
fun observeComments(wishId: String, currentUserId: String? = null): Flow<List<WishComment>>
suspend fun addComment(wishId: String, authorId: String, authorNickname: String, authorProfileUrl: String = "", content: String, voteChoice: String = ""): Result<String>
✏️ suspend fun updateComment(wishId: String, commentId: String, authorId: String, newContent: String): Result<Unit>
✏️ suspend fun deleteComment(wishId: String, commentId: String, authorId: String): Result<DeletedCommentSnapshot>
✏️ suspend fun restoreComment(snapshot: DeletedCommentSnapshot, requesterId: String): Result<Unit>
suspend fun deleteWish(wishId: String, authorId: String): Result<Unit>
🆕 suspend fun getHiddenWishes(userId: String): Result<List<Wish>>                     // NotInterestedScreen
🆕 suspend fun getMyComments(userId: String): Result<List<OwnedComment>>               // MyCommentsScreen
🆕 suspend fun getMyVotedWishes(userId: String): Result<List<Wish>>                    // MyPage "My votes", 최근 투표순, 삭제된 위시 제외
🆕 suspend fun getUserWishesAndReviews(userId: String, viewerId: String?): Result<UserWishesAndReviews> // UserProfileScreen
🆕 suspend fun summarizeWishComments(wishId: String, forceRefresh: Boolean = false): Result<String>
```

### 4-3. `FirebaseSocialRepository`

```kotlin
suspend fun toggleFollow(currentUserId: String, targetUserId: String): Result<Boolean>  // true = 팔로우 중
suspend fun getUsersByIds(userIds: List<String>): Result<List<UserDto>>
fun observePointHistory(userId: String): Flow<List<PointHistoryDto>>                    // 최신순
✏️ suspend fun completePurchaseReview(
       wishId: String, authorId: String, satisfactionRating: Float, purchaseReview: String,
       bonusPoints: Int = 15, finalStatus: String = "BOUGHT"   // "BOUGHT" | "NOT_BOUGHT"
   ): Result<Int>                                               // 적립 포인트 (재등록/수정 시 0)
fun observeAlerts(userId: String): Flow<List<AlertDto>>                                 // 최신순
suspend fun markAlertAsRead(userId: String, alertId: String): Result<Unit>
suspend fun hideWish(userId: String, wishId: String): Result<Unit>
suspend fun unhideWish(userId: String, wishId: String): Result<Unit>
suspend fun reportTarget(reporterId: String, targetType: String, targetId: String, wishId: String = "", reason: String): Result<String>
```

---

## 5. UI 연결 시 반드시 지켜야 할 호출 규약

### 5-1. 회원가입 · 닉네임

닉네임은 `nicknames/{key}` 문서로 예약됩니다. **key = 앞뒤 공백 제거 + 소문자** 이므로 `Mina`와 `mina`는 같은 닉네임입니다.

```kotlin
// SignUpRepository 어댑터 예시
override suspend fun checkNickname(nickname: String): NicknameAvailabilityResult =
    authRepository.checkNickname(nickname).fold(
        onSuccess = { available ->
            if (available) NicknameAvailabilityResult.Available else NicknameAvailabilityResult.Unavailable
        },
        onFailure = { NicknameAvailabilityResult.Failure(it.message ?: "Nickname check failed.") }
    )

override suspend fun signUp(nickname: String, email: String, password: String): SignUpResult =
    authRepository.signUpWithEmail(email, password, nickname).fold(
        onSuccess = { SignUpResult.Success },
        onFailure = { SignUpResult.Failure(it.message ?: "Sign up failed.") }
    )
```

- `checkNickname`은 **로그인 전에도 호출 가능**합니다.
- 프론트 `SignUpValidator`(2~10자)와 같은 규칙 외에 **`/` 포함, `.`, `..`, `__xx__`** 형태는 백엔드에서 `"Nickname cannot contain '/' or be a reserved name."`로 실패합니다.
- 확인 후 가입 버튼을 누르기 전에 다른 사람이 같은 닉네임을 가져갈 수 있습니다. 이때 `signUpWithEmail`이 `"This nickname is already taken."`로 실패하고 **Auth 계정은 자동 삭제**됩니다 → 화면에서 `NicknameCheckStatus`를 `Unavailable`로 되돌리고 재확인을 유도하세요.
- 닉네임 변경 화면: `updateNickname(newNickname)` 한 번만 호출하면 새 닉네임 예약·이전 닉네임 해제·`users.nickname` 갱신이 원자적으로 처리됩니다. **`users` 문서의 `nickname`을 직접 `update` 하지 마세요** (보안 규칙에서 거부됩니다).
- Google 첫 로그인은 표시 이름/이메일 기반으로 닉네임이 자동 배정됩니다. 원하면 이후 `updateNickname`으로 변경하도록 안내하세요.

### 5-2. 피드 · 정렬

```kotlin
// HomeFeedViewModel: Mock의 getWishes() + filterAndSortWishes() 대신 Flow 구독
feedRepository.observeWishFeed(
    currentUserId = uid,
    scope = uiState.scope,                       // FeedScope.Public / Friends
    category = uiState.category.toWishCategoryOrNull(), // FeedCategoryFilter.All -> null
    sort = uiState.sort
).collect { wishes -> /* allWishes = wishes */ }
```

- `scope`, `category`, `sort`가 바뀌면 **기존 수집 Job을 취소하고 다시 구독**하세요 (`flatMapLatest` 권장).
- 반환 목록은 이미 숨김 글이 빠지고 정렬된 상태입니다. 클라이언트에서 다시 정렬할 필요가 없습니다.
- Friends 탭: **내 글 + 내가 팔로우한 사람의 FRIENDS 글**만 나옵니다.
- `localVote`에 내 투표가 들어 있으므로 Buy/Bye 버튼 선택 상태를 그대로 그리면 됩니다.

### 5-3. 투표 · 포인트 · 마감

| 상황 | 동작 | 반환값 |
|---|---|---|
| 최초 투표 | 카운트 +1, 포인트 적립, 작성자에게 VOTE 알림 | `10` (댓글 포함 시 `20`) |
| Buy ↔ Bye 전환 | 이전 -1 / 새 선택 +1, **포인트·알림 없음** | `0` |
| 같은 선택 재투표 | 변화 없음 | `0` |
| **마감 이후** | **실패** `"Voting has ended for this wish."` | `Result.failure` |
| **작성자 본인 위시** | **실패** `"You cannot vote on your own wish."` (마감 여부와 무관) | `Result.failure` |

```kotlin
viewModelScope.launch {
    feedRepository.voteWish(wishId, uid, choice).fold(
        onSuccess = { earned -> if (earned > 0) showToast("+${earned}P") },
        onFailure = { showMessage(it.message ?: "Could not submit your vote.") }
    )
}
```

- 투표 카운트는 `observeWishFeed` Flow로 자동 반영됩니다. Mock처럼 반환된 목록으로 상태를 덮어쓰지 마세요. 즉시 반응이 필요하면 낙관적 업데이트 후 실패 시 되돌리세요.
- **작성자 본인 위시에는 투표할 수 없습니다.** 상세/카드 화면에서 `wish.authorUserId == uid`이면 Buy/Bye 버튼을 숨기거나 비활성화하세요(Repository는 `You cannot vote on your own wish.`로 거부하고, Firestore 규칙도 작성자의 `votes` 문서 쓰기를 `PERMISSION_DENIED`로 차단).
- **마감 판정은 서버 시각이 아니라 단말 시각(`System.currentTimeMillis()`) 기준**입니다. UI에서도 `endsAt <= now`이면 투표 버튼을 비활성화하는 것을 권장합니다(그래도 서버 체크가 최종).
- `submitVoteAndComment(choice = "BUY" | "BYE", commentText = ...)`는 투표와 댓글을 한 번에 처리합니다. 댓글 보너스도 **최초 투표일 때만** 지급됩니다.

### 5-4. 위시 작성

```kotlin
// 1) 이미지 업로드 (최대 5장, 각 5MB 미만으로 압축 권장)
val urls = photoUris.take(5).map { uri ->
    feedRepository.uploadWishImage(uid, uri).getOrElse { return@launch onSubmissionFailed(it.message ?: "Upload failed.") }
}
// 2) 작성 (30P 차감, 잔액 부족 시 실패)
val dto = WishDto(
    authorId = uid,
    authorNickname = myNickname,
    title = request.title,
    price = request.priceMinorUnits.toDouble(),       // 센트 단위 그대로
    currencyCode = "USD",
    category = request.category.name,                 // "Electronics" ...
    description = request.description,
    imageUrls = urls,
    visibility = if (request.scope == FeedScope.Friends) "FRIENDS" else "ALL",
    deadlineMillis = request.endsAt?.toEpochMilli() ?: 0L,
)
feedRepository.createWishWithPointDeduction(dto)
```

- 포인트 부족 시 메시지: `"Not enough points. (Balance: 20P, required: 30P)"` → 작성 화면에서 그대로 보여주면 됩니다.
- 위시 작성 후 **업로드는 되었지만 작성이 실패한 이미지**는 Storage에 남습니다(현재 자동 정리 없음).

### 5-5. 댓글 · Undo · AI 요약

```kotlin
// 삭제 → 스낵바 "Undo" → 복구
fun onCommentDelete(wishId: String, commentId: String) = viewModelScope.launch {
    feedRepository.deleteComment(wishId, commentId, uid).onSuccess { snapshot ->
        lastDeleted = snapshot
        showUndoSnackbar()
    }.onFailure { showMessage(it.message ?: "Could not delete the comment.") }
}

fun onCommentUndoDelete() = viewModelScope.launch {
    val snapshot = lastDeleted ?: return@launch
    feedRepository.restoreComment(snapshot, requesterId = uid)
    lastDeleted = null
}
```

- **`commentCount`는 서버가 관리**합니다. Mock의 `incrementCommentCount` / `decrementCommentCount` 호출은 제거하세요.
- 같은 스냅샷으로 `restoreComment`를 두 번 호출해도 댓글·카운트가 중복되지 않습니다.
- 댓글 목록은 `observeComments(wishId, currentUserId = uid)`로 구독하면 `isOwnedByCurrentUser`가 채워집니다.
- **AI 요약**: 상세 화면 진입 시 `summarizeWishComments(wishId)` 호출 → 결과 문자열을 표시하세요.
  - 요약이 최신이면 캐시를 바로 반환하므로 매번 호출해도 됩니다.
  - 댓글 작성·수정·삭제·복구 후 다음 호출에서 자동으로 다시 생성됩니다.
  - "다시 요약" 버튼이 있다면 `forceRefresh = true`.
  - 현재는 Stub 결과 예시: `3 comments (Buy 2 · Bye 1). Latest: "Do you already have a pair?"` / 댓글 없음: `No comments to summarize yet.`

### 5-6. 구매 확정 · 알림

- 구매 후기 화면에서 `completePurchaseReview(wishId, uid, rating, review, finalStatus = "BOUGHT" | "NOT_BOUGHT")`.
  - **최초 1회**만 `+15P` 및 투표자 전원 RESULT 알림. 이후 호출은 후기 수정으로 처리되며 `0` 반환.
  - 작성자가 아니면 실패: `"Only the author can post the purchase result."`
- 알림 화면: `observeAlerts(uid)` 구독 → §3-4 매핑 → 항목을 열 때 `markAlertAsRead(uid, alertId)`.

### 5-7. 마이페이지 · 프로필 · 숨김 · 신고

| 화면 | 호출 |
|---|---|
| MyCommentsScreen | `getMyComments(uid)` → `OwnedComment(commentId, wish, content)` |
| MyPage "My votes" 탭 | `getMyVotedWishes(uid)` → `Wish.localVote`가 내 선택 (Buy/Bye 전환 시각 기준 최신순) |
| WishDetailScreen | `observeWishById(wishId, uid)` 구독 → `null`이면 삭제된 위시로 처리 |
| NotInterestedScreen | `getHiddenWishes(uid)` (최근 숨김순) / 해제 `unhideWish(uid, wishId)` |
| 카드 메뉴 "Not interested" | `hideWish(uid, wishId)` → 피드 Flow에서 자동 제외 |
| UserProfileScreen | `getUserWishesAndReviews(userId = 대상, viewerId = uid)` |
| 신고 | `reportTarget(uid, targetType = "WISH" | "COMMENT", targetId, wishId, reason)` |
| Points | `observePointHistory(uid)` |
| Friends | `toggleFollow(uid, targetId)`, `getUsersByIds(ids)` — 검색창은 팔로잉/팔로워 목록 안에서 닉네임을 로컬 필터링 (전체 유저 검색 API 없음) |

> `getMyComments` / `getMyVotedWishes` / `getHiddenWishes` / `getUserWishesAndReviews`는 **1회 조회(suspend)** 입니다. 화면 진입 시 또는 당겨서 새로고침 시 다시 호출하세요.

---

## 6. 에러 메시지 목록

UI에 그대로 노출해도 되는 영문 메시지입니다. (현재 타입화된 에러 코드는 없으므로 분기가 필요하면 메시지 문자열로 비교하세요.)

| 영역 | 메시지 |
|---|---|
| 닉네임 | `Nickname is required.` · `Nickname must be 2-10 characters.` · `Nickname cannot contain '/' or be a reserved name.` · `This nickname is already taken.` |
| 인증 | `Sign in failed.` · `Google sign in failed.` · `User profile not found.` · `You are not signed in.` · `Could not load the user after sign up.` · `Could not assign a unique nickname. Please try again.` |
| 위시 | `Wish not found.` · `Not enough points. (Balance: {n}P, required: {m}P)` · `You can only delete your own wishes.` |
| 투표 | `Vote choice must be BUY or BYE.` · `Voting has ended for this wish.` · `You cannot vote on your own wish.` |
| 댓글 | `Please enter a comment.` · `Please enter the updated comment.` · `Comment not found.` · `You can only edit your own comments.` · `You can only delete your own comments.` · `You can only restore your own comments.` |
| 구매 확정 | `Final status must be BOUGHT or NOT_BOUGHT.` · `Only the author can post the purchase result.` |
| 소셜 | `You cannot follow yourself.` · `Current user profile not found.` · `Target user profile not found.` · `Please enter a reason for the report.` |

포인트 내역 `reason` 값: `Sign-up welcome bonus`(+100) · `Wish posted ({title})`(-30) · `Voted`(+10) · `Voted and commented`(+20) · `Purchase review bonus`(+15)

---

## 7. Firestore 데이터 구조 요약

```
nicknames/{nicknameKey}            { uid, nickname, createdAt }            # 누구나 단건 get, list 불가
users/{uid}                        UserDto                                 # 로그인 사용자 read
  ├─ pointHistory/{id}             PointHistoryDto                         # 본인만
  ├─ userVotes/{wishId}            VoteDto                                 # 본인만
  ├─ hiddenWishes/{wishId}         { wishId, hiddenAt }                    # 본인만
  └─ alerts/{alertId}              AlertDto                                # 수신자만 read, isRead만 수정
wishes/{wishId}                    WishDto                                 # 작성자 전체 수정, 타인은 카운터/좋아요/AI요약만
  ├─ votes/{voterUid}              VoteDto                                 # 본인 투표만 작성, 위시 작성자는 불가
  └─ comments/{commentId}          CommentDto                              # 본인 댓글만 작성/수정(content)/삭제
reports/{reportId}                 { reporterId, targetType, targetId, wishId, reason, status: "PENDING", createdAt }  # 생성만

Storage
wish_images/{uid}/{uuid}.jpg       # 로그인 read, 본인 write, image/* < 5MB
profile_images/{uid}/{file}        # (예약)
```

배포된 인덱스: `comments`(컬렉션 그룹) `authorId` 단일 필드 + `authorId ASC, createdAt DESC`, `wishes` `authorId ASC, createdAt DESC`.

---

## 8. 알려진 제약 / 추후 작업

| 항목 | 현재 상태 | 영향 |
|---|---|---|
| 닉네임 변경 전파 | `wishes.authorNickname`, `comments.authorNickname`은 작성 당시 값 | 닉네임 변경 후 과거 글/댓글은 이전 닉네임으로 표시 |
| ENDING 알림 | 타입만 정의, 생성 로직 없음 | 마감 임박 알림은 Cloud Functions 스케줄러 필요 |
| 포인트 무결성 | 클라이언트가 트랜잭션으로 직접 증감 | 악의적 클라이언트의 조작은 규칙만으로 차단 불가 (Cloud Functions 이전 필요) |
| 마감 판정 | 단말 시각 기준 | 단말 시계를 조작하면 우회 가능 |
| AI 요약 | `StubCommentSummarizer` (로컬 문자열 조합) | 외부 AI API 연동 시 `CommentSummarizer` 구현만 교체 |
| 업로드 실패 이미지 정리 | 없음 | 위시 작성 실패 시 Storage에 고아 파일 |
| RESULT 알림 | 투표자 목록을 트랜잭션 직전에 조회 | 결과 등록 직전 수 ms 내 투표자는 누락 가능 (마감 후 등록 시 무관) |

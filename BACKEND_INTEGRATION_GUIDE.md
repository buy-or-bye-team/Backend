# Backend Integration Guide (프론트엔드 연동 명세서)

> 대상 브랜치: `main` (공개 범위 · 피드 정책 반영: `feat/follow-visibility-policy`) · Firebase 프로젝트: `buy-or-bye-12a4b`
> 대상 독자: 프론트엔드(ViewModel / UI) 담당자
> 관련 문서: [BACKEND_QA_GUIDE.md](BACKEND_QA_GUIDE.md)

이 문서는 프론트엔드 레포의 `MockFeedRepository` / `MockCommentRepository` / `MockSignUpRepository`를
실제 Firebase 기반 Repository(`FirebaseAuthRepository`, `FirebaseFeedRepository`, `FirebaseSocialRepository`)로
교체할 때 필요한 정보를 정리합니다.

---

## 0. 공개 범위 · 피드 정책 반영 변경 요약 (2026-11-28)

팀이 합의한 「공개 범위 · 홈 피드 정책」 문서를 반영했습니다. **프론트 코드에서 바꿔야 하는 부분**은 굵게 표시했습니다.

- **`FeedScope` 삭제 → `WishVisibility { Everyone, Followers }` + `HomeFeedTab { Following, All }`로 분리.** Firestore 저장 값(`"ALL"` / `"FRIENDS"`)은 그대로라 데이터 마이그레이션은 없습니다.
- **`Wish.scope` → `Wish.visibility`.** `Wish`에 `purchaseStatus`, `isAccessible`, `isLikedByCurrentUser` 필드를 추가했습니다(모두 기본값 있음).
- **`observeWishFeed(scope = ...)` → `observeWishFeed(tab = HomeFeedTab.All | Following)`.**
  - Following: 내가 팔로우한 사람의 글. 공개 범위와 관계없이 보여주고, 내 글은 뺍니다.
  - All: 내가 볼 수 있는 글 전부. 내 글도 포함합니다.
  - 두 탭 모두 **마감됐거나 구매 결과가 등록된 글은 홈에서 뺍니다**(정책 P3). 이런 글은 프로필과 마이페이지 목록에는 계속 나옵니다.
- **접근 권한이 만료된 위시**: `getMyVotedWishes` / `getMyComments` / `getLikedWishes` / `getHiddenWishes` / `observeWishById`가 그 위시를 목록에서 빼지 않고 `wish.isAccessible = false`로 내려줍니다. **`false`이면 행은 보여주되 눌러도 상세로 이동하지 마세요**(§5-8).
- 🆕 **`getLikedWishes(userId)`**: My page > Liked 화면용입니다.
- 구매 결과 확정 후에는 **투표, 투표 변경, 댓글 작성·수정·삭제·삭제 Undo(`restoreComment`)를 모두 막습니다.** Repository 검사와 Firestore 규칙 모두 막습니다.
- 마감은 **투표 종료 시점**입니다. 마감 후에는 투표만 막히고, 결과 확정 전이라면 댓글 작성·수정·삭제·Undo는 모두 할 수 있습니다.
- 마감 판정은 Firestore 규칙에서 **서버 시각(`request.time`)**으로도 검사합니다(P1).
- RESULT 알림은 결과 등록 시점에 그 위시를 볼 수 있는 투표자에게만 보냅니다.
- 🆕 게시글(WISH) 신고 시 신고자의 화면에서 **그 작성자의 위시를 모두** 숨깁니다(피드·프로필·Liked·My votes·Not interested). 신고한 위시는 더 이상 Not interested 목록에 들어가지 않으며, 신고는 되돌릴 수 없습니다. 본인 위시는 신고할 수 없습니다(`You cannot report your own wish.`).
- 🆕 ENDING 알림(`Your wish ends in 1 hour`)을 예약 Cloud Function `sendEndingAlerts`가 10분마다 생성합니다(P4). 알림 문서 구조는 기존 `AlertDto`와 같습니다.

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
| 위시 이미지 | `wish_images/{userId}/{uuid}.{jpg|png|webp...}` | `FirebaseFeedRepository.uploadWishImage(userId, uri)` |
| 프로필 이미지 | `profile_images/{userId}/{uuid}.{jpg|png|webp...}` | `signUpWithEmail(profileImageUri)` · `updateProfileImage(uri)`가 업로드 |

`storage.rules` 정책:

- **읽기**: 로그인한 사용자만 가능 → 이미지 로딩(Coil 등) 시 다운로드 URL을 그대로 사용하면 됩니다(다운로드 URL에는 토큰이 포함됨).
- **업로드/수정**: 경로의 `{userId}`가 로그인 사용자 UID와 같아야 함.
- **파일 조건**: `image/*` 타입 + **5MB 미만**. 초과 시 `StorageException`(권한 거부)으로 실패합니다.
  → 업로드 전에 **리사이즈/압축(JPEG)** 을 권장합니다.
- 위시 사진(`uploadWishImage`)과 프로필 사진(`signUpWithEmail` · `updateProfileImage`) 모두 원본 형식(JPEG·PNG·WebP 등)을 그대로 유지해 업로드합니다. 확장자와 Content-Type도 원본을 따릅니다.
  - 이미지가 아닌 파일은 업로드 전에 실패합니다: 위시 `Please choose an image file.` / 프로필 `Please choose an image file for your profile photo.`

### 1-3. 인증 필수

Firestore 보안 규칙상 **로그인하지 않으면 피드/댓글/유저 정보를 읽을 수 없습니다.**
예외는 `nicknames/{key}` 단건 조회(회원가입 화면 닉네임 확인)뿐입니다.
→ 로그인 전 화면에서 `observeWishFeed`를 구독하지 마세요(권한 오류로 Flow가 종료됩니다).

---

## 2. 모델 통합 시 주의 (중복 선언)

백엔드 `data/feed/FeedModels.kt`와 프론트 `data/feed/Wish.kt`, `WishComment.kt`는 **같은 패키지(`com.example.buyorbye.data.feed`)에 같은 이름**을 선언합니다. 두 레포를 합칠 때 **한쪽만 남겨야** 컴파일됩니다.

| 타입 | 프론트 | 백엔드 | 통합 권장안 |
|---|---|---|---|
| `Wish` | `init` 검증 있음, `endsAt`/`cardVariant` 기본값 없음 | 검증 없음, `scope` 대신 `visibility`, AI 필드 2개와 `purchaseStatus` · `isAccessible` · `isLikedByCurrentUser` 추가 | **프론트 `Wish.kt`를 유지**하고 `scope` → `visibility: WishVisibility`로 바꾼 뒤 추가 필드(기본값 포함)를 넣기 |
| `WishComment` | `init` 검증 있음 | 동일 필드 | 프론트 유지 |
| `WishCategory`, `VoteChoice`, `WishCardVariant`, `FeedSortOption` | 있음 | 동일 값 | 프론트 유지, 백엔드 쪽 선언 삭제 |
| `FeedScope` | 있음 (`Public`, `Friends`) | **삭제됨** | 프론트도 삭제하고 아래 두 enum으로 교체 |
| `WishVisibility`, `HomeFeedTab` | 없음 | 🆕 있음 | **백엔드 `FeedModels.kt`의 것을 사용** |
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

홈 피드에는 마감 전이면서 결과가 등록되지 않은 글만 나오므로, 마감된 글이 정렬 상단을 차지하지 않습니다.

### 3-2. `WishDto` (Firestore `wishes/{wishId}`)

| 필드 | 타입 | 설명 |
|---|---|---|
| `price` | `Double` | **센트(minor units)** 단위. `$249.00` → `24900.0`. `Wish.priceMinorUnits`와 1:1 |
| `currencyCode` | `String` | 기본 `"USD"`. 빈 값이면 매퍼가 `"USD"`로 보정 |
| `imageUrls` | `List<String>` | **최대 5장**. 빈 문자열 제외 |
| `imageUrl` | `String` | 레거시 대표 이미지(= `imageUrls[0]`). `imageUrls`가 비어 있을 때만 사용 |
| `visibility` | `String` | `"ALL"` ↔ `WishVisibility.Everyone`, `"FRIENDS"` ↔ `WishVisibility.Followers` (저장 값은 기존과 동일) |
| `isUrgent` | `Boolean` | `true` ↔ `WishCardVariant.AccentContrast`. Firestore 필드명 `isUrgent` |
| `deadlineMillis` | `Long` | `0` = 마감 없음(`endsAt = null`) |
| `status` | `String` | `"VOTING"` / `"BOUGHT"` / `"NOT_BOUGHT"` ↔ `Wish.purchaseStatus` |
| `satisfactionRating`, `purchaseReview` | `Float`, `String` | 구매 확정 시 입력 |
| **`aiCommentSummary`** | `String` | **신규.** AI 댓글 요약 캐시. Cloud Function만 씁니다 |
| **`aiSummaryUpdatedAt`** | `Long` | **신규.** 요약 생성 시각. `0` = 없음/무효화됨 |
| **`endingAlertSent`** | `Boolean` | **신규.** ENDING 알림을 보냈는지. Cloud Function만 씁니다 |

`Wish` 도메인 매핑:

```kotlin
val visibility: WishVisibility,                       // Everyone / Followers (기존 scope)
val aiCommentSummary: String = "",
val aiSummaryUpdatedAt: Instant? = null,
val purchaseStatus: PurchaseStatus = PurchaseStatus.Voting, // 결과 확정 여부 (Bought/NotBought면 투표·댓글 버튼 비활성화)
val isAccessible: Boolean = true,                    // false = 접근 권한 만료, 상세 이동 금지 (§5-8)
val isLikedByCurrentUser: Boolean = false            // likedUserIds에 현재 사용자가 있는지 (하트 상태)
```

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

| 필드 | VOTE 알림 | RESULT 알림 | ENDING 알림 |
|---|---|---|---|
| `type` | `"VOTE"` | `"RESULT"` | `"ENDING"` |
| `targetUserId` | 위시 작성자 | 투표 참여자 (위시를 볼 수 있는 사람만) | 위시 작성자 |
| `actorId` / `actorNickname` | 투표한 사람 | 위시 작성자 | `""` (시스템 알림) |
| `message` | `"@jisoo voted Buy on your wish"` | `"@mina posted the result for AirPods Pro (2nd gen)"` | `"Your wish ends in 1 hour"` (1시간 미만으로 남기고 올린 글은 `"Your wish ends in 20 minutes"`) |
| `voterChoice` | 투표한 사람의 선택 (`BUY`/`BYE`) | **알림 받는 사람이 했던 투표** | `""` |
| `resultStatus` | `""` | `"BOUGHT"` / `"NOT_BOUGHT"` | `""` |
| `satisfactionRating`, `purchaseReview` | 비어 있음 | 작성자가 입력한 값 | 비어 있음 |
| `isRead` | `false` (Firestore 필드명 `isRead`) | 동일 | 동일 |
| `wishId`, `wishTitle`, `createdAt` | 공통 | 공통 | 공통 |

ENDING 알림은 Cloud Function `sendEndingAlerts`(10분 주기)가 마감 1시간 이내로 남은 진행 중 위시마다 작성자에게 **한 번** 만듭니다. 마감이 없거나 결과가 이미 등록된 위시는 보내지 않습니다. 앱에서 따로 호출할 것은 없고 `observeAlerts`에 자동으로 나타납니다. 푸시(FCM)는 보내지 않습니다.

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
✏️ suspend fun signUpWithEmail(email: String, password: String, nickname: String, profileImageUri: Uri? = null): Result<UserDto> // 🆕 URL 문자열 → 사진 Uri
✏️ suspend fun signInWithEmail(email: String, password: String): Result<UserDto>
✏️ suspend fun signInWithGoogle(idToken: String): Result<UserDto>
fun signOut()
suspend fun updateFcmToken(token: String): Result<Unit>
fun observeCurrentUser(): Flow<UserDto?>
✏️ suspend fun checkNickname(nickname: String): Result<Boolean>      // true = 사용 가능
🆕 suspend fun updateNickname(newNickname: String): Result<String>   // 성공 시 저장된 닉네임
🆕 suspend fun updateProfileImage(imageUri: Uri): Result<String>     // 성공 시 새 프로필 사진 URL
```

### 4-2. `FirebaseFeedRepository`

```kotlin
✏️ suspend fun uploadWishImage(userId: String, imageUri: Uri): Result<String>          // 다운로드 URL
suspend fun createWishWithPointDeduction(wish: WishDto, pointCost: Int = 30): Result<String> // 새 wishId
fun observeWishes(category: String? = null, sortByPopular: Boolean = false): Flow<List<WishDto>>
✏️ fun observeWishFeed(
       currentUserId: String?,
       tab: HomeFeedTab = HomeFeedTab.All,                     // scope: FeedScope? 대체
       category: WishCategory? = null,
       sort: FeedSortOption = FeedSortOption.Newest
   ): Flow<List<Wish>>                                         // 마감·결과 확정·숨김 글 제외
✏️ fun observeWishById(wishId: String, currentUserId: String?): Flow<Wish?>             // 삭제 시 null, 접근 권한 만료 시 isAccessible = false
suspend fun toggleLikeWish(wishId: String, userId: String): Result<Boolean>            // true = 좋아요 상태
✏️ suspend fun submitVoteAndComment(
       wishId: String, voterId: String, voterNickname: String, voterProfileUrl: String,
       choice: String,                 // "BUY" | "BYE" (대소문자 무관)
       commentText: String = "", voteRewardPoints: Int = 10, commentRewardPoints: Int = 10
   ): Result<Int>                       // 이번 호출로 적립된 포인트
✏️ suspend fun voteWish(wishId: String, voterId: String, newChoice: VoteChoice, voterNickname: String = ""): Result<Int>
fun observeComments(wishId: String, currentUserId: String? = null): Flow<List<WishComment>>
✏️ suspend fun addComment(wishId: String, authorId: String, authorNickname: String, authorProfileUrl: String = "", content: String, voteChoice: String = "", commentRewardPoints: Int = 10): Result<String> // 결과 확정 후 실패 · 🆕 첫 댓글 +10P
✏️ suspend fun updateComment(wishId: String, commentId: String, authorId: String, newContent: String): Result<Unit>
✏️ suspend fun deleteComment(wishId: String, commentId: String, authorId: String): Result<DeletedCommentSnapshot> // 마감·결과 확정 후 실패
✏️ suspend fun restoreComment(snapshot: DeletedCommentSnapshot, requesterId: String): Result<Unit>             // 마감·결과 확정 후 실패
suspend fun deleteWish(wishId: String, authorId: String): Result<Unit>
✏️ suspend fun getHiddenWishes(userId: String): Result<List<Wish>>                     // NotInterestedScreen, isAccessible 포함
✏️ suspend fun getMyComments(userId: String): Result<List<OwnedComment>>               // MyCommentsScreen, wish.isAccessible 포함
✏️ suspend fun getMyVotedWishes(userId: String): Result<List<Wish>>                    // MyPage "My votes", 최근 투표순, 삭제된 위시 제외, isAccessible 포함
🆕 suspend fun getLikedWishes(userId: String): Result<List<Wish>>                      // MyPage "Liked", 위시 작성 최신순, isAccessible 포함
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
   ): Result<Int>                                               // 적립 포인트 (재등록/수정 시 0), RESULT 알림은 볼 수 있는 투표자에게만
fun observeAlerts(userId: String): Flow<List<AlertDto>>                                 // 최신순
suspend fun markAlertAsRead(userId: String, alertId: String): Result<Unit>
suspend fun hideWish(userId: String, wishId: String): Result<Unit>
suspend fun unhideWish(userId: String, wishId: String): Result<Unit>
✏️ suspend fun reportTarget(reporterId: String, targetType: String, targetId: String, wishId: String = "", reason: String): Result<String> // WISH 신고 시 작성자의 모든 위시 숨김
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
- 🆕 **프로필 사진**: 가입 화면에서 고른 사진의 `Uri`(Photo Picker 결과 등)를 `signUpWithEmail(..., profileImageUri = uri)`로 **그대로** 넘기세요. 직접 업로드하거나 `content://` 주소를 문자열로 저장하지 마세요(로그인 전에는 Storage 업로드가 규칙상 막혀 있고, 로컬 주소는 다른 기기에서 열리지 않습니다).
  - 사진 업로드가 실패하면 **가입도 실패**합니다(`Could not upload the profile photo. Please try again.`). Auth 계정과 올라간 사진은 자동 삭제되므로 같은 이메일로 다시 시도하면 됩니다.
  - 네트워크 오류 등으로 이 삭제까지 실패해 Auth 계정만 남을 수 있습니다. 이때도 **같은 이메일·비밀번호로 다시 가입하면 남은 계정을 이어받아 가입이 완료**됩니다. 다른 비밀번호로 가입하면 기존처럼 이메일 중복 오류가 납니다.
  - JPEG·PNG·WebP 등 원본 형식 그대로 올라갑니다. 이미지가 아닌 파일은 `Please choose an image file for your profile photo.`로 실패합니다(계정 생성 전에 검사).
  - 사진 없이 가입하려면 `profileImageUri`를 생략하세요.
  - 가입 후 사진 변경은 `updateProfileImage(uri)`. **`users` 문서의 `profileImageUrl`을 직접 바꾸지 마세요.**
  - 이미 작성한 위시·댓글의 `authorProfileUrl`은 작성 당시 값이라 사진을 바꿔도 그대로입니다. 그 URL이 깨지지 않도록 이전 사진은 Storage에서 지우지 않습니다.

### 5-2. 피드 · 정렬

```kotlin
// HomeFeedViewModel: Mock의 getWishes() + filterAndSortWishes() 대신 Flow 구독
feedRepository.observeWishFeed(
    currentUserId = uid,
    tab = uiState.tab,                           // HomeFeedTab.Following / All
    category = uiState.category.toWishCategoryOrNull(), // FeedCategoryFilter.All -> null
    sort = uiState.sort
).collect { wishes -> /* allWishes = wishes */ }
```

- `tab`, `category`, `sort`가 바뀌면 **기존 수집 Job을 취소하고 다시 구독**하세요 (`flatMapLatest` 권장).
- 반환 목록은 이미 숨김 글이 빠지고 정렬된 상태입니다. 클라이언트에서 다시 정렬할 필요가 없습니다.
- **Following 탭**: 내가 팔로우한 사람의 글(Everyone + Followers). **내 글은 나오지 않습니다.**
- **All 탭**: 모든 Everyone 글 + 내가 팔로우한 사람의 Followers 글 + 내 글.
- **두 탭 모두 마감된 글과 구매 결과가 등록된 글은 나오지 않습니다.** 마감 시각이 지나면 1분 안에 목록에서 빠집니다.
- 첫 실행 기본 탭은 `All`, 이후에는 마지막으로 선택한 탭을 DataStore 등에 저장해 복원하세요(백엔드 저장 없음).
- Following 탭이 비어 있으면 안내 문구(예: `Follow people to see their wishes here.`)를 보여주세요.
- 카드의 공개 범위 표시는 `wish.visibility == WishVisibility.Followers`일 때만 붙이세요(Everyone 글은 표시 없음).
- `localVote`에 내 투표가 들어 있으므로 Buy/Bye 버튼 선택 상태를 그대로 그리면 됩니다.

### 5-3. 투표 · 포인트 · 마감

| 상황 | 동작 | 반환값 |
|---|---|---|
| 최초 투표 | 카운트 +1, 포인트 적립, 작성자에게 VOTE 알림 | `10` (댓글 포함 시 `20`) |
| Buy ↔ Bye 전환 | 이전 -1 / 새 선택 +1, **포인트·알림 없음** | `0` |
| 같은 선택 재투표 | 변화 없음 | `0` |
| **마감 이후** | **실패** `"Voting has ended for this wish."` | `Result.failure` |
| **구매 결과 확정 후** | **실패** `"Voting is closed because the result has been posted."` (신규·변경 모두) | `Result.failure` |
| **볼 수 없는 Followers 글** | **실패** `"This wish is only visible to followers."` | `Result.failure` |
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
- 마감은 Repository가 단말 시각으로, **Firestore 규칙이 서버 시각(`request.time`)으로** 한 번 더 검사합니다. 단말 시계가 서버보다 늦으면 Repository를 통과해도 규칙에서 `PERMISSION_DENIED`로 실패할 수 있습니다.
- UI에서는 `endsAt <= now`이거나 `purchaseStatus != Voting`이면 Buy/Bye 버튼을 비활성화하세요.
- 🆕 **투표 포인트와 댓글 포인트는 따로 지급됩니다** (순서 상관없음).
  - 투표: 위시마다 **첫 투표만** +10P (`Voted`). Buy ↔ Bye 전환은 0P.
  - 댓글: 위시마다 **첫 댓글만** +10P (`Commented`). 투표 여부와 상관없고, `addComment`로 써도 받습니다.
  - 댓글을 지우고 다시 써도 다시 받지 않고, 본인 위시에 쓴 댓글은 0P입니다.
  - 투표와 첫 댓글을 모두 하면 합계 +20P이고, 포인트 내역은 `Voted`와 `Commented` 두 건으로 남습니다. (`Voted and commented`는 더 이상 생기지 않습니다.)
- 투표와 댓글을 따로 보내려면 `voteWish` + `addComment`를 쓰세요. `submitVoteAndComment(choice, commentText)`도 같은 규칙으로 동작하며, 반환값은 투표와 댓글 포인트의 합계입니다.
- `addComment`의 반환값은 그대로 `commentId`입니다. 적립된 포인트는 `observeCurrentUser` / `observePointHistory`에 반영됩니다.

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

- **댓글 작성 조건**: 구매 결과가 확정되면 `"Comments are closed because the result has been posted."`로 실패합니다. 결과 확정 전이라면 마감 후에도, 위시 작성자 본인도 댓글을 쓸 수 있습니다.
- **댓글 수정 · 삭제 · Undo 조건**: 구매 결과가 확정되면 `updateComment`는 `"Comments can no longer be edited after the result is posted."`, `deleteComment`는 `"Comments can no longer be deleted after the result is posted."`, `restoreComment`는 `"Comments can no longer be restored after the result is posted."`로 실패합니다. 이때는 수정·삭제 버튼을 숨기세요. 결과 확정 전이라면 마감 후에도 모두 허용됩니다.
- **`commentCount`는 서버가 관리**합니다. Mock의 `incrementCommentCount` / `decrementCommentCount` 호출은 제거하세요.
- 같은 스냅샷으로 `restoreComment`를 두 번 호출해도 댓글·카운트가 중복되지 않습니다.
- 댓글 목록은 `observeComments(wishId, currentUserId = uid)`로 구독하면 `isOwnedByCurrentUser`가 채워집니다.
- **AI 요약**: 상세 화면 진입 시 `summarizeWishComments(wishId)` 호출 → 결과 문자열을 표시하세요.
  - Cloud Function `summarizeWishComments`가 OpenAI로 요약을 만들고 위시에 캐시합니다. 앱에는 API 키가 없습니다.
  - 요약이 최신이면 캐시를 바로 반환하므로 매번 호출해도 됩니다. 새로 만들 때는 몇 초 걸릴 수 있으니 로딩 표시를 넣어주세요.
  - 댓글 작성·수정·삭제·복구 시 Repository가 `aiSummaryUpdatedAt = 0`으로 캐시를 무효화하므로, 다음 호출에서 자동으로 다시 생성됩니다. 요약 생성 중에 댓글이 바뀌면 그 요약은 캐시에 저장하지 않습니다.
  - "다시 요약" 버튼이 있다면 `forceRefresh = true`. 과금 보호를 위해 마지막 요약 후 1분 안에는 캐시를 그대로 돌려줍니다.
  - 결과 예시: 영어 2~3문장 (예: `Most people lean Buy because you would use them daily, while a few ask whether you already own a similar pair.`) / 댓글 없음: `No comments to summarize yet.`
  - 실패 시 `Result.failure`의 메시지: `Could not summarize the comments. Please try again.` · `This wish is only visible to followers.` · `Wish not found.` · `Please sign in to continue.`

### 5-6. 구매 확정 · 알림

- 구매 후기 화면에서 `completePurchaseReview(wishId, uid, rating, review, finalStatus = "BOUGHT" | "NOT_BOUGHT")`.
  - 마감일이 없거나 마감 전인 위시도 작성자가 원하는 시점에 등록할 수 있습니다.
  - **최초 1회**만 `+15P` 및 RESULT 알림. 이후 호출은 후기 수정으로 처리되며 `0` 반환.
  - RESULT 알림 대상: Everyone 글은 투표자 전원, Followers 글은 **등록 시점에 작성자를 팔로우 중인 투표자**만.
  - 네트워크 오류 후 재요청해도 상태(`status`)를 트랜잭션 안에서 확인하므로 포인트·알림이 중복되지 않습니다(두 번째 호출은 후기 수정).
  - 작성자가 아니면 실패: `"Only the author can post the purchase result."`
- 알림 화면: `observeAlerts(uid)` 구독 → §3-4 매핑 → 항목을 열 때 `markAlertAsRead(uid, alertId)`.

### 5-7. 마이페이지 · 프로필 · 숨김 · 신고

| 화면 | 호출 |
|---|---|
| MyCommentsScreen | `getMyComments(uid)` → `OwnedComment(commentId, wish, content)` |
| MyPage "My votes" 탭 | `getMyVotedWishes(uid)` → `Wish.localVote`가 내 선택 (Buy/Bye 전환 시각 기준 최신순) |
| MyPage "Liked" | 🆕 `getLikedWishes(uid)` → 위시 작성 최신순 (좋아요 시각은 저장하지 않음) |
| WishDetailScreen | `observeWishById(wishId, uid)` 구독 → `null`이면 삭제된 위시, `isAccessible == false`이면 접근 불가 화면 |
| NotInterestedScreen | `getHiddenWishes(uid)` (최근 숨김순) / 해제 `unhideWish(uid, wishId)` |
| 카드 메뉴 "Not interested" | `hideWish(uid, wishId)` → 피드 Flow에서 자동 제외 |
| UserProfileScreen | `getUserWishesAndReviews(userId = 대상, viewerId = uid)` |
| 신고 | `reportTarget(uid, targetType = "WISH" | "COMMENT", targetId, wishId, reason)` → WISH 신고는 작성자를 `reportedUsers`에 기록 → 피드 Flow에서 그 작성자의 글이 즉시 사라지고, 프로필·Liked·My votes·Not interested 조회에서도 빠짐. Not interested에는 추가되지 않으며 Undo 없음. COMMENT 신고는 숨김 없음 |
| Points | `observePointHistory(uid)` |
| Friends | `toggleFollow(uid, targetId)`, `getUsersByIds(ids)` — 검색창은 팔로잉/팔로워 목록 안에서 닉네임을 로컬 필터링 (전체 유저 검색 API 없음) |

> `getMyComments` / `getMyVotedWishes` / `getLikedWishes` / `getHiddenWishes` / `getUserWishesAndReviews`는 **1회 조회(suspend)** 입니다. 화면 진입 시 또는 당겨서 새로고침 시 다시 호출하세요.

### 5-8. 접근 권한이 만료된 위시 (`isAccessible == false`)

내가 참여했던 Followers 글의 작성자를 언팔하면 그 글을 더 볼 수 없습니다. 이때도 투표·댓글 기록은 그대로 남습니다.

- My votes / My comments / Liked / Not interested 목록에는 **행을 그대로 보여주되**, `wish.isAccessible == false`이면 **눌러도 상세로 이동하지 마세요.** 잠금 아이콘과 `This wish is only visible to followers.` 같은 안내를 권장합니다.
- 다시 팔로우하면 다음 조회부터 `isAccessible = true`로 돌아옵니다.
- 상세 화면을 이미 열어둔 상태에서 언팔하면 `observeWishById`가 `isAccessible = false`를 다시 방출합니다.
- 이 상태에서 투표나 댓글을 시도하면 `"This wish is only visible to followers."`로 실패합니다.
- 홈과 프로필에는 처음부터 나오지 않습니다.
- 이미 받은 RESULT 알림은 그대로 남습니다(알림 안에서 결과를 펼쳐 보여주므로 상세 이동이 필요 없음).

---

## 6. 에러 메시지 목록

UI에 그대로 노출해도 되는 영문 메시지입니다. (현재 타입화된 에러 코드는 없으므로 분기가 필요하면 메시지 문자열로 비교하세요.)

| 영역 | 메시지 |
|---|---|
| 닉네임 | `Nickname is required.` · `Nickname must be 2-10 characters.` · `Nickname cannot contain '/' or be a reserved name.` · `This nickname is already taken.` |
| 인증 | `Sign in failed.` · `Google sign in failed.` · `User profile not found.` · `You are not signed in.` · `Could not load the user after sign up.` · `Could not assign a unique nickname. Please try again.` · `Could not upload the profile photo. Please try again.` · `Please choose an image file for your profile photo.` |
| 위시 | `Wish not found.` · `Not enough points. (Balance: {n}P, required: {m}P)` · `You can only delete your own wishes.` |
| 투표 | `Vote choice must be BUY or BYE.` · `Voting has ended for this wish.` · `Voting is closed because the result has been posted.` · `You cannot vote on your own wish.` |
| 공개 범위 | `This wish is only visible to followers.` (투표 · 댓글 작성 · AI 요약) |
| AI 요약 | `Could not summarize the comments. Please try again.` · `Please sign in to continue.` |
| 댓글 | `Please enter a comment.` · `Please enter the updated comment.` · `Comment not found.` · `You can only edit your own comments.` · `You can only delete your own comments.` · `You can only restore your own comments.` · `Comments are closed because the result has been posted.` · `Comments can no longer be edited after the result is posted.` · `Comments can no longer be deleted after the result is posted.` · `Comments can no longer be restored after the result is posted.` |
| 구매 확정 | `Final status must be BOUGHT or NOT_BOUGHT.` · `Only the author can post the purchase result.` |
| 소셜 | `You cannot follow yourself.` · `Current user profile not found.` · `Target user profile not found.` · `Please enter a reason for the report.` · `You cannot report your own wish.` |

포인트 내역 `reason` 값: `Sign-up welcome bonus`(+200) · `Wish posted ({title})`(-30) · `Voted`(+10) · 🆕 `Commented`(+10) · `Purchase review bonus`(+15)

---

## 7. Firestore 데이터 구조 요약

```
nicknames/{nicknameKey}            { uid, nickname, createdAt }            # 누구나 단건 get, list 불가
users/{uid}                        UserDto                                 # 로그인 사용자 read
  ├─ pointHistory/{id}             PointHistoryDto                         # 본인만
  ├─ userVotes/{wishId}            VoteDto                                 # 본인만
  ├─ commentRewards/{wishId}       { wishId, rewardedAt }                  # 본인만, 생성만 (댓글 포인트 1회 지급 기록)
  ├─ hiddenWishes/{wishId}         { wishId, hiddenAt }                    # 본인만
  ├─ reportedUsers/{authorUid}     { userId, reportedAt }                  # 본인만, 삭제 불가
  └─ alerts/{alertId}              AlertDto                                # 수신자만 read, isRead만 수정
wishes/{wishId}                    WishDto                                 # 작성자 전체 수정, 타인은 카운터/좋아요만. AI 요약은 Cloud Function만 (클라이언트는 aiSummaryUpdatedAt = 0 무효화만)
  ├─ votes/{voterUid}              VoteDto                                 # 본인 투표만 작성, 위시 작성자 불가, 마감(서버 시각)·결과 확정 후 불가
  └─ comments/{commentId}          CommentDto                              # 본인 댓글만 작성/수정(content)/삭제 (모두 결과 확정 후 불가)
reports/{reportId}                 { reporterId, targetType, targetId, wishId, reportedUserId, reason, status: "PENDING", createdAt }  # 생성만

Storage
wish_images/{uid}/{uuid}.{ext}     # 로그인 read, 본인 write, image/* < 5MB
profile_images/{uid}/{uuid}.{ext}  # 로그인 read, 본인 write, image/* < 5MB
```

배포된 인덱스: `comments`(컬렉션 그룹) `authorId` 단일 필드 + `authorId ASC, createdAt DESC`, `wishes` `authorId ASC, createdAt DESC`.
`getLikedWishes`(`likedUserIds` array-contains)와 `sendEndingAlerts`(`deadlineMillis` 범위)는 자동 단일 필드 인덱스로 동작하므로 인덱스 추가가 없습니다.

Cloud Functions (`functions/`):
- `sendEndingAlerts` — 10분마다 실행, 마감 1시간 이내 위시 작성자에게 ENDING 알림 생성 후 `endingAlertSent = true`.
- `summarizeWishComments` (callable) — OpenAI로 댓글 요약 생성 후 `aiCommentSummary` · `aiSummaryUpdatedAt` 저장. 배포 전 키 등록이 필요합니다:
  ```bash
  firebase functions:secrets:set OPENAI_API_KEY   # 프롬프트에 키 입력. 코드·파일에 키를 넣지 마세요
  ```
  모델 기본값은 `gpt-4o-mini`이며, `functions/.env`에 `OPENAI_MODEL=...`을 넣으면 코드 수정 없이 바꿀 수 있습니다.
  `functions/.env`는 비밀이 아닌 설정이라 **커밋해서 팀이 같은 모델로 배포**하도록 합니다(배포 시 자동으로 읽힘). 키는 절대 `.env`에 넣지 말고 Secret으로만 관리하며, 로컬 전용 값은 git에 올라가지 않는 `functions/.env.local` · `functions/.secret.local`에 둡니다.

---

## 8. 알려진 제약 / 추후 작업

| 항목 | 현재 상태 | 영향 |
|---|---|---|
| 닉네임 변경 전파 | `wishes.authorNickname`, `comments.authorNickname`은 작성 당시 값 | 닉네임 변경 후 과거 글/댓글은 이전 닉네임으로 표시 |
| ENDING 알림 | Cloud Function이 10분 주기로 생성 | 마감 1시간 전 알림이 최대 10분 늦을 수 있음. 앱 푸시(FCM)는 없음 |
| 포인트 무결성 | 클라이언트가 트랜잭션으로 직접 증감 | 악의적 클라이언트의 조작은 규칙만으로 차단 불가 (Cloud Functions 이전 필요) |
| 마감 판정 | Repository는 단말 시각, Firestore 규칙은 서버 시각 | 단말 시계를 조작해도 마감 후 투표는 규칙에서 거부됨 (오류 메시지는 `PERMISSION_DENIED`) |
| 공개 범위 서버 강제 | 규칙은 위시 읽기를 로그인 사용자 전체에 허용 | Followers 글은 앱 화면에서만 걸러짐 (정책 문서 6장, 현 상태 유지) |
| Liked 정렬 | 좋아요 시각을 저장하지 않음 | Liked 목록은 좋아요 순서가 아니라 위시 작성 최신순 |
| AI 요약 | 상세 진입 시 필요할 때만 OpenAI 호출 (캐시 · forceRefresh 1분 제한) | 댓글이 자주 바뀌는 위시는 진입할 때마다 호출될 수 있음. 사용자별 호출 제한은 없음 |
| 업로드 실패 이미지 정리 | 없음 | 위시 작성 실패 시 Storage에 고아 파일 |
| RESULT 알림 | 투표자 목록을 트랜잭션 직전에 조회 | 결과 등록 직전 수 ms 내 투표자는 누락 가능 (마감 후 등록 시 무관) |
| RESULT 알림 수 | 결과 등록 트랜잭션 한 번에 모든 알림을 씀 | Firestore 트랜잭션 쓰기 한도(500) 때문에 투표자가 약 500명에 가까우면 결과 등록이 실패 |

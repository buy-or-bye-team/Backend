# Backend QA Guide (기능 테스트 · QA 시나리오 체크리스트)

> 대상 브랜치: `main` (공개 범위 · 피드 정책 반영: `feat/follow-visibility-policy`) · Firebase 프로젝트: `buy-or-bye-12a4b`
> 관련 문서: [BACKEND_INTEGRATION_GUIDE.md](BACKEND_INTEGRATION_GUIDE.md)

## 0. 공통 준비

### 0-1. 자동 테스트 (먼저 통과 확인)

```bash
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"   # Windows Git Bash 기준, 필요 시
./gradlew testDebugUnitTest assembleDebug
(cd functions && npm ci && npm test)   # Cloud Functions(ENDING 알림 · AI 요약) 단위 테스트
```

| 테스트 클래스 | 개수 | 검증 범위 |
|---|---|---|
| `NicknamePolicyTest` | 9 | 닉네임 검증, key 정규화, Google 기본 닉네임 후보 |
| `FeedLogicTest` | 20 | 투표 전환 카운트, 최초 1회 포인트, 본인 글 투표 차단, 마감 판정, 알림 문구, 내 투표 목록 정렬·삭제 위시 제외 |
| `FeedPolicyTest` | 10 | 열람 권한(팔로우 방향), Following/All 탭, 마감·결과 확정 글 홈 제외, RESULT 알림 대상 |
| `FeedSortingTest` | 8 | 6종 정렬, 동점 id 정렬, 빈 목록 |
| `FirestoreMappersTest` | 19 | 다중 이미지(≤5), USD 기본값, 센트 단위, AI 요약 필드, 후기 매핑, 공개 범위 저장 값, 결과 상태, 좋아요·접근 플래그 |
| `functions/endingAlerts.test.js` | 5 | ENDING 알림 대상(1시간 이내·진행 중·미발송), 문구, AlertDto 필드 |
| `functions/commentSummary.test.js` | 8 | AI 요약 열람 권한, 캐시 신선도, forceRefresh 1분 제한, 댓글 선택(최근 100개·빈 댓글 제외), 댓글 지문(수정·삭제·추가 감지), 프롬프트(JSON 데이터·길이 제한), OpenAI 요청·실패 처리 |

아래 수동 시나리오는 **Firebase 콘솔(Firestore / Storage / Authentication)** 에서 DB 상태를 직접 확인하며 진행합니다.

### 0-2. 테스트 계정

| 계정 | 역할 | 초기 포인트 |
|---|---|---|
| **A** | 위시 작성자 | 가입 직후 200P |
| **B** | 투표자 (A를 팔로우) | 200P |
| **C** | 투표자 (팔로우 없음) | 200P |

> 이 문서의 "마감"은 `deadlineMillis`가 지난 상태, "결과 확정"은 `status`가 `BOUGHT`/`NOT_BOUGHT`인 상태입니다. 두 경우 모두 "닫힌 위시"로 부릅니다.

### 0-3. 체크 표기

- `결과` 칸에 ✅ 통과 / ❌ 실패 / ⏭ 보류 를 기록하고, 실패 시 재현 절차와 스크린샷을 이슈로 남깁니다.
- "포인트" 열은 **해당 사용자의 `users/{uid}.points` 변화량**과 `pointHistory`에 생성되는 문서를 의미합니다.

---

## 1. 인증 / 닉네임 예약

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 (반환값 / UI) | 기대 DB 상태 · 포인트 | 결과 |
|---|---|---|---|---|---|---|
| AUTH-01 | 이메일 회원가입 성공 | `mina` 미사용 | 로그아웃 상태에서 `checkNickname("mina")` → `signUpWithEmail(email, pw, "mina")` | `checkNickname` = `true`, 가입 `Result.success(UserDto)` | `nicknames/mina` = `{uid: A, nickname: "mina"}` · `users/A.points = 200` · `pointHistory` +200 `Sign-up welcome bonus` | |
| AUTH-02 | 대소문자 무시 중복 | AUTH-01 완료 | 로그아웃 상태에서 `checkNickname("MINA")`, `checkNickname(" Mina ")` | 둘 다 **`false`** (사용 불가) | 변화 없음 | |
| AUTH-03 | 중복 닉네임으로 가입 시도 | `mina` 예약됨 | `signUpWithEmail(새 이메일, pw, "Mina")` | `Result.failure` `This nickname is already taken.` | **Authentication에 새 계정이 남지 않음** · `users` 문서 생성 안 됨 | |
| AUTH-04 | 확인 후 선점 경쟁 | 두 단말 | 단말1·2 모두 `checkNickname("joon")` = true → 단말1 가입 → 단말2 가입 | 단말2 `This nickname is already taken.` | 단말2용 Auth 계정 자동 삭제 · `nicknames/joon.uid` = 단말1 | |
| AUTH-05 | 닉네임 형식 오류 | – | `checkNickname("a")`, `("abcdefghijk")`, `("a/b")`, `("__ab__")`, `("  ")` | 각각 `Nickname must be 2-10 characters.` ×2, `Nickname cannot contain '/' or be a reserved name.` ×2, `Nickname is required.` | 변화 없음 | |
| AUTH-06 | 로그인 | AUTH-01 | `signInWithEmail(email, pw)` / 잘못된 비번 | 성공 시 `UserDto` / 실패 시 Firebase 오류 메시지 | – | |
| AUTH-07 | Google 첫 로그인 닉네임 자동 배정 | 표시 이름 "Mina Kim", `minakim` 미사용 | `signInWithGoogle(idToken)` | `UserDto.nickname = "MinaKim"` | `nicknames/minakim` 생성 · 200P + `Sign-up welcome bonus` | |
| AUTH-08 | Google 자동 배정 충돌 | `minakim` 이미 예약 | 다른 Google 계정(표시 이름 "Mina Kim")으로 첫 로그인 | 닉네임 = `MinaK_xxxx` (uid 앞 4자) | 해당 key로 `nicknames` 생성 | |
| AUTH-09 | 닉네임 변경 | A 로그인, `theo` 미사용 | `updateNickname("theo")` | `Result.success("theo")` | `nicknames/theo` 생성 · `nicknames/mina` **삭제** · `users/A.nickname = "theo"` | |
| AUTH-10 | 대소문자만 변경 | A 닉네임 `theo` | `updateNickname("Theo")` | 성공 | `nicknames/theo` 유지 · `users/A.nickname = "Theo"` | |
| AUTH-11 | 이미 사용 중인 닉네임으로 변경 | B 닉네임 `jisoo` | A가 `updateNickname("JISOO")` | `This nickname is already taken.` | A의 닉네임·예약 변화 없음 | |
| AUTH-12 | 본인 닉네임 재확인 | A 로그인 (`theo`) | `checkNickname("theo")` | `true` (본인 예약은 사용 가능) | – | |
| AUTH-13 | 기존 계정 예약 마이그레이션 | `nicknames` 없이 `users`만 있는 레거시 계정 | 해당 계정으로 로그인 | 로그인 성공 | `nicknames/{key}` 자동 생성 (이미 타인 예약 시 건너뜀) | |
| AUTH-14 | 규칙: 닉네임 직접 수정 차단 | A 로그인 | 클라이언트에서 `users/A`의 `nickname`만 직접 `update` | `PERMISSION_DENIED` | 변화 없음 | |
| AUTH-15 | 규칙: 닉네임 목록 조회 차단 | 로그아웃 | `nicknames` 컬렉션 `get()` (list) | `PERMISSION_DENIED` | – | |
| AUTH-16 | 프로필 사진과 함께 가입 | 갤러리 사진 선택 | `signUpWithEmail(email, pw, "pia", profileImageUri = uri)` | `UserDto.profileImageUrl` = `https://firebasestorage...` | Storage `profile_images/{uid}/{uuid}.{ext}` (JPEG면 `.jpg`) 생성 · `users/{uid}.profileImageUrl` 동일 URL · 다른 기기에서도 사진 표시 | |
| AUTH-17 | 사진 업로드 실패 시 가입 실패 | 오프라인 전환 또는 5MB 이상 사진 | AUTH-16과 동일 | `Result.failure` `Could not upload the profile photo. Please try again.` | **Authentication에 새 계정이 남지 않음** · `users`·`nicknames` 생성 안 됨 · Storage에 사진 없음 · 같은 이메일로 재가입 가능 | |
| AUTH-18 | 사진 없이 가입 | – | `profileImageUri` 생략 | 가입 성공 | `profileImageUrl = ""` | |
| AUTH-19 | 프로필 사진 변경 | AUTH-16 | `updateProfileImage(새 uri)` | 새 URL 반환 | `users/{uid}.profileImageUrl` 갱신 · **이전 사진은 Storage에 남음** (기존 위시·댓글의 `authorProfileUrl`이 계속 표시됨) | |
| AUTH-20 | PNG/WebP 사진 | PNG 또는 WebP 사진 선택 | AUTH-16과 동일 | 가입 성공 · 사진 정상 표시 | Storage 파일 확장자·Content-Type이 원본과 같음 (`.png` / `image/png`) | |
| AUTH-21 | 이미지가 아닌 파일 | PDF 등 선택 | AUTH-16과 동일 | `Please choose an image file for your profile photo.` | Authentication에 계정이 만들어지지 않음 | |
| AUTH-22 | 롤백 실패 후 재가입 | Authentication에만 계정이 있고 `users` 문서 없음 (콘솔에서 `users` 문서 삭제로 재현) | 같은 이메일·비밀번호로 `signUpWithEmail` | 가입 성공 (같은 uid) | `users`·`nicknames`·포인트 내역 생성 | |
| AUTH-22b | 기존 회원 이메일로 가입 | AUTH-01 계정 | 같은 이메일, 같거나 다른 비밀번호로 `signUpWithEmail` | 이메일 중복 오류 · 로그인 상태 아님 | 변화 없음 | |

## 2. 피드 / 6종 정렬

**사전 데이터** (A 작성, 모두 USD):

| wish | price (센트) | Buy/Bye | 생성 | 마감 | 공개 |
|---|---|---|---|---|---|
| W1 AirPods | 24900 | 62/38 (100) | 4시간 전 | +2시간 | ALL |
| W2 Keyboard | 8900 | 45/15 (60) | 2시간 전 | +1일 | ALL |
| W3 Headphones | 12900 | 30/20 (50) | 3시간 전 | +12시간 | ALL |
| W4 Vacuum | 19900 | 70/130 (200) | 1시간 전 | +3일 | ALL |
| W5 Sticker | 500 | 0/0 (0) | 5시간 전 | 없음 | ALL |
| W6 Friends only | 1000 | 0/0 | 30분 전 | 없음 | FRIENDS |

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 | 기대 DB 상태 | 결과 |
|---|---|---|---|---|---|---|
| FEED-01 | EndingSoon | 위 데이터 | `observeWishFeed(C, All, null, EndingSoon)` | W1, W3, W2, W4, **W5(마감 없음은 맨 뒤)** | – | |
| FEED-02 | Newest | 〃 | `sort = Newest` | W4, W2, W3, W1, W5 | – | |
| FEED-03 | MostVotes | 〃 | `sort = MostVotes` | W4, W1, W2, W3, W5 | – | |
| FEED-04 | FewestVotes | 〃 | `sort = FewestVotes` | W5, W3, W2, W1, W4 | – | |
| FEED-05 | PriceHighToLow | 〃 | `sort = PriceHighToLow` | W1, W4, W3, W2, W5 | – | |
| FEED-06 | PriceLowToHigh | 〃 | `sort = PriceLowToHigh` | W5, W2, W3, W4, W1 | – | |
| FEED-07 | 동점 정렬 안정성 | 가격·투표·시간이 같은 위시 2개 | 각 정렬 적용, 여러 번 새로고침 | 항상 `wishId` 오름차순으로 같은 순서 | – | |
| FEED-08 | Following 탭 (팔로워) | B가 A 팔로우 | `observeWishFeed(B, Following)` | **W1~W6 모두** 노출 (Everyone + Followers) | – | |
| FEED-09 | 비팔로워 | C는 A 팔로우 안 함 | `observeWishFeed(C, Following)` / `observeWishFeed(C, All)` | 빈 목록 / W1~W5 (**W6 미노출**) | – | |
| FEED-09b | All 탭 (팔로워) | B가 A 팔로우 | `observeWishFeed(B, All)` | W1~W6 모두 | – | |
| FEED-09c | 내 글 노출 | A 로그인 | `observeWishFeed(A, All)` / `observeWishFeed(A, Following)` | All: **W1~W6 (내 글 포함)** / Following: **빈 목록 (내 글 제외)** | – | |
| FEED-09d | 마감 글 홈 제외 | W7 `deadlineMillis` = 과거 | 두 탭 모두 조회 | **W7 미노출** · `getUserWishesAndReviews(A, B)`에는 W7 포함 | – | |
| FEED-09e | 결과 확정 글 홈 제외 | W4 결과 등록 (RES-04) | 두 탭 모두 조회 | **W4 미노출** · 프로필에는 포함 | – | |
| FEED-09f | 마감 시각 경과 자동 반영 | 마감 2분 남은 위시를 피드에서 보는 중 | 화면을 켜둔 채 마감 시각까지 대기 | 마감 후 **1분 안에** 목록에서 사라짐 (재구독 불필요) | – | |
| FEED-09g | 언팔 즉시 반영 | B가 Following 탭에서 W6 보는 중 | `toggleFollow(B, A)`로 언팔 | W1~W6 즉시 사라짐 (All 탭에서는 W6만 사라짐) | – | |
| FEED-10 | 카테고리 필터 | W4 = Home | `category = WishCategory.Home` | W4만 | – | |
| FEED-11 | 실시간 반영 | B 피드 구독 중 | C가 W2에 투표 | B 화면 W2 카운트 자동 갱신, 정렬 즉시 재적용 | `wishes/W2.buyCount` 증가 | |
| FEED-12 | 비로그인 피드 차단 | 로그아웃 | `observeWishFeed(null)` 구독 | Flow가 `PERMISSION_DENIED`로 종료 | – | |
| FEED-13 | 다중 이미지 / USD 매핑 | `imageUrls` 7개(빈 값 1개 포함), `currencyCode = ""` | 피드 조회 | `photoUriStrings` 5개 · `currencyCode = "USD"` · 가격 $249 표시 | – | |

## 3. 위시 작성 / 투표 / 포인트 / 마감 차단 / 상세 / 내 투표

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 | 기대 DB 상태 · 포인트 | 결과 |
|---|---|---|---|---|---|---|
| WISH-01 | 위시 작성 (30P 차감) | A 200P | 이미지 2장 업로드 → `createWishWithPointDeduction(dto)` | 새 `wishId` 반환 | `wishes/{id}` 생성 (`imageUrls` 2개, `imageUrl` = 첫 장, `currencyCode = USD`, `status = VOTING`) · A **-30P** · `Wish posted ({title})` | |
| WISH-02 | 포인트 부족 | A 20P | 위시 작성 | `Not enough points. (Balance: 20P, required: 30P)` | 위시·내역 생성 안 됨, 포인트 그대로 | |
| WISH-03 | 위시 삭제 권한 | W1 작성자 A | B가 `deleteWish(W1, B)` / A가 `deleteWish(W1, A)` | B: `You can only delete your own wishes.` / A: 성공 | A 시도 후 `wishes/W1` 삭제 | |
| VOTE-01 | 최초 투표 | B 미투표, W1 마감 전 | `voteWish(W1, B, Buy)` | `Result.success(10)` | `W1.buyCount` +1 · `wishes/W1/votes/B` `{choice: BUY, updatedAt: 0}` · `users/B/userVotes/W1` · B **+10P** `Voted` · `users/A/alerts` 에 **VOTE** 알림 (`@{B} voted Buy on your wish`) | |
| VOTE-02 | 투표와 댓글을 각각 | C가 W1에 투표·댓글 없음 | `voteWish(W1, C, Bye)` → `addComment(W1, C, ..., "Do you need it?", voteChoice = "BYE")` | `Result.success(10)` → `commentId` | `byeCount` +1 · 댓글 1개 · `commentCount` +1 · C **+10P** `Voted` + **+10P** `Commented` (내역 2건) · `users/C/commentRewards/W1` · A에게 VOTE 알림 | |
| VOTE-03 | Buy → Bye 전환 | VOTE-01 완료 | `voteWish(W1, B, Bye)` | `Result.success(0)` | `buyCount` -1, `byeCount` +1 · `votes/B.choice = BYE`, `updatedAt` > 0, `createdAt` 유지 · **포인트 변화 없음, 알림 생성 안 됨** | |
| VOTE-04 | Bye → Buy 재전환 | VOTE-03 완료 | `voteWish(W1, B, Buy)` | `0` | 카운트가 VOTE-01 직후와 같아짐 · 포인트·알림 없음 | |
| VOTE-05 | 같은 선택 재투표 | B = Buy | `voteWish(W1, B, Buy)` | `0` | 변화 없음 | |
| VOTE-06 | 전환 후 댓글 | B = Buy, B가 W1에 댓글 없음 | `voteWish(W1, B, Bye)` → `addComment(W1, B, ..., "Changed my mind")` | `0` → `commentId` | 카운트 전환 · 투표 포인트 없음 · 첫 댓글이므로 +10P `Commented` | |
| VOTE-07 | **마감 후 최초 투표 차단** | W7 `deadlineMillis` = 과거 | C가 `voteWish(W7, C, Buy)` | `Voting has ended for this wish.` | 변화 없음 (카운트·포인트·알림·votes 문서) | |
| VOTE-08 | **마감 후 전환 차단** | B가 마감 전 W7에 Buy | 마감 후 `voteWish(W7, B, Bye)` | `Voting has ended for this wish.` | `votes/B.choice` = BUY 유지 | |
| VOTE-09 | 마감 없음 | W5 `deadlineMillis = 0` | 언제든 투표 | 성공 | 정상 반영 | |
| VOTE-09b | **결과 확정 후 투표 차단** | W5 결과 등록 (마감 없음) | C가 `voteWish(W5, C, Buy)` | `Voting is closed because the result has been posted.` | 변화 없음 | |
| VOTE-09c | **결과 확정 후 전환 차단** | B가 W5에 Buy 후 결과 등록 | `voteWish(W5, B, Bye)` | `Voting is closed because the result has been posted.` | `votes/B.choice` = BUY 유지 | |
| VOTE-09d | 볼 수 없는 Followers 글 투표 차단 | C는 A 미팔로우 | `voteWish(W6, C, Buy)` | `This wish is only visible to followers.` | 변화 없음 | |
| VOTE-11 | 없는 위시 | – | `voteWish("no-such-id", B, Buy)` | `Wish not found.` | – | |
| VOTE-12 | **본인 글 투표 차단** | W1 작성자 A | A가 `voteWish(W1, A, Buy)` | `You cannot vote on your own wish.` | 변화 없음 (카운트·`votes`·`userVotes`·포인트·알림 모두) | |
| VOTE-12b | 본인 글 차단이 마감보다 우선 | A의 마감된 위시 W7 | A가 `voteWish(W7, A, Buy)` | `You cannot vote on your own wish.` | 변화 없음 | |
| VOTE-13 | 규칙: 타인 명의 투표 차단 | B 로그인 | `wishes/W1/votes/C` 문서 직접 쓰기 | `PERMISSION_DENIED` | – | |
| VOTE-14 | 규칙: 작성자 본인 투표 차단 | A 로그인, W1 작성자 A | 클라이언트 SDK로 `wishes/W1/votes/A` `{userId: A, choice: BUY}` 직접 쓰기 | `PERMISSION_DENIED` | 문서 생성 안 됨 | |
| VOTE-15 | 규칙: 서버 시각 마감 | B 단말 시계를 W1 마감 이후 → **이전**으로 되돌림 (W1은 실제로 마감됨) | `voteWish(W1, B, Buy)` | Repository는 통과하지만 규칙에서 `PERMISSION_DENIED` | 변화 없음 | |
| VOTE-16 | 규칙: 결과 확정 후 직접 쓰기 차단 | W5 결과 확정 | 클라이언트 SDK로 `wishes/W5/votes/C` 직접 쓰기 | `PERMISSION_DENIED` | 문서 생성 안 됨 | |
| DTL-01 | 상세 단건 구독 + 내 투표 | B가 W1에 Buy 투표 | `observeWishById(W1, B)` 구독 | `Wish` 1건 · `localVote = Buy` · `buyCount`/`byeCount`가 Firestore 값과 일치 | – | |
| DTL-02 | 미투표 / 비로그인 사용자 | C 미투표 | `observeWishById(W1, C)` / `observeWishById(W1, null)` | 둘 다 `localVote = null` (비로그인은 §1-3에 따라 규칙상 `PERMISSION_DENIED`로 종료) | – | |
| DTL-03 | 투표·전환 실시간 반영 | DTL-01 구독 중 | B가 `voteWish(W1, B, Bye)` | 구독 중인 Flow가 **재구독 없이** `localVote = Bye`, 카운트 전환된 값으로 갱신 | `votes/B`, `userVotes/W1` `choice = BYE` | |
| DTL-04 | 타인 투표 실시간 반영 | B가 W1 상세 구독 중 | C가 W1에 투표 | B 화면 카운트 자동 갱신 · B의 `localVote`는 그대로 | `W1` 카운트 증가 | |
| DTL-05 | 위시 삭제 시 null | B가 W1 상세 구독 중 | A가 `deleteWish(W1, A)` | Flow가 **`null`** 방출 → 화면에서 "삭제된 위시" 처리 | `wishes/W1` 삭제 | |
| DTL-06 | 없는 위시 | – | `observeWishById("no-such-id", B)` | 처음부터 `null` 방출 (오류 아님) | – | |
| DTL-07 | 상세에서 접근 권한 만료 | B가 W6 상세 구독 중 | `toggleFollow(B, A)`로 언팔 | Flow가 `isAccessible = false` 방출 → 접근 불가 화면 | – | |
| DTL-08 | 결과 상태 노출 | W4 결과 확정 | `observeWishById(W4, B)` | `purchaseStatus = NotBought` → 투표·댓글 버튼 비활성화 | – | |
| MYV-01 | 내 투표 목록 최신순 | B가 W2(Buy) → W3(Bye) → W4(Buy) 순서로 투표 | `getMyVotedWishes(B)` | W4, W3, W2 순서 · 각 `localVote` = Buy / Bye / Buy | `users/B/userVotes` 3건 | |
| MYV-02 | 전환 시각 반영 | MYV-01 완료 | `voteWish(W2, B, Bye)` 후 다시 조회 | **W2가 맨 앞으로** 이동 · `localVote = Bye` | `userVotes/W2.updatedAt` > 0, `createdAt` 유지 | |
| MYV-03 | 삭제된 위시 제외 | MYV-01 완료 | A가 `deleteWish(W3, A)` → `getMyVotedWishes(B)` | W3 미포함, 나머지 순서 유지 · 실패 아님 | `users/B/userVotes/W3` 문서는 남아 있어도 무방 | |
| MYV-04 | 투표 내역 없음 | 투표한 적 없는 신규 계정 D | `getMyVotedWishes(D)` | `Result.success(emptyList())` | – | |
| MYV-05 | 30개 초과 투표 | B가 위시 31개 이상에 투표 (테스트 데이터) | `getMyVotedWishes(B)` | 전부 반환 (`whereIn` 30개 단위 분할 조회) · 최신순 유지 | – | |
| MYV-06 | 규칙: 타인 투표 목록 차단 | C 로그인 | `getMyVotedWishes(B)` | `Result.failure` (`PERMISSION_DENIED`) | – | |
| ACC-01 | 언팔 후 My votes | B가 W6(Followers)에 투표 후 A 언팔 | `getMyVotedWishes(B)` | **W6 포함, `isAccessible = false`** · 나머지 `true` · UI에서 W6 행 탭 시 상세 이동 안 함 | `votes/B`, `userVotes/W6` 그대로 | |
| ACC-02 | 언팔 후 My comments | B가 W6에 댓글 후 A 언팔 | `getMyComments(B)` | W6 댓글 포함, `wish.isAccessible = false` | 댓글 그대로 | |
| ACC-03 | 다시 팔로우 | ACC-01 이후 `toggleFollow(B, A)` | `getMyVotedWishes(B)` | W6 `isAccessible = true` | – | |
| ACC-04 | 언팔 후 댓글 작성 차단 | ACC-01 | `addComment(W6, B, ...)` | `This wish is only visible to followers.` | 변화 없음 | |
| LIKE-01 | 좋아요 목록 | B가 W1, W2에 좋아요 | `getLikedWishes(B)` | W2, W1 (위시 작성 최신순) · 각 `isLikedByCurrentUser = true` | – | |
| LIKE-02 | 좋아요 취소 반영 | LIKE-01 후 `toggleLikeWish(W1, B)` | `getLikedWishes(B)` | W2만 | `W1.likedUserIds`에서 B 제거 | |
| LIKE-03 | 좋아요 목록 접근 권한 | B가 W6 좋아요 후 A 언팔 | `getLikedWishes(B)` | W6 포함, `isAccessible = false` | – | |

## 4. 댓글 / AI 요약 캐시 / Undo

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 | 기대 DB 상태 | 결과 |
|---|---|---|---|---|---|---|
| CMT-01 | 댓글 작성 | – | `addComment(W2, B, "jisoo", content = "Go for it")` | `commentId` 반환 · `observeComments` 맨 아래에 표시 | `comments/{id}` 생성 · `W2.commentCount` +1 · B **+10P** `Commented` (W2 첫 댓글) · `users/B/commentRewards/W2 {wishId, usedAt}` | |
| CMT-01b | 두 번째 댓글 | CMT-01 | `addComment(W2, B, ..., "One more")` | 성공 | 댓글 추가 · **포인트 없음** | |
| CMT-01c | 삭제 후 재작성 | CMT-01, B가 W2 댓글을 모두 삭제 | `addComment(W2, B, ...)` | 성공 | **포인트 없음** (`commentRewards/W2` 유지) | |
| CMT-01h | 기존 댓글 삭제 후 재작성 | 이 변경 전에 B가 W4에 댓글을 씀 (`commentRewards/W4` 없음) | B가 W4 댓글을 모두 삭제 → `addComment(W4, B, ...)` | 성공 | 삭제 시 `users/B/commentRewards/W4` 생성 · 재작성 시 **포인트 없음** | |
| CMT-01g | 삭제 Undo | CMT-01, B가 첫 댓글 삭제 | `restoreComment(snapshot, B)` | 성공 · 댓글 복구 | `commentCount` 원래대로 · **포인트 없음** (포인트 내역에 `Commented` 1건 그대로) | |
| CMT-01d | 본인 위시 댓글 | W2 작성자 A | `addComment(W2, A, ...)` | 성공 | **포인트 없음** · `users/A/commentRewards/W2`는 생성됨 | |
| CMT-01e | 댓글 먼저, 투표 나중 | C가 W3에 투표·댓글 없음 | `addComment(W3, C, ...)` → `voteWish(W3, C, Buy)` | `commentId` → `Result.success(10)` | C +10P `Commented` → +10P `Voted` (합계 +20P) | |
| CMT-01f | 규칙: 지급 기록 보호 | CMT-01 | B가 `users/B/commentRewards/W2` 삭제 / C가 조회 | `PERMISSION_DENIED` | 변화 없음 | |
| CMT-02 | 빈 댓글 | – | `addComment(..., content = "   ")` | `Please enter a comment.` | 변화 없음 | |
| CMT-03 | 본인 댓글 수정 | CMT-01 | `updateComment(W2, id, B, "Edited")` | 성공 | `content = "Edited"` · `W2.aiSummaryUpdatedAt = 0` | |
| CMT-04 | 타인 댓글 수정/삭제 | CMT-01 | C가 `updateComment` / `deleteComment` | `You can only edit your own comments.` / `You can only delete your own comments.` | 변화 없음 | |
| CMT-05 | 삭제 → Undo | 댓글 3개 중 가운데 삭제 | `deleteComment` → 스낵바 Undo → `restoreComment(snapshot, B)` | 삭제 시 `DeletedCommentSnapshot` 반환 · 복구 후 **원래 위치(가운데)** 에 표시 | 삭제: 문서 삭제, `commentCount` -1, `aiSummaryUpdatedAt = 0` / 복구: **같은 `commentId`·`createdAt`** 으로 재생성, `commentCount` +1 | |
| CMT-06 | Undo 중복 호출 | CMT-05 복구 완료 | 같은 snapshot으로 `restoreComment` 재호출 | 성공 (no-op) | `commentCount` **추가 증가 없음**, 댓글 1개 | |
| CMT-07 | 타인이 복구 시도 | B의 snapshot | C가 `restoreComment(snapshot, C)` | `You can only restore your own comments.` | 변화 없음 | |
| CMT-08 | `commentCount` 하한 | `commentCount = 0`인데 댓글 존재 (불일치 데이터) | 댓글 삭제 | 성공 | `commentCount = 0` (음수 안 됨) | |
| CMT-09 | 내 댓글 목록 | B가 W1·W2에 댓글 | `getMyComments(B)` | 최신순 `OwnedComment` 목록, 각 항목에 `wish` 포함 | – | |
| CMT-10 | 삭제된 위시의 댓글 제외 | B 댓글이 달린 위시 삭제 | `getMyComments(B)` | 해당 댓글 미포함 | – | |
| CMT-11 | 마감 후 댓글 작성 허용 | W7 마감, 결과 미등록 | `addComment(W7, C, ...)` / 작성자 A가 `addComment(W7, A, ...)` | 둘 다 성공 | 댓글 2개 추가 | |
| CMT-12 | **결과 확정 후 댓글 차단** | W5 결과 확정 | `addComment(W5, C, ...)` | `Comments are closed because the result has been posted.` | 변화 없음 | |
| CMT-13 | **마감 후 댓글 삭제 허용** | W7 마감, 결과 미등록, B의 댓글 있음 | `deleteComment(W7, id, B)` | 성공 · `DeletedCommentSnapshot` 반환 | 댓글 삭제 · `commentCount` -1 | |
| CMT-14 | **결과 확정 후 댓글 삭제 차단** | W5 결과 확정, B의 댓글 있음 | `deleteComment(W5, id, B)` | `Comments can no longer be deleted after the result is posted.` | 그대로 | |
| CMT-15 | **결과 확정 후 Undo 차단** | 댓글 삭제 → 작성자가 결과 등록 → Undo | `restoreComment(snapshot, B)` | `Comments can no longer be restored after the result is posted.` | 복구 안 됨 | |
| CMT-15b | 마감 후 Undo 허용 | W7 마감, 결과 미등록, CMT-13 직후 | `restoreComment(snapshot, B)` | 성공 | 같은 `commentId`로 복구 · `commentCount` +1 | |
| CMT-16 | 마감 후 댓글 수정 허용 | W7 마감, 결과 미등록, B의 댓글 | `updateComment(W7, id, B, "Edited")` | 성공 | `content` 변경 | |
| CMT-16b | **결과 확정 후 댓글 수정 차단** | W5 결과 확정, B의 댓글 | `updateComment(W5, id, B, "Edited")` | `Comments can no longer be edited after the result is posted.` | 그대로 | |
| CMT-17 | 규칙: 결과 확정 후 직접 쓰기 | W5 결과 확정 | 클라이언트 SDK로 `wishes/W5/comments/x` 생성 / W5 댓글 `update`·`delete` | 모두 `PERMISSION_DENIED` (마감됐지만 결과 미등록인 W7 댓글 `update`·`delete`는 허용) | 변화 없음 | |
| AI-00 | 사전 준비 | `OPENAI_API_KEY` 시크릿 등록 · `summarizeWishComments` 배포 | – | – | – | |
| AI-01 | 댓글 없는 요약 | 새 위시 | `summarizeWishComments(id)` | `No comments to summarize yet.` (OpenAI 호출 없음) | `aiCommentSummary` 저장 · `aiSummaryUpdatedAt` = 현재 시각 | |
| AI-02 | 요약 생성 | 댓글 3개 (BUY 2, BYE 1) | `summarizeWishComments(id)` | 영어 2~3문장, Buy 쪽이 우세하다는 내용과 양쪽 이유 | 요약·시각 갱신 · 함수 로그에 오류 없음 | |
| AI-03 | 캐시 반환 | AI-02 직후 | 다시 호출 | 같은 문자열 | **`aiSummaryUpdatedAt` 변화 없음** (Firestore 쓰기 없음) | |
| AI-04 | 새 댓글 후 재생성 | AI-03 | 댓글 추가 → 호출 | 새 댓글 내용이 반영된 요약 | `aiSummaryUpdatedAt` 갱신 | |
| AI-05 | 수정/삭제/복구 후 무효화 | AI-04 | 댓글 수정 → 호출 | 재생성된 요약 | 수정 시 `aiSummaryUpdatedAt = 0` → 호출 후 새 시각 | |
| AI-05b | 작성 시 무효화 | 캐시 최신 | 단말 시계를 1시간 뒤로 돌리고 댓글 작성 → 호출 | 새 댓글이 반영된 요약 | 작성 시 `aiSummaryUpdatedAt = 0` | |
| AI-06 | 강제 새로고침 | 캐시가 1분 이상 지남 | `summarizeWishComments(id, forceRefresh = true)` | 재생성 | `aiSummaryUpdatedAt` 갱신 | |
| AI-06b | 강제 새로고침 1분 제한 | AI-06 직후 | `forceRefresh = true`로 다시 호출 | 같은 문자열 | `aiSummaryUpdatedAt` 변화 없음 | |
| AI-07 | 타인 위시 요약 | C 로그인, A의 Everyone 위시 | `summarizeWishComments(id)` | 성공 | 함수가 요약 저장 | |
| AI-08 | Followers 글 요약 차단 | C가 A를 팔로우하지 않음, A의 Followers 위시 | `summarizeWishComments(id)` | `This wish is only visible to followers.` | 변화 없음 | |
| AI-09 | 규칙: 요약 직접 쓰기 차단 | 아무 계정 | 클라이언트 SDK로 `wishes/{id}`의 `aiCommentSummary` 수정 (작성자 포함) | `PERMISSION_DENIED` (`aiSummaryUpdatedAt = 0` 단독 수정은 허용) | 변화 없음 | |
| AI-10 | 키 오류 | 시크릿에 잘못된 키 등록 | `summarizeWishComments(id)` (캐시 없음) | `Could not summarize the comments. Please try again.` | 캐시 변화 없음 · 함수 로그에 401 | |

## 5. 구매 확정 / 알림

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 | 기대 DB 상태 · 포인트 · 알림 | 결과 |
|---|---|---|---|---|---|---|
| RES-01 | 최초 구매 확정 (BOUGHT) | W1: B=Buy, C=Bye 투표 | A가 `completePurchaseReview(W1, A, 4f, "Worth every penny.", finalStatus = "BOUGHT")` | `Result.success(15)` | `W1.status = BOUGHT`, `satisfactionRating = 4.0`, `purchaseReview` 저장 · A **+15P** `Purchase review bonus` · `users/B/alerts`, `users/C/alerts`에 **RESULT** 알림 각 1개 | |
| RES-02 | RESULT 알림 내용 | RES-01 | B·C 알림 문서 확인 | message `@{A} posted the result for AirPods Pro (2nd gen)` | B: `voterChoice = BUY` (일치) / C: `voterChoice = BYE` (불일치) · `resultStatus = BOUGHT` · `satisfactionRating = 4.0` · `purchaseReview` 동일 · `isRead = false` | |
| RES-03 | UI 일치 표시 | RES-02 | 알림 화면에서 B·C 확인 | B: `You voted Buy · matched the result` / C: `You voted Bye · unmatched the result` | – | |
| RES-04 | NOT_BOUGHT 결과 | W4: B=Bye | A가 `finalStatus = "NOT_BOUGHT"`로 등록 | `15` | B 알림 `voterChoice = BYE`, `resultStatus = NOT_BOUGHT` → 일치 | |
| RES-05 | 후기 수정 (재호출) | RES-01 완료 | A가 같은 위시에 다시 `completePurchaseReview(..., 5f, "Updated")` | `Result.success(0)` | 후기·별점 갱신 · **포인트·알림 추가 생성 없음** | |
| RES-06 | 작성자 아님 | – | B가 `completePurchaseReview(W1, B, ...)` | `Only the author can post the purchase result.` | 변화 없음 | |
| RES-07 | 잘못된 상태값 | – | `finalStatus = "MAYBE"` | `Final status must be BOUGHT or NOT_BOUGHT.` | 변화 없음 | |
| RES-08 | 작성자 본인 투표 제외 (레거시 데이터) | 차단 도입 전에 생성된 `wishes/W1/votes/A` 문서가 있음 (콘솔에서 직접 추가해 재현) | RES-01 수행 | – | A에게는 RESULT 알림 생성 안 됨 | |
| RES-08b | **Followers 글 RESULT 알림 대상** | W6: B·C 투표 (C는 투표 당시 팔로우 → 이후 언팔) | A가 W6 결과 등록 | `15` | **B에게만** RESULT 알림 · C에게는 생성 안 됨 | |
| RES-08c | 마감 없는/마감 전 결과 등록 | W5(마감 없음), W2(마감 전) | A가 각각 결과 등록 | 둘 다 성공 | `status` 변경 | |
| RES-08d | 재요청 중복 방지 | RES-01 직후 같은 요청을 다시 보냄 (네트워크 재시도 가정) | `completePurchaseReview` 재호출 | `0` | 포인트·알림 추가 없음 | |
| RES-09 | 프로필 후기 목록 | RES-01, RES-04 | `getUserWishesAndReviews(A, B)` | `reviews` = W1(Bought), W4(NotBought) · `VOTING` 위시는 미포함 | – | |
| RES-10 | 프로필 친구 공개 글 | B는 A 팔로우, C는 아님 | `getUserWishesAndReviews(A, B)` / `(A, C)` | B: W6 포함 / C: W6 미포함 | – | |
| ALT-01 | 알림 목록 최신순 | VOTE·RESULT 알림 다수 | `observeAlerts(A)` | `createdAt` 내림차순 | – | |
| ALT-02 | 읽음 처리 | 안 읽은 알림 | `markAlertAsRead(B, alertId)` → 앱 재시작 후 다시 조회 | `isRead = true` 유지 (재조회 후에도) | Firestore 필드 `isRead: true` (필드명 `read` 아님) | |
| ALT-03 | 규칙: 타인 알림 열람 차단 | – | C가 `users/B/alerts` 조회 | `PERMISSION_DENIED` | – | |
| ALT-04 | 규칙: 위장 알림 차단 | – | C가 `actorId = B`로 `users/A/alerts`에 문서 생성 | `PERMISSION_DENIED` | – | |
| ALT-05 | 규칙: 알림 필드 변조 차단 | – | B가 본인 알림의 `message` 수정 | `PERMISSION_DENIED` (`isRead`만 허용) | – | |
| END-01 | ENDING 알림 생성 | `sendEndingAlerts` 배포 완료, A의 W8 마감 50분 전 | 최대 10분 대기 (또는 콘솔 Cloud Scheduler에서 강제 실행) | A의 알림 목록에 `Your wish ends in 1 hour` 또는 `Your wish ends in N minutes` | `users/A/alerts`에 `type: ENDING` 1개 · `W8.endingAlertSent = true` | |
| END-02 | 중복 없음 | END-01 이후 | 함수를 한 번 더 실행 | 알림 추가 없음 | – | |
| END-03 | 제외 대상 | 마감 없음 W5, 결과 확정 W4, 마감 3시간 남은 W2 | 함수 실행 | 알림 없음 | – | |

## 6. 이미지 업로드 / 신고 / 숨김 / 팔로우

| ID | 시나리오 | 사전 조건 | 실행 절차 | 기대 결과 | 기대 DB / Storage 상태 | 결과 |
|---|---|---|---|---|---|---|
| IMG-01 | 위시 이미지 업로드 | A 로그인, 2MB JPEG | `uploadWishImage(A, uri)` | 다운로드 URL 반환 | Storage `wish_images/A/{uuid}.jpg`, contentType `image/jpeg` | |
| IMG-01b | PNG/WebP 위시 이미지 | A 로그인, PNG 또는 WebP | `uploadWishImage(A, uri)` | 다운로드 URL 반환 · 피드·상세에서 정상 표시 | `wish_images/A/{uuid}.png` (또는 `.webp`), contentType이 원본과 같음 | |
| IMG-01c | 이미지가 아닌 파일 | A 로그인, PDF 등 | `uploadWishImage(A, uri)` | `Please choose an image file.` | 파일 생성 안 됨 | |
| IMG-02 | 5MB 이상 차단 | 6MB 이미지 | 업로드 | `StorageException` (권한 거부) | 파일 생성 안 됨 | |
| IMG-03 | 타인 경로 업로드 차단 | A 로그인 | `uploadWishImage(B, uri)` | `StorageException` (권한 거부) | 파일 생성 안 됨 | |
| IMG-04 | 비로그인 읽기/쓰기 차단 | 로그아웃 | Storage SDK로 `wish_images/...` 읽기·쓰기 | 권한 거부 | – | |
| IMG-05 | 허용되지 않은 경로 | 로그인 | `other/test.jpg` 업로드 | 권한 거부 | – | |
| IMG-06 | 6장 이상 첨부 | 이미지 6개 URL | `createWishWithPointDeduction(dto(imageUrls = 6개))` | 성공 | 저장된 `imageUrls` **5개** | |
| HIDE-01 | 숨김 | B 피드에 W2 노출 | `hideWish(B, W2)` | 성공 · 피드에서 W2 즉시 사라짐 | `users/B/hiddenWishes/W2 {wishId, hiddenAt}` | |
| HIDE-02 | 숨김 목록 | W2, W3 순서로 숨김 | `getHiddenWishes(B)` | W3, W2 (최근 숨김순) · `localVote` 반영 | – | |
| HIDE-03 | 숨김 해제 | HIDE-01 | `unhideWish(B, W2)` | 피드에 W2 다시 노출 | 문서 삭제 | |
| HIDE-04 | 숨김은 본인에게만 | HIDE-01 | C 피드 확인 | W2 노출 | – | |
| RPT-01 | 신고 접수 | – | `reportTarget(B, "comment", commentId, W1, "Spam")` | `reportId` 반환 · W1은 숨겨지지 않음 | `reports/{id}` `{targetType: "COMMENT", status: "PENDING", reporterId: B}` | |
| RPT-01b | 게시글 신고 시 작성자 글 전체 숨김 | B 피드에 A의 W1·W2 노출 | `reportTarget(B, "WISH", W2, W2, "Spam")` | B 피드에서 A의 위시 **모두** 즉시 사라짐 · `getHiddenWishes(B)`에 W2 **없음** | `reports/{id}` (`reportedUserId: A`) + `users/B/reportedUsers/A {userId, reportedAt}` · `users/B/hiddenWishes/W2` 생성 안 됨 | |
| RPT-01c | 신고한 작성자는 다른 목록에서도 제외 | RPT-01b, B가 A의 위시에 투표·좋아요·Not interested | `getUserWishesAndReviews(A, B)` / `getMyVotedWishes(B)` / `getLikedWishes(B)` / `getHiddenWishes(B)` | 프로필 위시·후기 빈 목록 · 나머지 목록에서 A의 위시 제외 | – | |
| RPT-01d | 신고는 신고자에게만 적용 | RPT-01b | C 피드 / A 본인 피드 확인 | A의 위시 그대로 노출 | – | |
| RPT-01e | 본인 위시 신고 불가 | – | `reportTarget(A, "WISH", W1, W1, "Spam")` | `You cannot report your own wish.` | 생성 안 됨 | |
| RPT-02 | 빈 사유 | – | `reason = "  "` | `Please enter a reason for the report.` | 생성 안 됨 | |
| RPT-03 | 규칙: 신고 열람/위장 차단 | – | `reports` 조회 / `reporterId = C`로 생성 | `PERMISSION_DENIED` | – | |
| RPT-04 | 규칙: 신고 기록 보호 | RPT-01b | C가 `users/B/reportedUsers` 조회 / B가 `users/B/reportedUsers/A` 삭제 | `PERMISSION_DENIED` | 변화 없음 | |
| FOL-01 | 팔로우 토글 | B → A 미팔로우 | `toggleFollow(B, A)` 두 번 | `true` → `false` | `users/B.followingIds`, `users/A.followerIds` 동시 추가/제거 | |
| FOL-02 | 자기 자신 | – | `toggleFollow(B, B)` | `You cannot follow yourself.` | 변화 없음 | |
| FOL-03 | 규칙: 타인 문서 변조 차단 | B 로그인 | `users/A.points`를 직접 수정 | `PERMISSION_DENIED` (`followerIds`만 허용) | – | |
| PNT-01 | 포인트 내역 | 위 시나리오 진행 후 | `observePointHistory(B)` | 최신순, `reason`/`amount`가 위 표와 일치 | – | |

---

## 7. 회귀 체크 (릴리즈 전 최소 세트)

- [ ] `./gradlew testDebugUnitTest assembleDebug` 통과
- [ ] AUTH-01, AUTH-03, AUTH-09
- [ ] FEED-01 ~ FEED-06, FEED-08, FEED-09, FEED-09c, FEED-09d, FEED-09e
- [ ] WISH-01, WISH-02, VOTE-01, VOTE-03, VOTE-07, VOTE-09b, VOTE-12, VOTE-15
- [ ] ACC-01, LIKE-01, CMT-12, CMT-13, CMT-16b, RES-08b, RPT-01b, END-01, AI-02, AI-09
- [ ] DTL-01, DTL-03, DTL-05, MYV-01, MYV-03
- [ ] CMT-05, CMT-06, AI-02, AI-03
- [ ] RES-01, RES-02, RES-05, ALT-02
- [ ] IMG-01, IMG-02, HIDE-01

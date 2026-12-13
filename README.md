# Buy or Bye — Backend (Firebase)

> 살까, 말까? 투표와 댓글로 구매 결정을 도와주는 소셜 앱 **Buy or Bye**의 백엔드
> Firebase(Auth · Firestore · Storage · Cloud Functions) + Android 데이터 계층(Kotlin)


## 기술 스택

| 구분 | 사용 기술 |
|---|---|
| 인증 | Firebase Authentication (이메일) |
| 데이터베이스 | Cloud Firestore + Security Rules |
| 파일 저장 | Cloud Storage for Firebase + Storage Rules |
| 서버 함수 | Cloud Functions for Firebase v2 (Node.js 22) |
| AI | OpenAI API (기본 모델 `gpt-4o-mini`) |
| 클라이언트 데이터 계층 | Kotlin, Coroutines, Firebase Android SDK (BoM 34) |
| 테스트 | JUnit4 (Kotlin), `node --test` (Functions) |

---

## 핵심 정책

| 구분 | 내용 |
|---|---|
| 포인트 | 가입 **+200P** · 위시 작성 **−30P**(삭제 시 환불 없음) · 위시별 첫 투표 **+10P** · 다른 사람 위시에 첫 댓글 **+10P** · 첫 구매 결과 **+15P** |
| 투표 | 본인 위시에는 투표 불가, 마감 후·결과 확정 후 투표 불가 |
| 공개 범위 | Everyone / Followers. 홈은 Following · All 탭, 마감됐거나 결과가 등록된 위시는 홈에서 제외 |
| 알림 | VOTE(내 위시에 투표), ENDING(마감 1시간 전), RESULT(투표한 위시의 결과 등록) |

---

## 보안 · 안정성

- **트랜잭션으로 중복 보상 방지** — 포인트 증감과 내역 기록을 하나의 트랜잭션으로 처리합니다.
- **서버 시간으로 마감 판정** — Firestore 규칙이 `request.time`으로 마감을 검사하므로 기기 시간을 바꿔도 투표할 수 없습니다.
- **OpenAI 키는 서버에만 보관** — Secret Manager(`OPENAI_API_KEY`)로 관리하며 앱과 저장소에는 키가 없습니다.
- **AI 비용 절감** — 새 댓글이 없으면 캐시된 요약을 반환하고, 강제 새로고침은 1분 쿨다운을 둡니다.
- **AI 요약은 Cloud Function만 저장** — 클라이언트는 요약을 쓸 수 없고 무효화만 할 수 있습니다.
- **Storage 제한** — 본인 경로에만, 이미지 파일만, 5MB 미만으로 업로드할 수 있습니다.

---


## 테스트

```bash
./gradlew testDebugUnitTest            # Kotlin 단위 테스트
(cd functions && npm ci && npm test)   # Cloud Functions 단위 테스트
```

| 테스트 | 검증 범위 |
|---|---|
| `NicknamePolicyTest` | 닉네임 검증, 키 정규화 |
| `FeedLogicTest` | 투표 전환 집계, 최초 1회 포인트, 본인 글 투표 차단, 마감 판정, 알림 문구 |
| `FeedPolicyTest` | 열람 권한, Following/All 탭, 마감·결과 확정 글 홈 제외, RESULT 알림 대상 |
| `FeedSortingTest` | 6종 정렬 |
| `FirestoreMappersTest` | DTO ↔ 모델 변환 |
| `endingAlerts.test.js` | ENDING 알림 대상과 문구 |
| `commentSummary.test.js` | AI 요약 권한, 캐시, 쿨다운, 프롬프트, OpenAI 실패 처리 |

통합 테스트 결과: **490 JVM tests passed**, 회귀 테스트와 실기기 UAT 진행. 수동 시나리오는 [BACKEND_QA_GUIDE.md](BACKEND_QA_GUIDE.md)에 있습니다.

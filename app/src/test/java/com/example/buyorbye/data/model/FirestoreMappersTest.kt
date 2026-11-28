package com.example.buyorbye.data.model

import com.example.buyorbye.data.feed.WishVisibility
import com.example.buyorbye.data.feed.PurchaseStatus
import com.example.buyorbye.data.feed.VoteChoice
import com.example.buyorbye.data.feed.WishCardVariant
import com.example.buyorbye.data.feed.WishCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class FirestoreMappersTest {

    private fun baseDto() = WishDto(
        wishId = "wish-1",
        authorId = "author-1",
        authorNickname = "mina",
        title = "AirPods Pro (2nd gen)",
        price = 24_900.0,
        category = "Electronics",
        createdAt = 1_000L
    )

    @Test
    fun `imageUrls are limited to five and blanks are dropped`() {
        val dto = baseDto().copy(
            imageUrls = listOf("a", " ", "b", "c", "", "d", "e", "f", "g")
        )

        val wish = dto.toWish()

        assertEquals(listOf("a", "b", "c", "d", "e"), wish.photoUriStrings)
    }

    @Test
    fun `legacy single imageUrl is used when imageUrls is empty`() {
        val wish = baseDto().copy(imageUrl = "legacy").toWish()

        assertEquals(listOf("legacy"), wish.photoUriStrings)
    }

    @Test
    fun `no images map to an empty list`() {
        assertTrue(baseDto().toWish().photoUriStrings.isEmpty())
    }

    @Test
    fun `toWishDto keeps at most five photos and mirrors the first into imageUrl`() {
        val wish = baseDto().toWish().copy(photoUriStrings = listOf("1", "2", "3", "4", "5", "6"))

        val dto = wish.toWishDto()

        assertEquals(listOf("1", "2", "3", "4", "5"), dto.imageUrls)
        assertEquals("1", dto.imageUrl)
    }

    @Test
    fun `blank currency defaults to USD in both directions`() {
        val wish = baseDto().copy(currencyCode = "").toWish()
        assertEquals("USD", wish.currencyCode)

        val dto = wish.copy(currencyCode = " ".trim()).toWishDto()
        assertEquals("USD", dto.currencyCode)
    }

    @Test
    fun `default WishDto currency is USD`() {
        assertEquals("USD", WishDto().currencyCode)
    }

    @Test
    fun `price is stored and read as minor units`() {
        val wish = baseDto().toWish()
        assertEquals(24_900L, wish.priceMinorUnits)
        assertEquals(24_900.0, wish.toWishDto().price, 0.0)
    }

    @Test
    fun `AI summary fields map to the domain model`() {
        val dto = baseDto().copy(
            aiCommentSummary = "2 comments (Buy 1 · Bye 1).",
            aiSummaryUpdatedAt = 5_000L
        )

        val wish = dto.toWish()

        assertEquals("2 comments (Buy 1 · Bye 1).", wish.aiCommentSummary)
        assertEquals(Instant.ofEpochMilli(5_000L), wish.aiSummaryUpdatedAt)
    }

    @Test
    fun `missing AI summary maps to empty text and null timestamp`() {
        val wish = baseDto().toWish()

        assertEquals("", wish.aiCommentSummary)
        assertNull(wish.aiSummaryUpdatedAt)
    }

    @Test
    fun `AI summary fields survive a round trip`() {
        val dto = baseDto().copy(aiCommentSummary = "Summary", aiSummaryUpdatedAt = 7_000L)

        val roundTripped = dto.toWish().toWishDto()

        assertEquals("Summary", roundTripped.aiCommentSummary)
        assertEquals(7_000L, roundTripped.aiSummaryUpdatedAt)
    }

    @Test
    fun `blank nickname falls back to Anonymous`() {
        assertEquals("Anonymous", baseDto().copy(authorNickname = "").toWish().authorNickname)
    }

    @Test
    fun `visibility category urgency and deadline are mapped`() {
        val wish = baseDto().copy(
            visibility = "FRIENDS",
            category = "home",
            isUrgent = false,
            deadlineMillis = 9_000L
        ).toWish(localVote = VoteChoice.Bye)

        assertEquals(WishVisibility.Followers, wish.visibility)
        assertEquals(WishCategory.Home, wish.category)
        assertEquals(WishCardVariant.SoftDualTone, wish.cardVariant)
        assertEquals(Instant.ofEpochMilli(9_000L), wish.endsAt)
        assertEquals(VoteChoice.Bye, wish.localVote)
    }

    @Test
    fun `zero deadline means no end time`() {
        assertNull(baseDto().copy(deadlineMillis = 0L).toWish().endsAt)
    }

    @Test
    fun `purchase review is produced only after a result is posted`() {
        assertNull(baseDto().toPurchaseReviewOrNull())

        val review = baseDto().copy(
            status = "NOT_BOUGHT",
            satisfactionRating = 0f,
            purchaseReview = "Decided my old one still works fine."
        ).toPurchaseReviewOrNull()

        assertEquals(PurchaseStatus.NotBought, review?.status)
        assertEquals("AirPods Pro (2nd gen)", review?.productName)
        assertEquals("Decided my old one still works fine.", review?.review)
    }

    @Test
    fun `vote choice strings parse case-insensitively`() {
        assertEquals(VoteChoice.Buy, VoteDto(choice = "buy").toVoteChoiceOrNull())
        assertEquals(VoteChoice.Bye, VoteDto(choice = "BYE").toVoteChoiceOrNull())
        assertNull(VoteDto(choice = "maybe").toVoteChoiceOrNull())
        assertEquals("BUY", VoteChoice.Buy.toDtoChoice())
    }

    @Test
    fun `stored visibility values map to Everyone and Followers`() {
        assertEquals(WishVisibility.Everyone, parseWishVisibility("ALL"))
        assertEquals(WishVisibility.Everyone, parseWishVisibility(""))
        assertEquals(WishVisibility.Followers, parseWishVisibility("FRIENDS"))
        assertEquals(WishVisibility.Followers, parseWishVisibility("friends"))
        assertEquals("ALL", WishVisibility.Everyone.toDtoVisibility())
        assertEquals("FRIENDS", WishVisibility.Followers.toDtoVisibility())
    }

    @Test
    fun `visibility and purchase status survive a round trip`() {
        val dto = baseDto().copy(visibility = "FRIENDS", status = "NOT_BOUGHT")

        val wish = dto.toWish()
        val roundTripped = wish.toWishDto()

        assertEquals(PurchaseStatus.NotBought, wish.purchaseStatus)
        assertEquals("FRIENDS", roundTripped.visibility)
        assertEquals("NOT_BOUGHT", roundTripped.status)
    }

    @Test
    fun `liked flag is set only for the current user`() {
        val dto = baseDto().copy(likedUserIds = listOf("viewer-1"))

        assertTrue(dto.toWish(currentUserId = "viewer-1").isLikedByCurrentUser)
        assertFalse(dto.toWish(currentUserId = "viewer-2").isLikedByCurrentUser)
        assertFalse(dto.toWish(currentUserId = null).isLikedByCurrentUser)
    }

    @Test
    fun `accessibility defaults to true and can be turned off`() {
        assertTrue(baseDto().toWish().isAccessible)
        assertFalse(baseDto().toWish(isAccessible = false).isAccessible)
    }
}

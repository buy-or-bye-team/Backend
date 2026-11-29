package com.example.buyorbye.data.feed

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Visibility, home feed, closing and RESULT alert rules (policy doc sections 4-2, 5-1 ~ 5-5, P3). */
class FeedPolicyTest {

    private val author = "author"
    private val viewer = "viewer"
    private val now = 1_000_000L

    // --- Viewing permission ---

    @Test
    fun `everyone wishes are visible to any viewer`() {
        assertTrue(canViewWish(WishVisibility.Everyone, author, viewer, emptySet()))
    }

    @Test
    fun `followers wishes are visible to followers and the author only`() {
        assertTrue(canViewWish(WishVisibility.Followers, author, viewer, setOf(author)))
        assertTrue(canViewWish(WishVisibility.Followers, author, author, emptySet()))
        assertFalse(canViewWish(WishVisibility.Followers, author, viewer, emptySet()))
        assertFalse(canViewWish(WishVisibility.Followers, author, null, setOf(author)))
    }

    @Test
    fun `only the viewer following the author counts, not the reverse`() {
        // The author following the viewer (B -> A) does not grant access; only A -> B does.
        assertFalse(canViewWish(WishVisibility.Followers, author, viewer, setOf("someone-else")))
    }

    // --- Closing ---

    @Test
    fun `wish closes at the deadline or when the result is posted`() {
        assertFalse(isWishClosed(PurchaseStatus.Voting, deadlineMillis = 0L, nowMillis = now))
        assertFalse(isWishClosed(PurchaseStatus.Voting, deadlineMillis = now + 1, nowMillis = now))
        assertTrue(isWishClosed(PurchaseStatus.Voting, deadlineMillis = now, nowMillis = now))
        assertTrue(isWishClosed(PurchaseStatus.Bought, deadlineMillis = 0L, nowMillis = now))
        assertTrue(isWishClosed(PurchaseStatus.NotBought, deadlineMillis = now + 1, nowMillis = now))
    }

    // --- Home feed ---

    private fun shown(
        tab: HomeFeedTab,
        visibility: WishVisibility = WishVisibility.Everyone,
        authorId: String = author,
        status: PurchaseStatus = PurchaseStatus.Voting,
        deadlineMillis: Long = 0L,
        following: Set<String> = emptySet()
    ) = isShownInHomeFeed(tab, visibility, authorId, status, deadlineMillis, viewer, following, now)

    @Test
    fun `following tab shows followed authors regardless of visibility`() {
        assertTrue(shown(HomeFeedTab.Following, WishVisibility.Everyone, following = setOf(author)))
        assertTrue(shown(HomeFeedTab.Following, WishVisibility.Followers, following = setOf(author)))
        assertFalse(shown(HomeFeedTab.Following, WishVisibility.Everyone))
    }

    @Test
    fun `following tab never shows my own wishes`() {
        assertFalse(shown(HomeFeedTab.Following, authorId = viewer, following = setOf(viewer)))
    }

    @Test
    fun `all tab shows everything I can see including my own wishes`() {
        assertTrue(shown(HomeFeedTab.All, WishVisibility.Everyone))
        assertTrue(shown(HomeFeedTab.All, WishVisibility.Followers, following = setOf(author)))
        assertTrue(shown(HomeFeedTab.All, WishVisibility.Followers, authorId = viewer))
        assertFalse(shown(HomeFeedTab.All, WishVisibility.Followers))
    }

    @Test
    fun `closed or result posted wishes leave both tabs`() {
        HomeFeedTab.entries.forEach { tab ->
            assertFalse(shown(tab, deadlineMillis = now - 1, following = setOf(author)))
            assertFalse(shown(tab, status = PurchaseStatus.Bought, following = setOf(author)))
            assertFalse(shown(tab, status = PurchaseStatus.NotBought, following = setOf(author)))
            assertTrue(shown(tab, deadlineMillis = now + 1, following = setOf(author)))
        }
    }

    // --- RESULT alerts ---

    @Test
    fun `everyone wishes alert every voter except the author`() {
        assertTrue(shouldReceiveResultAlert(WishVisibility.Everyone, author, viewer, emptySet()))
        assertFalse(shouldReceiveResultAlert(WishVisibility.Everyone, author, author, emptySet()))
        assertFalse(shouldReceiveResultAlert(WishVisibility.Everyone, author, "", emptySet()))
    }

    @Test
    fun `followers wishes alert only voters who still follow the author`() {
        assertTrue(shouldReceiveResultAlert(WishVisibility.Followers, author, viewer, setOf(viewer)))
        assertFalse(shouldReceiveResultAlert(WishVisibility.Followers, author, viewer, emptySet()))
    }

    // --- Reported authors ---

    @Test
    fun `wishes by a reported author are hidden from the reporter only`() {
        assertTrue(isByReportedAuthor(author, viewer, setOf(author)))
        assertFalse(isByReportedAuthor(author, "someone-else", emptySet()))
        assertFalse(isByReportedAuthor("other-author", viewer, setOf(author)))
    }

    @Test
    fun `own wishes and legacy wishes without an author are never hidden by reports`() {
        assertFalse(isByReportedAuthor(viewer, viewer, setOf(viewer)))
        assertFalse(isByReportedAuthor("", viewer, setOf("")))
    }
}

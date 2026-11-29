package com.example.buyorbye.data.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedLogicTest {

    // --- Vote switch count calculation ---

    @Test
    fun `first Buy vote adds one buy`() {
        val delta = computeVoteDelta(previous = null, next = VoteChoice.Buy)
        assertEquals(VoteDelta(buyDelta = 1, byeDelta = 0, isFirstVote = true), delta)
    }

    @Test
    fun `first Bye vote adds one bye`() {
        val delta = computeVoteDelta(previous = null, next = VoteChoice.Bye)
        assertEquals(VoteDelta(buyDelta = 0, byeDelta = 1, isFirstVote = true), delta)
    }

    @Test
    fun `switching Buy to Bye moves one vote`() {
        val delta = computeVoteDelta(previous = VoteChoice.Buy, next = VoteChoice.Bye)
        assertEquals(VoteDelta(buyDelta = -1, byeDelta = 1, isFirstVote = false), delta)
        assertEquals(61 to 39, applyVoteDelta(62, 38, delta))
    }

    @Test
    fun `switching Bye to Buy moves one vote`() {
        val delta = computeVoteDelta(previous = VoteChoice.Bye, next = VoteChoice.Buy)
        assertEquals(VoteDelta(buyDelta = 1, byeDelta = -1, isFirstVote = false), delta)
        assertEquals(63 to 37, applyVoteDelta(62, 38, delta))
    }

    @Test
    fun `voting the same choice again is a no-op`() {
        val delta = computeVoteDelta(previous = VoteChoice.Buy, next = VoteChoice.Buy)
        assertTrue(delta.isNoOp)
        assertFalse(delta.isFirstVote)
        assertEquals(62 to 38, applyVoteDelta(62, 38, delta))
    }

    @Test
    fun `counts never go below zero`() {
        val delta = computeVoteDelta(previous = VoteChoice.Buy, next = VoteChoice.Bye)
        assertEquals(0 to 1, applyVoteDelta(0, 0, delta))
    }

    @Test
    fun `switch back and forth keeps the total unchanged`() {
        var counts = applyVoteDelta(10, 10, computeVoteDelta(null, VoteChoice.Buy))
        counts = applyVoteDelta(counts.first, counts.second, computeVoteDelta(VoteChoice.Buy, VoteChoice.Bye))
        counts = applyVoteDelta(counts.first, counts.second, computeVoteDelta(VoteChoice.Bye, VoteChoice.Buy))
        assertEquals(11 to 10, counts)
    }

    // --- Points: only the first vote is rewarded ---

    @Test
    fun `first vote earns the vote reward`() {
        val first = computeVoteDelta(null, VoteChoice.Buy)
        assertEquals(10, votePointsFor(first, voteRewardPoints = 10))
    }

    @Test
    fun `switching or repeating a vote earns nothing`() {
        val switch = computeVoteDelta(VoteChoice.Buy, VoteChoice.Bye)
        val same = computeVoteDelta(VoteChoice.Bye, VoteChoice.Bye)
        assertEquals(0, votePointsFor(switch, voteRewardPoints = 10))
        assertEquals(0, votePointsFor(same, voteRewardPoints = 10))
    }

    // --- Comment points ---

    @Test
    fun `first comment on another user's wish earns the comment reward`() {
        assertEquals(10, commentPointsFor("user-a", "user-b", alreadyRewarded = false, commentRewardPoints = 10))
    }

    @Test
    fun `later or rewritten comments earn nothing`() {
        assertEquals(0, commentPointsFor("user-a", "user-b", alreadyRewarded = true, commentRewardPoints = 10))
    }

    @Test
    fun `commenting on your own wish earns nothing`() {
        assertEquals(0, commentPointsFor("user-a", "user-a", alreadyRewarded = false, commentRewardPoints = 10))
    }

    @Test
    fun `vote and comment rewards add up in either order`() {
        val first = computeVoteDelta(null, VoteChoice.Bye)
        val total = votePointsFor(first, voteRewardPoints = 10) +
            commentPointsFor("user-a", "user-b", alreadyRewarded = false, commentRewardPoints = 10)
        assertEquals(20, total)
    }

    // --- Own wish ---

    @Test
    fun `author cannot vote on their own wish`() {
        assertTrue(isOwnWish(authorId = "user-a", voterId = "user-a"))
    }

    @Test
    fun `other users can vote`() {
        assertFalse(isOwnWish(authorId = "user-a", voterId = "user-b"))
    }

    @Test
    fun `blank author id never blocks voting`() {
        assertFalse(isOwnWish(authorId = "", voterId = ""))
        assertFalse(isOwnWish(authorId = "", voterId = "user-b"))
    }

    // --- Deadline ---

    @Test
    fun `voting closes at the deadline`() {
        assertFalse(isVotingClosed(deadlineMillis = 1_000L, nowMillis = 999L))
        assertTrue(isVotingClosed(deadlineMillis = 1_000L, nowMillis = 1_000L))
        assertTrue(isVotingClosed(deadlineMillis = 1_000L, nowMillis = 5_000L))
    }

    @Test
    fun `no deadline never closes`() {
        assertFalse(isVotingClosed(deadlineMillis = 0L, nowMillis = Long.MAX_VALUE))
    }

    // --- Alerts ---

    @Test
    fun `vote match follows the purchase result`() {
        assertTrue(isVoteMatch(VoteChoice.Buy, PurchaseStatus.Bought))
        assertTrue(isVoteMatch(VoteChoice.Bye, PurchaseStatus.NotBought))
        assertFalse(isVoteMatch(VoteChoice.Bye, PurchaseStatus.Bought))
        assertFalse(isVoteMatch(VoteChoice.Buy, PurchaseStatus.Voting))
    }

    @Test
    fun `alert messages match the frontend copy`() {
        assertEquals("@jisoo voted Buy on your wish", buildVoteAlertMessage("jisoo", VoteChoice.Buy))
        assertEquals("@jisoo voted Bye on your wish", buildVoteAlertMessage("@jisoo", VoteChoice.Bye))
        assertEquals(
            "@mina posted the result for AirPods Pro (2nd gen)",
            buildResultAlertMessage("mina", "AirPods Pro (2nd gen)")
        )
    }

    // --- My votes ---

    @Test
    fun `last voted time uses the latest switch when present`() {
        assertEquals(100L, lastVotedAtMillis(createdAt = 100L, updatedAt = 0L))
        assertEquals(300L, lastVotedAtMillis(createdAt = 100L, updatedAt = 300L))
    }

    @Test
    fun `my votes are ordered by latest vote first`() {
        val records = listOf(
            UserVoteRecord("w1", VoteChoice.Buy, votedAtMillis = 100L),
            UserVoteRecord("w2", VoteChoice.Bye, votedAtMillis = 300L),
            UserVoteRecord("w3", VoteChoice.Buy, votedAtMillis = 200L)
        )

        val ordered = latestVotesFirst(records, existingWishIds = setOf("w1", "w2", "w3"))

        assertEquals(listOf("w2", "w3", "w1"), ordered.map { it.wishId })
    }

    @Test
    fun `my votes skip deleted wishes`() {
        val records = listOf(
            UserVoteRecord("alive", VoteChoice.Buy, votedAtMillis = 100L),
            UserVoteRecord("deleted", VoteChoice.Bye, votedAtMillis = 200L)
        )

        val ordered = latestVotesFirst(records, existingWishIds = setOf("alive"))

        assertEquals(listOf("alive"), ordered.map { it.wishId })
        assertEquals(VoteChoice.Buy, ordered.single().choice)
    }

    @Test
    fun `my votes with the same time keep a stable order`() {
        val records = listOf(
            UserVoteRecord("b", VoteChoice.Buy, votedAtMillis = 100L),
            UserVoteRecord("a", VoteChoice.Bye, votedAtMillis = 100L)
        )

        assertEquals(listOf("a", "b"), latestVotesFirst(records, setOf("a", "b")).map { it.wishId })
    }
}

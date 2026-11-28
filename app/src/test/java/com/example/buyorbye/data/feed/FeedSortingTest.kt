package com.example.buyorbye.data.feed

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

class FeedSortingTest {

    private val now = Instant.parse("2026-11-23T00:00:00Z")

    private fun wish(
        id: String,
        price: Long,
        buy: Int,
        bye: Int,
        createdHoursAgo: Long,
        endsInHours: Long?
    ) = Wish(
        id = id,
        authorNickname = id,
        visibility = WishVisibility.Everyone,
        category = WishCategory.Electronics,
        title = id,
        priceMinorUnits = price,
        currencyCode = "USD",
        commentCount = 0,
        buyVotes = buy,
        byeVotes = bye,
        createdAt = now.minus(Duration.ofHours(createdHoursAgo)),
        endsAt = endsInHours?.let { now.plus(Duration.ofHours(it)) }
    )

    // Totals: a=100, b=60, c=50, d=200, e=0 (no end time)
    private val wishes = listOf(
        wish("a", price = 24_900, buy = 62, bye = 38, createdHoursAgo = 4, endsInHours = 2),
        wish("b", price = 8_900, buy = 45, bye = 15, createdHoursAgo = 2, endsInHours = 24),
        wish("c", price = 12_900, buy = 30, bye = 20, createdHoursAgo = 3, endsInHours = 12),
        wish("d", price = 19_900, buy = 70, bye = 130, createdHoursAgo = 1, endsInHours = 72),
        wish("e", price = 500, buy = 0, bye = 0, createdHoursAgo = 5, endsInHours = null)
    )

    private fun ids(sort: FeedSortOption) = sortWishes(wishes.shuffled(), sort).map { it.id }

    @Test
    fun `EndingSoon puts the nearest deadline first and no end time last`() {
        assertEquals(listOf("a", "c", "b", "d", "e"), ids(FeedSortOption.EndingSoon))
    }

    @Test
    fun `Newest orders by createdAt descending`() {
        assertEquals(listOf("d", "b", "c", "a", "e"), ids(FeedSortOption.Newest))
    }

    @Test
    fun `MostVotes orders by total votes descending`() {
        assertEquals(listOf("d", "a", "b", "c", "e"), ids(FeedSortOption.MostVotes))
    }

    @Test
    fun `FewestVotes orders by total votes ascending`() {
        assertEquals(listOf("e", "c", "b", "a", "d"), ids(FeedSortOption.FewestVotes))
    }

    @Test
    fun `PriceHighToLow orders by price descending`() {
        assertEquals(listOf("a", "d", "c", "b", "e"), ids(FeedSortOption.PriceHighToLow))
    }

    @Test
    fun `PriceLowToHigh orders by price ascending`() {
        assertEquals(listOf("e", "b", "c", "d", "a"), ids(FeedSortOption.PriceLowToHigh))
    }

    @Test
    fun `ties are broken by id so the order is stable`() {
        val tied = listOf(
            wish("z", price = 100, buy = 1, bye = 1, createdHoursAgo = 1, endsInHours = 1),
            wish("m", price = 100, buy = 1, bye = 1, createdHoursAgo = 1, endsInHours = 1),
            wish("a", price = 100, buy = 1, bye = 1, createdHoursAgo = 1, endsInHours = 1)
        )

        FeedSortOption.entries.forEach { option ->
            assertEquals(option.name, listOf("a", "m", "z"), sortWishes(tied, option).map { it.id })
        }
    }

    @Test
    fun `empty list stays empty`() {
        FeedSortOption.entries.forEach { option ->
            assertEquals(emptyList<Wish>(), sortWishes(emptyList(), option))
        }
    }
}

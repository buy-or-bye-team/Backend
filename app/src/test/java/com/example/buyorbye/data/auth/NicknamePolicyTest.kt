package com.example.buyorbye.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NicknamePolicyTest {

    @Test
    fun `valid nicknames pass`() {
        assertNull(NicknamePolicy.validate("mina"))
        assertNull(NicknamePolicy.validate("  jo  "))
        assertNull(NicknamePolicy.validate("민아"))
        assertNull(NicknamePolicy.validate("abcdefghij"))
    }

    @Test
    fun `blank and out of range lengths are rejected`() {
        assertEquals(NicknamePolicy.ERROR_REQUIRED, NicknamePolicy.validate("   "))
        assertEquals(NicknamePolicy.ERROR_LENGTH, NicknamePolicy.validate("a"))
        assertEquals(NicknamePolicy.ERROR_LENGTH, NicknamePolicy.validate("abcdefghijk"))
    }

    @Test
    fun `length counts code points like the frontend validator`() {
        // Two emoji are 4 UTF-16 chars but 2 characters.
        assertNull(NicknamePolicy.validate("😀😀"))
    }

    @Test
    fun `characters that break Firestore document ids are rejected`() {
        assertEquals(NicknamePolicy.ERROR_INVALID_CHARACTERS, NicknamePolicy.validate("a/b"))
        assertEquals(NicknamePolicy.ERROR_INVALID_CHARACTERS, NicknamePolicy.validate(".."))
        assertEquals(NicknamePolicy.ERROR_INVALID_CHARACTERS, NicknamePolicy.validate("__ab__"))
    }

    @Test
    fun `key is trimmed and case-insensitive`() {
        assertEquals("mina", NicknamePolicy.toKey("  MiNa "))
        assertEquals(NicknamePolicy.toKey("Mina"), NicknamePolicy.toKey("mina"))
    }

    @Test
    fun `requireKey throws with an English message for invalid input`() {
        val error = assertThrows(IllegalArgumentException::class.java) { NicknamePolicy.requireKey("x") }
        assertEquals(NicknamePolicy.ERROR_LENGTH, error.message)
        assertEquals("mina", NicknamePolicy.requireKey(" Mina "))
    }

    @Test
    fun `default candidates prefer the display name`() {
        val candidates = NicknamePolicy.defaultCandidates("Mina Kim", "mina@example.com", "uid12345xyz")

        assertEquals("MinaKim", candidates.first())
        assertEquals("MinaK_uid1", candidates[1])
        assertTrue(candidates.contains("user_uid12"))
    }

    @Test
    fun `default candidates fall back to email then user prefix`() {
        assertEquals("joon", NicknamePolicy.defaultCandidates(null, "joon@example.com", "abc").first())
        assertEquals("user", NicknamePolicy.defaultCandidates(" ", null, "abc").first())
    }

    @Test
    fun `default candidates are always valid and truncated to ten characters`() {
        val candidates = NicknamePolicy.defaultCandidates(
            displayName = "A very long display name/with slash",
            email = null,
            uid = "u-1"
        )

        assertTrue(candidates.isNotEmpty())
        candidates.forEach { candidate ->
            assertNull(candidate, NicknamePolicy.validate(candidate))
            assertTrue(NicknamePolicy.characterCount(candidate) <= NicknamePolicy.MAX_LENGTH)
        }
    }
}

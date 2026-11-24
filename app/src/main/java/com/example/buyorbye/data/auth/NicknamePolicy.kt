package com.example.buyorbye.data.auth

import java.util.Locale

/**
 * Nickname rules shared by sign up, nickname change, and the nicknames/{key} reservation docs.
 *
 * The reservation doc id is [toKey] (trimmed + lowercased), so "Mina" and "mina" collide.
 * firestore.rules recomputes the key with `nickname.trim().lower()`, so keep both in sync.
 */
object NicknamePolicy {
    const val MIN_LENGTH = 2
    const val MAX_LENGTH = 10

    const val ERROR_REQUIRED = "Nickname is required."
    const val ERROR_LENGTH = "Nickname must be 2-10 characters."
    const val ERROR_INVALID_CHARACTERS = "Nickname cannot contain '/' or be a reserved name."
    const val ERROR_TAKEN = "This nickname is already taken."

    private val reservedKeyPattern = Regex("^__.*__$")

    /** Returns an English error message, or null when the nickname is valid. */
    fun validate(nickname: String): String? {
        val trimmed = nickname.trim()
        return when {
            trimmed.isEmpty() -> ERROR_REQUIRED
            characterCount(trimmed) !in MIN_LENGTH..MAX_LENGTH -> ERROR_LENGTH
            !isValidDocumentId(toKey(trimmed)) -> ERROR_INVALID_CHARACTERS
            else -> null
        }
    }

    /** Normalized key used as the nicknames/{key} document id. */
    fun toKey(nickname: String): String = nickname.trim().lowercase(Locale.ROOT)

    /** Validates and returns the key, throwing IllegalArgumentException with an English message. */
    fun requireKey(nickname: String): String {
        validate(nickname)?.let { throw IllegalArgumentException(it) }
        return toKey(nickname)
    }

    /**
     * Default nickname candidates for a first-time social sign in, in priority order.
     * All returned candidates are valid; the caller picks the first one that is not taken.
     */
    fun defaultCandidates(displayName: String?, email: String?, uid: String): List<String> {
        val uidChars = uid.filter { it.isLetterOrDigit() }.ifEmpty { "0000" }
        val suffix = uidChars.take(4)

        val base = listOfNotNull(displayName, email?.substringBefore("@"))
            .map(::sanitize)
            .firstOrNull { characterCount(it) >= MIN_LENGTH }
            ?: "user"

        return listOf(
            takeCharacters(base, MAX_LENGTH),
            takeCharacters(base, MAX_LENGTH - 1 - suffix.length) + "_" + suffix,
            "user_" + uidChars.take(5),
            "user_" + uidChars.takeLast(5)
        )
            .distinct()
            .filter { validate(it) == null }
    }

    fun characterCount(value: String): Int = value.codePointCount(0, value.length)

    private fun sanitize(raw: String): String =
        raw.trim().filterNot { it.isWhitespace() || it == '/' }

    private fun takeCharacters(value: String, count: Int): String {
        if (count <= 0) return ""
        if (characterCount(value) <= count) return value
        return value.substring(0, value.offsetByCodePoints(0, count))
    }

    private fun isValidDocumentId(key: String): Boolean =
        key.isNotEmpty() && '/' !in key && key != "." && key != ".." && !reservedKeyPattern.matches(key)
}

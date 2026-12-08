package xyz.serenitty.silo.backup

/**
 * A rough hint, not a rule: 0 weak, 1 fair, 2 strong. Length counts most, and repeated characters do not count
 * toward it; Argon2 slows guessing, it cannot fix a short password.
 */
fun passwordStrength(password: CharSequence): Int {
    val distinct = password.toSet().size
    val classes = listOf<(Char) -> Boolean>(Char::isLowerCase, Char::isUpperCase, Char::isDigit, { c: Char -> !c.isLetterOrDigit() })
        .count { password.any(it) }
    return when {
        distinct < 6 -> 0
        distinct >= 10 && (password.length >= 16 || password.length >= 12 && classes >= 3) -> 2
        password.length >= 10 && classes >= 2 -> 1
        else -> 0
    }
}

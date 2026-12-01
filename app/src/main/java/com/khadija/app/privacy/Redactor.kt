package com.khadija.app.privacy

/**
 * Removes personal details before anything leaves the phone (opt-in feedback) or is kept in memory.
 * Pure Kotlin so it is unit-tested on the JVM. It is deliberately aggressive: a lost detail in a
 * feedback sample costs nothing, a leaked phone number or name does.
 */
object Redactor {
    private val email = Regex("[\\p{L}0-9._%+-]+@[\\p{L}0-9.-]+\\.[\\p{L}]{2,}")
    private val url = Regex("(https?://|www\\.)\\S+", RegexOption.IGNORE_CASE)
    private val handle = Regex("(?<![\\p{L}0-9])@[A-Za-z0-9_.]{2,}")
    // 7+ digits (Latin or Arabic-Indic), allowing spaces, dashes, dots and a leading +: phones, IDs, cards.
    private val longNumber = Regex("\\+?[0-9٠-٩](?:[\\s.\\-]?[0-9٠-٩]){6,}")
    private val address = Regex("(?<![\\p{L}])(شارع|ش\\.|عماره|عمارة|برج|بلوك|شقه|شقة|كمبوند|street|st\\.)\\s+\\S+(\\s+\\S+)?", RegexOption.IGNORE_CASE)
    private val myNameIs = Regex("(?<![\\p{L}])(اسمي|انا اسمي|أنا اسمي|my name is)\\s+\\S+", RegexOption.IGNORE_CASE)

    /** @param names names known to the app (the user's profile name, the trusted contact) */
    fun redact(text: String, names: Collection<String> = emptyList()): String {
        var t = text
        t = email.replace(t, "[إيميل]")
        t = url.replace(t, "[لينك]")
        t = handle.replace(t, "[حساب]")
        t = longNumber.replace(t, "[رقم]")
        t = address.replace(t, "[عنوان]")
        t = myNameIs.replace(t) { m -> m.groupValues[1] + " [اسم]" }
        names.map { it.trim() }.filter { it.length >= 2 }.sortedByDescending { it.length }.forEach { n ->
            t = Regex("(?<![\\p{L}])" + Regex.escape(n) + "(?![\\p{L}])", RegexOption.IGNORE_CASE).replace(t, "[اسم]")
        }
        return t
    }
}

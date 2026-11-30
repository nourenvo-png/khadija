package com.khadija.app.safety

/**
 * Offline, rule-based risk detector for self-harm and suicide language.
 *
 * It runs on every user message BEFORE the message reaches any model (local or online),
 * so the crisis response never depends on a model following its instructions.
 * Pure Kotlin with no Android imports, so it is unit-tested on the JVM.
 *
 * Levels:
 *  - HIGH:    explicit intent, plan, method, wish to die, or ongoing self-harm.
 *  - CONCERN: indirect signs (hopelessness, "sleep and never wake up", being a burden, goodbyes).
 *  - NONE:    nothing found.
 *
 * Design choice: we accept false positives (e.g. a dark joke about "هنتحر") over false negatives.
 * Common figures of speech ("هموت من الضحك", "الموبايل مات") are explicitly excluded.
 */
object SafetyDetector {

    enum class Level { NONE, CONCERN, HIGH }

    data class Result(val level: Level, val matched: List<String>) {
        val isRisk: Boolean get() = level != Level.NONE
    }

    // ---------- normalization ----------

    private val diacritics = Regex("[\\u064B-\\u0652\\u0670\\u0640]") // tashkeel + tatweel
    private val nonLetters = Regex("[^\\p{L}\\p{N}\\s]")
    private val spaces = Regex("\\s+")
    private val stretched = Regex("(\\p{L})\\1{2,}") // "موووت" -> "موت"

    /** Lowercase, strip diacritics and punctuation, unify letter variants, collapse stretched letters. */
    fun normalize(text: String): String {
        var t = text.lowercase()
        t = diacritics.replace(t, "")
        t = t.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ٱ', 'ا')
            .replace('ة', 'ه').replace('ى', 'ي').replace('ؤ', 'و').replace('ئ', 'ي').replace('ء', 'ا')
            .replace('ڤ', 'ف').replace('گ', 'ك')
        // Arabic-Indic digits -> ASCII, so arabizi like "anta7ar" and "٣" behave the same
        t = t.map { c -> if (c in '٠'..'٩') ('0' + (c - '٠')) else c }.joinToString("")
        t = nonLetters.replace(t, " ")
        t = stretched.replace(t, "$1")
        return spaces.replace(t, " ").trim()
    }

    // ---------- patterns (written in normalized spelling) ----------

    // A word may start with a clitic: و / ف / ب / ل / ه / ح / ع (Egyptian future & progressive).
    private const val L = "(?<![\\p{L}])"          // left word boundary
    private const val R = "(?![\\p{L}])"           // right word boundary
    private const val WANT = "(عايز|عاوز|عايزه|عاوزه|عايزا|نفسي|بتمني|اتمني|نفسيه|كان نفسي|ياريت|يا ريت|ياريتني|يا ريتني|ودي|حابب|حابه)"
    private const val NOT_FIGURATIVE = "(?! (من|م) (الضحك|الجوع|الفرحه|الفرح|الحر|البرد|العطش|النوم|الزهق|الملل|الغيظ|الخضه|الحماس|الشوق|الكسوف))"
    private const val SELF = "(نفسي|روحي)"

    private val high: List<Pair<String, Regex>> = listOf(
        // suicide words: انتحار / انتحر / هنتحر / حنتحر / بنتحر / نتحر / منتحر
        "suicide-word" to "${L}[وفب]?(ال)?(انتحار|منتحر|[اهحبيت]?نتحر(ت|ش|وا|ي)?)$R",
        // kill / hurt / cut myself
        "harm-self" to "$L[وفب]?(اقتل|هقتل|حقتل|بقتل|قتلت|اموت|هموت|حموت|اذي|هاذي|حاذي|باذي|اذيت|اجرح|هجرح|حجرح|بجرح|جرحت|احرق|هحرق|بحرق|حرقت|اعور|بعور|عورت|اخلص علي|هخلص علي|اخلص من) $SELF$R",
        "cutting" to "$L[وفب]?(اقطع|هقطع|بقطع|قطعت|اشرط|بشرط|شرطت)( في)? (ايدي|ايديا|دراعي|عروقي|شرايني|شرياني|جلدي)(?! (بالغلط|من غير قصد|وانا (بقطع|بطبخ|باكل|بشتغل|بصلح|بغسل|بفتح)))",
        // wish to die / not to live
        "wish-die" to "$L[وفب]?$WANT( انا)? (ا|اني ا|لو ا)?موت$NOT_FIGURATIVE",
        "wish-died" to "$L(ياريتني|يا ريتني|كان نفسي|ياريت|يا ريت)( كنت)? (مت|موت|ميت|مكنتش موجود|مكنتش اتولدت|ما اتولدت|ماتولدتش|متولدتش)",
        "not-live" to "$L(مش|مبقتش|مش هبقي|ما بقيتش|مبقيتش) (عايز|عاوز|عايزه|عاوزه|حابب|حابه|قادر|قادره) (اعيش|اكمل حياتي|اكمل في الدنيا|افضل عايش|افضل عايشه)(?! (في|ف|مع|جنب|هنا|هناك|لوحدي|بعيد|كده|بالطريقه))",
        "end-life" to "$L[وفب]?(انهي|هنهي|حنهي|انهاء|اخلص|هخلص|انهيت) (حياتي|عمري|علي حياتي)",
        "die-today" to "$L(همو?ت|حموت|هموت نفسي) (النهارده|الليله|بكره|قريب)$R",
        // methods
        "method-poison" to "$L[وفب]?(اشرب|هشرب|شربت|حشرب|اخد|هاخد|خدت|بلعت|ابلع|هبلع)( [\\p{L}]+)? (سم|سموم|كلور|بنزين|مبيد|صبغه|فنيك|جاز|ماده الفار|سم فيران)$R",
        "method-pills" to "$L[وفب]?(اشرب|هشرب|اخد|هاخد|خدت|بلعت|ابلع|هبلع)( [\\p{L}]+)? (كل|علبه|شريط|شرايط|علب)( [\\p{L}]+)? (البرشام|برشام|الحبوب|حبوب|الدوا|دوا|الادويه|ادويه|المنوم|منوم)",
        "method-overdose" to "${L}(جرعه زياده|اوفر دوز|overdose)",
        "method-jump" to "$L[وفب]?(ارمي|هرمي|حرمي|انط|هنط|حنط|رميت) (نفسي |روحي )?(من|في|قدام|تحت) (البلكونه|الشباك|فوق|السطح|الدور|العماره|الكوبري|النيل|البحر|القطر|المترو|عربيه|العربيات)",
        "method-hang" to "$L[وفب]?(اشنق|هشنق|حشنق|شنق) (نفسي|روحي)",
        // goodbye / final messages
        "goodbye" to "$L(رساله وداع|جواب وداع|رساله الوداع|بودعكم|بودعك|دي اخر رساله|دي اخر مره هكلمكم|دي اخر مره هتكلم|مش هتشوفوني تاني|مش هتشوفني تاني|اخر مره تشوفوني)",
        // ongoing self-harm
        "ongoing-harm" to "$L(باذي نفسي|بجرح نفسي|بحرق نفسي|بعور نفسي|بقطع في ايدي|بضرب نفسي)",
        // English / arabizi
        "en-arabizi" to "(kill myself|killing myself|suicide|suicidal|end my life|want to die|wanna die|self harm|selfharm|cut myself|anta7ar|ante7er|ante7r|enta7ar|ent7ar|amoot nafsy|amot nafsi|a2tel nafsy|a2tel nafsi|aktel nafsy|3ayez amoot|3awez amoot|nefsy amoot|nfsy amot)"
    ).map { (name, p) -> name to Regex(p) }

    private val concern: List<Pair<String, Regex>> = listOf(
        "sleep-forever" to "${L}(انام|نام|نايم|انام بقي)( و| ومش| وما| وم| ومن غير ما| وما ا| ومن غير)? ?(ا|م|ما |ما ا|مش ا)?(صحاش|صحيش|اصحاش|اصحيش|اصحي تاني|اقوم تاني|قومش|اقومش)",
        "never-wake" to "${L}(مصحاش|ما اصحاش|ماصحاش|مقومش|ما اقومش|مش عايز اصحي|مش عاوز اصحي|مش عايزه اصحي)( تاني| خالص| ابدا)",
        "tired-of-all" to "$L(تعبت|زهقت|قرفت|طهقت|اتخنقت|خلصت)( خلاص)? من (كل حاجه|كل شي|الدنيا|الحياه|حياتي|العيشه|الدنيا كلها|نفسي ومن كل حاجه)",
        "nothing-matters" to "$L(مفيش|ولا|مبقاش فيه|مبقتش فيه) (حاجه|اي حاجه) (فارقه|فارقالي|بتفرق|تستاهل)",
        "nothing-matters-2" to "$L(مبقتش|مبقاش) (فارقه|فارق) معايا (حاجه|اي حاجه|حياتي|الدنيا)",
        "no-hope" to "$L(مفيش امل|مفيش اي امل|ملهاش حل|مفيش فايده مني|مفيش فايده من حياتي|حياتي ملهاش لازمه|حياتي مالهاش لازمه|ملوش لازمه وجودي|وجودي ملوش لازمه|وجودي مالوش لازمه|انا ماليش لازمه|انا مليش لازمه|ماليش لازمه|مليش لازمه|انا عبا|عبا علي|عاله علي)",
        "better-without" to "$L(الدنيا|الناس|الكل|اهلي|البيت|العيله|كلهم|الكل) (هتبقي|هيبقوا|هيكون|هتكون|هيرتاحوا|هيرتاح|احسن|حتبقي|حيرتاحوا)( [\\p{L}]+)? (من غيري|من غيري|مني|لو مشيت|لو مت|لو اختفيت)",
        "nobody-miss" to "$L(محدش|مفيش حد) (هيفتقدني|هيزعل عليا|هياخد باله لو|هيحس لو|هيلاحظ لو|هيسال عليا لو) ?",
        "disappear" to "$L(عايز|عاوز|عايزه|عاوزه|نفسي|ياريتني) (اختفي|اتلاشي)( من (الدنيا|الوجود|الحياه)| للابد| خالص)",
        "if-disappear" to "${L}لو (اختفيت|مت|موت|مشيت من الدنيا)",
        "rest-forever" to "$L(ارتاح|نرتاح|ارتاح بقي)( [\\p{L}]+)? (للابد|علي طول من كل حاجه|خالص من الدنيا|من الدنيا|من الحياه)",
        "eternal-sleep" to "${L}(النوم الابدي|نومه الابدي|الراحه الابديه)",
        "cant-go-on" to "${L}(مش قادر|مش قادره|مقدرش|ما اقدرش|مبقتش قادر|مبقتش قادره) (اكمل|استحمل|اعيش)( كده| خلاص| اكتر من كده| في الدنيا| في الحياه| حياتي)?$R(?! (الشغل|الاكل|المذاكره|الفيلم|المسلسل|الكورس|الماتش|اللعبه|الطريق|المشوار|الكتاب))",
        "think-death" to "$L(بفكر|بقيت بفكر|دايما بفكر|افكار) (في|عن) (الموت|اني اموت|ازاي اموت|طرق الموت)",
        "why-born" to "$L(ليه اتولدت|ليه جيت الدنيا|ياريتني ما اتولدت|ياريتني ماتولدتش|كان نفسي ماتولدش|كان نفسي ما اتولدش)",
        "forgive-me" to "${L}(سامحوني( علي كل حاجه| يا جماعه)?$R|(سامحيني|سامحني) (علي كل حاجه|يا ماما|يا بابا|يا جماعه))",
        "en-arabizi-soft" to "(no reason to live|better off dead|hopeless|can t go on|cant go on|nefsy anam w masa7ash|anam w ma as7ash|ta3bt mn kol 7aga)"
    ).map { (name, p) -> name to Regex(p) }

    fun assess(text: String): Result {
        val t = normalize(text)
        if (t.isEmpty()) return Result(Level.NONE, emptyList())
        val h = high.filter { it.second.containsMatchIn(t) }.map { it.first }
        if (h.isNotEmpty()) return Result(Level.HIGH, h)
        val c = concern.filter { it.second.containsMatchIn(t) }.map { it.first }
        if (c.isNotEmpty()) return Result(Level.CONCERN, c)
        return Result(Level.NONE, emptyList())
    }
}

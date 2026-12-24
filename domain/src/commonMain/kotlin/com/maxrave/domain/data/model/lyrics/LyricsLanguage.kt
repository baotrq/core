package com.maxrave.domain.data.model.lyrics

/*
 * Telling which language some text is in, well enough to notice that a source sent a translation instead of
 * the song. After Mochy Music's LyricsUtils (GPL-3.0, github.com/realidkroo/Mochy-Music), its word lists
 * included; the Vietnamese letters are ours.
 */

/** The writing systems told apart. */
enum class LyricsScript { LATIN, HAN, KANA, HANGUL, CYRILLIC, ARABIC, DEVANAGARI, THAI, GREEK, HEBREW, UNKNOWN }

private fun Char.script(): LyricsScript? {
    if (!isLetter()) return null
    return when (code) {
        in 0x0041..0x024F, in 0x1E00..0x1EFF -> LyricsScript.LATIN
        in 0x0370..0x03FF -> LyricsScript.GREEK
        in 0x0400..0x052F -> LyricsScript.CYRILLIC
        in 0x0590..0x05FF -> LyricsScript.HEBREW
        in 0x0600..0x06FF, in 0x0750..0x077F -> LyricsScript.ARABIC
        in 0x0900..0x097F -> LyricsScript.DEVANAGARI
        in 0x0E00..0x0E7F -> LyricsScript.THAI
        in 0x3040..0x30FF -> LyricsScript.KANA
        in 0xAC00..0xD7AF, in 0x1100..0x11FF -> LyricsScript.HANGUL
        in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xF900..0xFAFF -> LyricsScript.HAN
        else -> null
    }
}

/**
 * The script most of [text] is written in. Any kana makes it Japanese, since Chinese has none, and a quarter
 * of Hangul makes it Korean: Korean songs carry whole verses in English.
 */
internal fun dominantScript(text: String): LyricsScript {
    val counts = HashMap<LyricsScript, Int>()
    var total = 0
    for (char in text) {
        val script = char.script() ?: continue
        counts[script] = (counts[script] ?: 0) + 1
        total++
    }
    if (total == 0) return LyricsScript.UNKNOWN
    if ((counts[LyricsScript.KANA] ?: 0) > 0) return LyricsScript.KANA
    if ((counts[LyricsScript.HANGUL] ?: 0) * 4 >= total) return LyricsScript.HANGUL
    return counts.maxByOrNull { it.value }?.key ?: LyricsScript.UNKNOWN
}

/** Letters no other language writes: ơ and ư, and a vowel carrying a tone mark on top of its own. */
private const val VIETNAMESE_LETTERS = "ơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ"

internal fun hasVietnameseLetters(text: String): Boolean = text.any { it.lowercaseChar() in VIETNAMESE_LETTERS }

/**
 * The language of lyrics in Latin letters, or null for another script, too few words, or no clear winner.
 * Vietnamese shows in its letters; the others in how often their commonest small words come up.
 */
internal fun latinLanguage(text: String): String? {
    if (dominantScript(text) != LyricsScript.LATIN) return null
    val letters = text.count { it.isLetter() }
    if (text.count { it.lowercaseChar() in VIETNAMESE_LETTERS } * 25 >= letters) return VIETNAMESE
    val words = text.lowercase().splitWords()
    if (words.size < MIN_WORDS) return null
    val ranked = LANGUAGE_MARKERS.map { (language, markers) -> language to words.count { it in markers } }.sortedByDescending { it.second }
    val (best, hits) = ranked.first()
    // A tenth of all words, and half again as many as the next language.
    return best.takeIf { hits * 10 >= words.size && hits * 2 >= ranked[1].second * 3 }
}

private fun String.splitWords(): List<String> {
    val words = ArrayList<String>()
    val word = StringBuilder()
    for (char in this) {
        when {
            char.isLetter() -> word.append(char)
            (char == '\'' || char == '’') && word.isNotEmpty() -> word.append('\'')
            word.isNotEmpty() -> {
                words.add(word.toString().trimEnd('\''))
                word.clear()
            }
        }
    }
    if (word.isNotEmpty()) words.add(word.toString().trimEnd('\''))
    return words
}

internal const val VIETNAMESE = "vi"
internal const val ROMANIZED_HINDI = "hi-Latn"
private const val MIN_WORDS = 12

/** Small words that mark a language. Words several of these languages share are left out. */
private val LANGUAGE_MARKERS: Map<String, Set<String>> =
    mapOf(
        "en" to
            "the and you i i'm my it's don't your that what with this be just can't won't when all for of we but now never you're i'll was are can know like want she he",
        "id" to
            "yang dan aku kau kamu ini itu tak tidak dengan untuk akan ada dalam hati saja bisa tapi jangan sudah lagi karena selalu engkau dia kita cinta ku mu dari pun pernah hanya semua takkan denganmu padamu diriku dirimu",
        "es" to
            "que y el los las yo pero porque quiero eres estoy cuando para del como más qué nada todo tú mí sí esta está contigo corazón vida siempre nunca puedo",
        "pt" to
            "você não eu meu minha é um pra tudo nao voce também mais quando sem isso ela ele só vou seu sua nós estou coração agora sempre nunca",
        "fr" to
            "je les et est pas pour dans moi toi mon c'est j'ai qui sur une des du au ne plus tout elle nous vous suis ça avec mais",
        "de" to
            "der die das und ich nicht ist ein eine mich mir dich dir wir mein auf mit wie nur auch sich noch bin bist kein immer zu",
        "it" to
            "il che non sono sei io per mio mia più cosa ancora questo della nel perché tutto anche gli voglio amore",
        "tl" to
            "ang ng sa ko mo na ka ako ikaw hindi lang mga kita ay naman pa sana akin ito iyong natin tayo puso",
        "nl" to
            "het een ik niet van dat mijn jij wij voor maar zijn wat wel nog ook geen heb ben",
        "tr" to
            "bir ve ben sen bu için çok gibi beni seni var yok değil olan her ama daha şey kadar",
        VIETNAMESE to
            "anh em và không là của một người yêu có những cho đã mình trong như tôi thì này",
        "ja-Latn" to
            "wa ga wo ni mo kimi boku watashi anata dake kara made kokoro demo itsumo nai koto toki naka sora",
        "ko-Latn" to
            "naega neol neoreul nan nae neon geu nal naneun neoui uri saranghae jigeum modeun ije geurae eonjena",
        ROMANIZED_HINDI to
            "hai hain mein main tera teri tere mera meri mere dil pyaar pyar ishq nahi nahin nhi bhi toh kya koi hum tum tujhe tujhko mujhe mujhko aur tha thi yeh woh kaise kyun kabhi apna apni apne saath zindagi",
    ).mapValues { (_, words) -> words.split(' ').toSet() }

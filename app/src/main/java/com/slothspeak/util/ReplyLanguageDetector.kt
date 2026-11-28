package com.slothspeak.util

import com.slothspeak.data.PiperLanguage

/**
 * Fast, deterministic English-vs-French detection for LLM replies.
 *
 * Used to pick the Piper voice that reads a reply aloud. Zero dependencies and
 * no allocation-heavy NLP: French diacritics plus the frequency of a small set
 * of French / English function words are plenty for sentence-length replies.
 *
 * Code fences, inline code and URLs are stripped first so a French reply full
 * of English identifiers (or the other way round) is not misclassified.
 * Ties, neutral text and empty text default to [PiperLanguage.EN].
 */
object ReplyLanguageDetector {

    /** Diacritics that are (near-)exclusive to French. */
    private const val FRENCH_DIACRITICS = "àâäçéèêëîïôöùûüÿœæ"

    /** A French diacritic is worth more than a single function word. */
    private const val DIACRITIC_WEIGHT = 2.5f

    /**
     * French function words. Kept disjoint from [ENGLISH_WORDS] except for
     * genuinely shared spellings ("a", "on", "plus", "or") and cognates such
     * as "possible", which are left out of both so they cannot vote.
     */
    internal val FRENCH_WORDS: Set<String> = setOf(
        "le", "la", "les", "une", "des", "du", "et", "est", "que", "qui",
        "dans", "pour", "pas", "avec", "sur", "au", "aux", "ce", "cette", "ces",
        "sont", "etre", "ete", "avoir", "mais", "ne", "comme", "tout", "tous",
        "toute", "tres", "aussi", "bien", "peut", "votre", "notre", "mon", "ma",
        "mes", "je", "tu", "il", "elle", "nous", "vous", "ils", "elles", "se",
        "sa", "son", "ses", "leur", "leurs", "ou", "dont", "donc", "quand",
        "alors", "chaque", "entre", "encore", "sans", "sous", "vers", "chez",
        "depuis", "pendant", "toujours", "jamais", "faire", "fait", "dire",
        "voici", "voila", "ainsi", "cependant", "toutefois", "egalement",
        "notamment", "oui", "bonjour", "merci", "fichier", "fichiers",
        "reponse", "selon", "deja", "apres", "avant", "ici", "maintenant",
        "quelques", "beaucoup", "peu", "moins", "meme", "autre", "autres",
        "car", "afin", "lorsque", "puisque", "tandis", "parce", "surtout",
        "environ", "seulement", "deux", "trois", "premier", "premiere",
        "nouveau", "nouvelle", "nouvelles", "donnees", "utiliser", "utilise",
        "besoin", "exemple", "ensuite", "enfin", "debut", "fin"
    )

    /** English function words, kept disjoint from [FRENCH_WORDS]. */
    internal val ENGLISH_WORDS: Set<String> = setOf(
        "the", "and", "is", "are", "was", "were", "be", "been", "being", "of",
        "in", "for", "with", "that", "this", "these", "those", "it", "its",
        "as", "at", "by", "from", "you", "your", "we", "our", "they", "their",
        "he", "she", "his", "her", "not", "do", "does", "did", "have", "has",
        "had", "can", "will", "would", "should", "could", "there", "here",
        "what", "which", "who", "when", "where", "how", "if", "then", "than",
        "so", "very", "also", "more", "most", "all", "any", "some", "just",
        "about", "into", "out", "only", "me", "my", "mine", "to", "an", "but",
        "because", "while", "after", "before", "between", "through", "during",
        "above", "below", "both", "each", "few", "other", "same", "own", "too",
        "now", "get", "make", "like", "use", "need", "want", "know", "think",
        "see", "look", "say", "said", "one", "two", "first", "new", "file",
        "files", "answer", "yes", "hello", "thanks", "please", "let", "may",
        "might", "must", "shall", "still", "yet", "such", "however",
        "therefore", "though", "although", "unless", "until", "since", "data",
        "example", "using"
    )

    /** Short French elisions left over once apostrophes are removed ("l'application"). */
    private val FRENCH_ELISIONS: Set<String> = setOf("l", "d", "qu", "c", "j", "m", "n")

    /** Fenced code blocks, inline code, markdown links, URLs, html-ish tags. */
    private val STRIPPED_PATTERNS = listOf(
        Regex("```[\\s\\S]*?```"),
        Regex("`[^`\\n]*`"),
        Regex("!?\\[[^\\]]*\\]\\([^)]*\\)"),
        Regex("https?://\\S+"),
        Regex("www\\.\\S+"),
        Regex("<[^>\\n]+>")
    )

    private val WORD_REGEX = Regex("[a-zA-ZÀ-ÿœŒæÆ]+")

    /**
     * Detects the language of [text].
     *
     * @return [PiperLanguage.FR] when French signals dominate, otherwise
     *   [PiperLanguage.EN] (the default for empty, numeric or neutral text).
     */
    fun detect(text: String): PiperLanguage {
        val cleaned = stripNoise(text)
        if (cleaned.isBlank()) return PiperLanguage.EN

        var frenchDiacritics = 0
        for (char in cleaned) {
            if (FRENCH_DIACRITICS.indexOf(char.lowercaseChar()) >= 0) frenchDiacritics++
        }

        var frenchWords = 0
        var englishWords = 0
        for (match in WORD_REGEX.findAll(cleaned.lowercase())) {
            val word = match.value
            if (word in FRENCH_WORDS) {
                frenchWords++
            } else if (word in ENGLISH_WORDS) {
                englishWords++
            } else if (word in FRENCH_ELISIONS) {
                frenchWords++
            }
        }

        val frenchScore = frenchWords + frenchDiacritics * DIACRITIC_WEIGHT
        return if (frenchScore > englishWords) PiperLanguage.FR else PiperLanguage.EN
    }

    private fun stripNoise(text: String): String {
        var cleaned = text
        for (pattern in STRIPPED_PATTERNS) {
            cleaned = pattern.replace(cleaned, " ")
        }
        return cleaned
    }
}

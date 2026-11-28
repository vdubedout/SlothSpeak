package com.slothspeak.util

import com.slothspeak.data.PiperLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * English-vs-French reply detection for automatic Piper voice selection
 * (issue #17). Pure JVM — no Android dependencies.
 */
class ReplyLanguageDetectorTest {

    @Test
    fun englishReply_detectedAsEnglish() {
        val text = "The file you asked about is in the project root, and it is " +
            "ready to be opened. You can also look at the tests for examples."
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect(text))
    }

    @Test
    fun frenchReplyWithAccents_detectedAsFrench() {
        val text = "Voici la réponse à votre question. Le fichier est déjà présent " +
            "dans le projet et il est prêt à être ouvert."
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect(text))
    }

    @Test
    fun unaccentedFrench_detectedAsFrenchFromFunctionWords() {
        // Deliberately stripped of accents — function-word frequency must carry it.
        val text = "Le fichier que tu cherches est dans le dossier du projet et il " +
            "est deja pret pour la lecture des reponses."
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect(text))
    }

    @Test
    fun shortFrenchPhrase_detectedAsFrench() {
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect("Oui, c'est fait."))
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect("Très bien, merci."))
    }

    @Test
    fun shortEnglishPhrase_detectedAsEnglish() {
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect("Yes, it is done."))
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect("That looks good to me."))
    }

    @Test
    fun englishReplyWithFrenchCodeBlock_staysEnglish() {
        val text = """
            Here is the snippet you requested. Run it from the project root and the
            build should pass.

            ```kotlin
            // Le fichier est déjà prêt et la réponse est dans le dossier du projet
            val reponse = "voici la réponse à votre question"
            ```
        """.trimIndent()
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect(text))
    }

    @Test
    fun frenchReplyWithEnglishCodeAndUrls_staysFrench() {
        val text = """
            Voici la commande à exécuter. Le résultat est ensuite écrit dans le
            fichier de sortie. La documentation se trouve ici :
            https://example.com/docs/the-answer-is-here-and-the-file-list

            ```
            git status --short && echo "the answer is in the file"
            ```
        """.trimIndent()
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect(text))
    }

    @Test
    fun inlineCodeAndUrls_areIgnored() {
        val french = "Utilise `The Answer Is In The File` pour lire la réponse."
        assertEquals(PiperLanguage.FR, ReplyLanguageDetector.detect(french))
    }

    @Test
    fun emptyAndNeutralText_defaultsToEnglish() {
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect(""))
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect("   \n\t "))
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect("1234 5678 90%"))
        assertEquals(PiperLanguage.EN, ReplyLanguageDetector.detect("!!! ???"))
    }

    @Test
    fun detectionIsDeterministic() {
        val text = "Le fichier est prêt. The file is ready."
        val first = ReplyLanguageDetector.detect(text)
        repeat(5) { assertEquals(first, ReplyLanguageDetector.detect(text)) }
    }

    /**
     * The word lists must stay disjoint: an overlap (a cognate such as
     * "possible") would count for both languages and cancel itself out.
     */
    @Test
    fun frenchAndEnglishWords_areDisjoint() {
        val overlap = ReplyLanguageDetector.FRENCH_WORDS
            .intersect(ReplyLanguageDetector.ENGLISH_WORDS)
        assertTrue("word lists overlap on $overlap", overlap.isEmpty())
    }
}

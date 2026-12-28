package dev.dictadolocal.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextCorrectorTest {

    @Test
    fun removeFillers_cleansHesitationsAndStutters() {
        val input = "eh, mañana voy a a revisar el el documento mmm antes de enviarlo"
        val result = TextCorrector.removeFillers(input)
        assertEquals("mañana voy a revisar el documento antes de enviarlo", result)
    }

    @Test
    fun acceptable_allowsPunctuationAccentsAndCasingOnly() {
        val src = "cual es la capital de portugal y a que hora sale el tren"
        val out = "¿Cuál es la capital de Portugal y a qué hora sale el tren?"
        assertTrue(TextCorrector.acceptable(src, out))
    }

    @Test
    fun acceptable_rejectsChangedNumbersOrHallucinations() {
        assertFalse(TextCorrector.acceptable("envia 15 archivos", "Envía 50 archivos."))
        assertFalse(TextCorrector.acceptable("hola mundo", "Claro, aquí tienes tu texto:\nHola mundo."))
        assertFalse(TextCorrector.acceptable("hola mundo", "<transcripcion>Hola mundo.</transcripcion>"))
    }

    @Test
    fun mergeForm_keepsOriginalWordsWhenModelSubstitutesAWord() {
        val src = "revisa este contrato y mandaselo a laura hoy"
        val llm = "Revisa ese documento y mándaselo a Laura hoy."
        val merged = TextCorrector.mergeForm(src, llm)
        assertEquals("Revisa este contrato y mándaselo a Laura hoy.", merged)
    }

    @Test
    fun splitPieces_respectsSentenceBoundaries() {
        val text = "Primera frase corta. Segunda frase también corta. Tercera frase final."
        val pieces = TextCorrector.splitPieces(text, limit = 6)
        assertEquals(3, pieces.size)
        assertEquals("Primera frase corta.", pieces[0])
    }

    @Test
    fun normalizeForSearch_stripsAccentsAndCase() {
        assertEquals("manana revisare garcia", HistoryStore.normalizeForSearch("Mañana Revisaré García"))
    }

    @Test
    fun whisperPrompt_includesDictionaryAndContext() {
        val prompt = TextCorrector.buildWhisperPrompt("Groq, Parakeet, Kotlin", "Estoy probando")
        assertTrue(prompt.contains("Parakeet"))
        assertTrue(prompt.contains("Estoy probando"))
    }

    @Test
    fun acceptableSmart_blocksChattyRepliesAndAllowsPhoneticFixes() {
        assertTrue(TextCorrector.acceptableSmart("vamos a probar para git en codling", "Vamos a probar Parakeet en Kotlin."))
        assertFalse(TextCorrector.acceptableSmart("hola", "Claro, aquí tienes la transcripción corregida: Hola."))
    }

    @Test
    fun dictionaryAliasesAndSnippets_workDeterministicallyOffline() {
        val dict = listOf(DictionaryEntry("Parakeet", "para git"), DictionaryEntry("Kotlin", "codling"))
        assertEquals("Vamos a probar Parakeet en Kotlin", UserDataStore.applyDictionaryAliases("Vamos a probar para git en codling", dict))

        val snippets = listOf(SnippetEntry("mi correo", "hola@ejemplo.com"))
        assertEquals("hola@ejemplo.com", UserDataStore.applySnippets("Mi correo.", snippets))
        assertEquals("Escríbeme a hola@ejemplo.com hoy", UserDataStore.applySnippets("Escríbeme a mi correo hoy", snippets))
    }

    @Test
    fun localStyle_stripsTrailingPeriodInShortCasualMessages() {
        assertEquals("nos vemos a las diez", UserDataStore.applyLocalStyle("nos vemos a las diez.", WritingStyle.CASUAL))
        assertEquals("Nos vemos a las diez.", UserDataStore.applyLocalStyle("Nos vemos a las diez.", WritingStyle.FORMAL))
    }
}

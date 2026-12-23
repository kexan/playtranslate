package com.playtranslate.ui

import android.content.Context
import android.util.Log
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.jitenStatusKinds
import com.playtranslate.jiten.jitenWordIdentity
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.SourceLanguageEngines
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.DictionaryResponse
import com.playtranslate.model.headwordDisplay
import com.playtranslate.model.selectHeadword
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** JitenReader's default outline palette: purple new, amber learning, red
 *  due, and a dimmed muted outline for blacklisted/suspended words. Other
 *  states keep the definitions view's default accent outline. */
internal const val JITEN_COLOR_NEW: Int = 0xFFA566EF.toInt()
internal const val JITEN_COLOR_LEARNING: Int = 0xFFD08700.toInt()
internal const val JITEN_COLOR_DUE: Int = 0xFFFF4500.toInt()
internal const val JITEN_COLOR_MUTED: Int = 0x809AA1A8.toInt()

/** The outline color for a word's Jiten [kinds], or null for the default
 *  accent outline. Combined states follow the same priority JitenReader
 *  gives them: dimmed blacklisted/suspended, then due, then new, then
 *  learning. */
internal fun jitenBoxHighlightColor(kinds: List<JitenStatusKind>): Int? = when {
    JitenStatusKind.BLACKLISTED in kinds || JitenStatusKind.SUSPENDED in kinds ->
        JITEN_COLOR_MUTED
    JitenStatusKind.DUE in kinds -> JITEN_COLOR_DUE
    JitenStatusKind.NEW in kinds -> JITEN_COLOR_NEW
    JitenStatusKind.LEARNING in kinds -> JITEN_COLOR_LEARNING
    else -> null
}

internal fun jitenBoxHighlightColor(states: List<Int>?, tracked: Boolean): Int? =
    jitenBoxHighlightColor(jitenStatusKinds(states, tracked))

/**
 * Resolves the Jiten status of the words boxed in a Definitions capture and
 * returns the outline color (keyed by `(lineIndex, tokenIndex)`) for the
 * states JitenReader paints. The local dictionary gives each token its
 * identity (the same identity the word detail and drag lens use), and the
 * repository resolves and reads the states in batches. Non-JA captures, an
 * unconfigured key, the display toggle, and every failure degrade to no
 * highlights; cancellation still propagates.
 */
internal class JitenOverlayHighlighter(
    context: Context,
    private val prefs: Prefs = Prefs(context),
    private val repository: JitenRepository? = null,
    private val lookup: (suspend (String, String?) -> DictionaryResponse?)? = null,
) {
    private val appContext: Context = context.applicationContext ?: context

    suspend fun highlights(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): Map<Pair<Int, Int>, Int> {
        return try {
            if (sourceLangId != SourceLangId.JA) return emptyMap()
            if (prefs.jitenApiKey.isBlank() || !prefs.jitenShowStatus) return emptyMap()
            withContext(Dispatchers.IO) { load(sourceLangId, lines, tokens) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jiten highlights unavailable: ${e.javaClass.simpleName}")
            emptyMap()
        }
    }

    private suspend fun load(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): Map<Pair<Int, Int>, Int> {
        val entryCache = HashMap<Pair<String, String?>, DictionaryEntry?>()
        val identityCache = HashMap<Triple<String, String, String?>, JitenWordIdentity?>()
        val slotsByIdentity = LinkedHashMap<JitenWordIdentity, MutableList<Pair<Int, Int>>>()

        for (lineIndex in lines.indices) {
            val lineTokens = tokens.getOrNull(lineIndex) ?: continue
            for (tokenIndex in lineTokens.indices) {
                val token = lineTokens[tokenIndex]
                val lookupKey = token.lookupForm to token.reading
                val entry = if (entryCache.containsKey(lookupKey)) {
                    entryCache[lookupKey]
                } else {
                    val found = lookupEntry(sourceLangId, token.lookupForm, token.reading)
                    entryCache[lookupKey] = found
                    found
                }
                val identityKey = Triple(token.surface, token.lookupForm, token.reading)
                val identity = if (identityCache.containsKey(identityKey)) {
                    identityCache[identityKey]
                } else {
                    val computed = entry?.let { e ->
                        val display = e.headwordDisplay(
                            e.selectHeadword(token.surface, token.lookupForm, token.reading),
                            token.surface,
                        )
                        jitenWordIdentity(e, display, token.lookupForm, token.reading, token.surface)
                    }
                    identityCache[identityKey] = computed
                    computed
                } ?: continue
                slotsByIdentity.getOrPut(identity) { mutableListOf() }
                    .add(lineIndex to tokenIndex)
            }
        }
        if (slotsByIdentity.isEmpty()) return emptyMap()

        val repo = repository ?: JitenRepository.get(appContext)
        val session = repo.session() ?: return emptyMap()
        val resolved = repo.resolveStatuses(session, slotsByIdentity.keys.toList())
            .getOrNull() ?: return emptyMap()

        val result = LinkedHashMap<Pair<Int, Int>, Int>()
        for ((identity, slots) in slotsByIdentity) {
            val snapshot = resolved[identity]?.snapshot ?: continue
            val color = jitenBoxHighlightColor(snapshot.states, snapshot.tracked) ?: continue
            for (slot in slots) result[slot] = color
        }
        return result
    }

    private suspend fun lookupEntry(
        sourceLangId: SourceLangId,
        lookupForm: String,
        reading: String?,
    ): DictionaryEntry? {
        return try {
            val response = if (lookup != null) {
                lookup(lookupForm, reading)
            } else {
                SourceLanguageEngines.get(appContext, sourceLangId).lookup(lookupForm, reading)
            }
            response?.entries?.firstOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jiten local lookup failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        const val TAG = "JitenOverlayHighlighter"
    }
}

package com.playtranslate.ui

import android.content.Context
import android.util.Log
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.jitenDisplayedWordIdentity
import com.playtranslate.jiten.jitenStatusKinds
import com.playtranslate.language.SourceLangId
import com.playtranslate.language.SourceLanguageEngines
import com.playtranslate.language.TokenSpan
import com.playtranslate.model.DictionaryEntry
import com.playtranslate.model.headwordDisplay
import com.playtranslate.model.selectHeadword
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext

/** JitenReader palette: purple new, amber learning, red due, dimmed neutral
 *  for blacklisted/suspended; all other states have no style. */
internal const val JITEN_COLOR_NEW: Int = 0xFFA566EF.toInt()
internal const val JITEN_COLOR_LEARNING: Int = 0xFFD08700.toInt()
internal const val JITEN_COLOR_DUE: Int = 0xFFFF4500.toInt()
internal const val JITEN_COLOR_MUTED: Int = 0x80808080.toInt()

/** Priority: blacklisted/suspended, due, new, learning; null if unstyled. */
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

/** Which surface's toggle/marker the highlighter serves: overlay or source. */
internal enum class JitenHighlightSurface {
    OVERLAY,
    SOURCE,
}

/** Per-word update validation: ALLOWED paints, INELIGIBLE clears, and
 *  STALE_SESSION/UNKNOWN are no-ops that never clear another update. */
internal enum class JitenUpdateCheck {
    ALLOWED,
    INELIGIBLE,
    STALE_SESSION,
    UNKNOWN,
}

/** One highlight load's colors and identities; [paletteActive] says whether
 *  the palette or fallback markers draw, and [isCurrent] revalidates the
 *  eligibility/session at publication (false on EMPTY/non-cancellation
 *  failure). An all-neutral authoritative load passes paletteActive=true. */
internal abstract class JitenCurrentResult(
    private val current: suspend () -> Boolean,
) {
    suspend fun isCurrent(): Boolean = try {
        current()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

internal class JitenHighlightResult(
    val colors: Map<Pair<Int, Int>, Int>,
    val paletteActive: Boolean = colors.isNotEmpty(),
    /** The identity each classified box slot resolved under, keyed by
     *  `(lineIndex, tokenIndex)`, so an immediate review/add update recolors
     *  only the exact identity's slots. */
    val identitiesBySlot: Map<Pair<Int, Int>, JitenWordIdentity> = emptyMap(),
    current: suspend () -> Boolean = { false },
) : JitenCurrentResult(current) {
    companion object {
        val EMPTY = JitenHighlightResult(emptyMap(), paletteActive = false)
    }
}

/** Source-text load's colors by char range, with the same publication check. */
internal class JitenSpanHighlightResult(
    val colors: Map<IntRange, Int>,
    /** The Jiten identity each claimed span range was resolved under, for
     *  matching a reviewed/added identity to only the spans it colors. */
    val rangesByIdentity: Map<JitenWordIdentity, List<IntRange>> = emptyMap(),
    current: suspend () -> Boolean = { false },
) : JitenCurrentResult(current) {
    companion object {
        val EMPTY = JitenSpanHighlightResult(emptyMap())
    }
}

/** Resolves boxed tokens' Jiten states in batches and returns their outline
 *  colors; inactive/unconfigured/non-authoritative/failed loads degrade to
 *  no highlights, cancellation propagates. */
internal class JitenOverlayHighlighter(
    context: Context,
    private val prefs: Prefs = Prefs(context),
    private val repository: JitenRepository? = null,
    private val surface: JitenHighlightSurface = JitenHighlightSurface.OVERLAY,
) {
    private val appContext: Context = context.applicationContext ?: context

    private enum class Eligibility { ELIGIBLE, INELIGIBLE, UNKNOWN }

    private suspend fun eligibility(sourceLangId: SourceLangId): Eligibility {
        if (sourceLangId != SourceLangId.JA) return Eligibility.INELIGIBLE
        return try {
            val enabled = when (surface) {
                JitenHighlightSurface.OVERLAY -> prefs.jitenHighlightOverlay
                JitenHighlightSurface.SOURCE -> prefs.jitenHighlightSource
            }
            if (prefs.jitenApiKey.isNotBlank() && enabled) {
                Eligibility.ELIGIBLE
            } else {
                Eligibility.INELIGIBLE
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            Eligibility.UNKNOWN
        }
    }

    /** JA, a configured key and this surface's highlight toggle are all on. */
    suspend fun isEligible(sourceLangId: SourceLangId): Boolean =
        eligibility(sourceLangId) == Eligibility.ELIGIBLE

    /** Eligibility plus the producing operation's [session] still current. */
    suspend fun isCurrent(sourceLangId: SourceLangId, session: JitenSession): Boolean =
        updateCheck(sourceLangId, session) == JitenUpdateCheck.ALLOWED

    /** Stale/unknown rejections stay distinct from confirmed inactive display. */
    suspend fun updateCheck(sourceLangId: SourceLangId, session: JitenSession): JitenUpdateCheck {
        return when (eligibility(sourceLangId)) {
            Eligibility.INELIGIBLE -> JitenUpdateCheck.INELIGIBLE
            Eligibility.UNKNOWN -> JitenUpdateCheck.UNKNOWN
            Eligibility.ELIGIBLE -> try {
                val repo = repository ?: JitenRepository.get(appContext)
                if (repo.isAccountCurrent(session)) {
                    JitenUpdateCheck.ALLOWED
                } else {
                    JitenUpdateCheck.STALE_SESSION
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                JitenUpdateCheck.UNKNOWN
            }
        }
    }

    /** Account changes and this surface's toggle/API key changes, seeded. */
    fun changes(
        sourceLangId: SourceLangId,
        surface: JitenHighlightSurface = this.surface,
    ): Flow<Unit> {
        if (sourceLangId != SourceLangId.JA) return emptyFlow()
        val toggleKey = when (surface) {
            JitenHighlightSurface.OVERLAY -> Prefs.KEY_JITEN_HIGHLIGHT_OVERLAY
            JitenHighlightSurface.SOURCE -> Prefs.KEY_JITEN_HIGHLIGHT_SOURCE
        }
        return merge(
            prefs.observe(toggleKey, Prefs.KEY_JITEN_API_KEY).drop(1),
            flow {
                val configured = try {
                    prefs.jitenApiKey.isNotBlank()
                } catch (_: Throwable) {
                    false
                }
                // No colors can have been shown without a configured key.
                if (!configured) return@flow
                val repo = repository ?: JitenRepository.get(appContext)
                repo.accountChanges.drop(1).collect { emit(Unit) }
            },
        )
    }

    private suspend fun <T> guarded(logMessage: String, fallback: T, block: suspend () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "$logMessage: ${e.javaClass.simpleName}")
            fallback
        }

    suspend fun highlights(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): JitenHighlightResult = guarded("Jiten highlights unavailable", JitenHighlightResult.EMPTY) {
        if (!isEligible(sourceLangId)) return@guarded JitenHighlightResult.EMPTY
        withContext(Dispatchers.IO) { load(sourceLangId, lines, tokens) }
    }

    private class LookupCaches {
        val entries = HashMap<Pair<String, String?>, DictionaryEntry?>()
        val identities = HashMap<Triple<String, String, String?>, JitenWordIdentity?>()
    }

    private suspend fun cachedEntry(
        sourceLangId: SourceLangId,
        lookupForm: String,
        reading: String?,
        caches: LookupCaches,
    ): DictionaryEntry? {
        val key = lookupForm to reading
        if (caches.entries.containsKey(key)) return caches.entries[key]
        return lookupEntry(sourceLangId, lookupForm, reading).also { caches.entries[key] = it }
    }

    private suspend fun cachedIdentity(
        sourceLangId: SourceLangId,
        surface: String,
        headword: String,
        displayWord: String,
        lookupForm: String,
        reading: String?,
        caches: LookupCaches,
    ): JitenWordIdentity? {
        val key = Triple(surface, lookupForm, reading)
        if (caches.identities.containsKey(key)) return caches.identities[key]
        val entry = cachedEntry(sourceLangId, lookupForm, reading, caches)
        val identity = entry?.let { e ->
            val display = e.headwordDisplay(
                e.selectHeadword(headword, lookupForm, reading),
                displayWord,
            )
            jitenDisplayedWordIdentity(e, display, lookupForm, reading, surface)
        }
        caches.identities[key] = identity
        return identity
    }

    private suspend fun load(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): JitenHighlightResult {
        val caches = LookupCaches()
        val slotsByIdentity = LinkedHashMap<JitenWordIdentity, MutableList<Pair<Int, Int>>>()

        for (lineIndex in lines.indices) {
            val lineTokens = tokens.getOrNull(lineIndex) ?: continue
            for (tokenIndex in lineTokens.indices) {
                val token = lineTokens[tokenIndex]
                val reading = token.reading?.ifBlank { null }
                val identity = cachedIdentity(
                    sourceLangId,
                    surface = token.surface,
                    headword = token.surface,
                    displayWord = token.surface,
                    lookupForm = token.lookupForm,
                    reading = reading,
                    caches = caches,
                ) ?: continue
                slotsByIdentity.getOrPut(identity) { mutableListOf() }
                    .add(lineIndex to tokenIndex)
            }
        }
        if (slotsByIdentity.isEmpty()) return JitenHighlightResult.EMPTY
        val identitiesBySlot = LinkedHashMap<Pair<Int, Int>, JitenWordIdentity>()
        for ((identity, slots) in slotsByIdentity) {
            for (slot in slots) identitiesBySlot[slot] = identity
        }

        val repo = repository ?: JitenRepository.get(appContext)
        val session = repo.session() ?: return JitenHighlightResult.EMPTY
        if (!isEligible(sourceLangId)) return JitenHighlightResult.EMPTY
        val resolved = repo.resolveStatuses(session, slotsByIdentity.keys.toList())
            .getOrNull() ?: return JitenHighlightResult.EMPTY
        if (!isEligible(sourceLangId) || !repo.isAccountCurrent(session)) {
            return JitenHighlightResult.EMPTY
        }

        val colors = LinkedHashMap<Pair<Int, Int>, Int>()
        var authoritative = false
        for ((identity, slots) in slotsByIdentity) {
            val snapshot = resolved[identity]?.snapshot ?: continue
            // A state read that failed (or was superseded) leaves a
            // non-authoritative cached snapshot; leave the word
            // unhighlighted rather than paint a possibly stale cached color.
            if (!snapshot.authoritative) continue
            authoritative = true
            val color = jitenBoxHighlightColor(snapshot.states, snapshot.tracked) ?: continue
            for (slot in slots) colors[slot] = color
        }
        // No authoritative state: fall back to plain accent markers.
        if (!authoritative) return JitenHighlightResult.EMPTY
        return JitenHighlightResult(
            colors = colors,
            paletteActive = true,
            identitiesBySlot = identitiesBySlot,
        ) {
            isEligible(sourceLangId) && repo.isAccountCurrent(session)
        }
    }

    /** Span palette: dictionary identities -> batched colors by char range.
     *  Only styled states color; an eligible current classification keeps
     *  [JitenSpanHighlightResult.rangesByIdentity] even when colors are empty
     *  (non-authoritative/failed resolve) so newer overrides stay merged. */
    suspend fun highlightsForSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): JitenSpanHighlightResult =
        guarded("Jiten source highlights unavailable", JitenSpanHighlightResult.EMPTY) {
            if (!isEligible(sourceLangId)) return@guarded JitenSpanHighlightResult.EMPTY
            withContext(Dispatchers.IO) { loadSpans(sourceLangId, spans) }
        }

    /** Local identity -> ranges classification for immediate updates while a
     *  batch color load is still in flight. */
    suspend fun rangesByIdentityForSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): Map<JitenWordIdentity, List<IntRange>> {
        if (spans.isEmpty()) return emptyMap()
        return guarded("Jiten span identities unavailable", emptyMap()) {
            withContext(Dispatchers.IO) { classifySpans(sourceLangId, spans) }
        }
    }

    private suspend fun classifySpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): Map<JitenWordIdentity, List<IntRange>> {
        val caches = LookupCaches()
        val rangesByIdentity = LinkedHashMap<JitenWordIdentity, MutableList<IntRange>>()
        val claimedRanges = HashSet<IntRange>()

        for (span in spans) {
            if (span.range.isEmpty() || span.range in claimedRanges) continue
            claimedRanges.add(span.range)
            val reading = span.reading.ifEmpty { null }
            val identity = cachedIdentity(
                sourceLangId,
                surface = span.token.surface,
                headword = span.lookupForm,
                displayWord = span.lookupForm,
                lookupForm = span.lookupForm,
                reading = reading,
                caches = caches,
            ) ?: continue
            rangesByIdentity.getOrPut(identity) { mutableListOf() }.add(span.range)
        }
        return rangesByIdentity.mapValues { it.value.toList() }
    }

    private suspend fun loadSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): JitenSpanHighlightResult {
        if (spans.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val rangesByIdentity = classifySpans(sourceLangId, spans)
        if (rangesByIdentity.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val colors = LinkedHashMap<IntRange, Int>()

        val repo = repository ?: JitenRepository.get(appContext)
        val session = repo.session() ?: return JitenSpanHighlightResult.EMPTY
        if (!isEligible(sourceLangId)) return JitenSpanHighlightResult.EMPTY
        val resolved = repo.resolveStatuses(session, rangesByIdentity.keys.toList()).getOrNull()
        if (!isEligible(sourceLangId) || !repo.isAccountCurrent(session)) {
            return JitenSpanHighlightResult.EMPTY
        }

        if (resolved != null) {
            for ((identity, ranges) in rangesByIdentity) {
                val snapshot = resolved[identity]?.snapshot ?: continue
                if (!snapshot.authoritative) continue
                val color = jitenBoxHighlightColor(snapshot.states, snapshot.tracked) ?: continue
                for (range in ranges) colors[range] = color
            }
        }
        return JitenSpanHighlightResult(colors, rangesByIdentity) {
            isEligible(sourceLangId) && repo.isAccountCurrent(session)
        }
    }

    private suspend fun lookupEntry(
        sourceLangId: SourceLangId,
        lookupForm: String,
        reading: String?,
    ): DictionaryEntry? {
        return try {
            SourceLanguageEngines.get(appContext, sourceLangId)
                .lookup(lookupForm, reading)
                ?.entries?.firstOrNull()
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

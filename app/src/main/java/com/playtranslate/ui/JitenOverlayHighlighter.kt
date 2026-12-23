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

/** JitenReader's default palette: purple new, amber learning, red due, and
 *  a dimmed neutral for blacklisted/suspended words. Everything else
 *  (mature, mastered, redundant, tracked, unknown) has no style. */
internal const val JITEN_COLOR_NEW: Int = 0xFFA566EF.toInt()
internal const val JITEN_COLOR_LEARNING: Int = 0xFFD08700.toInt()
internal const val JITEN_COLOR_DUE: Int = 0xFFFF4500.toInt()
internal const val JITEN_COLOR_MUTED: Int = 0x80808080.toInt()

/** The highlight color for a word's Jiten [kinds], or null when it has no
 *  style. Combined states follow the same priority JitenReader gives them:
 *  dimmed blacklisted/suspended, then due, then new, then learning. */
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

/** Which surface's highlight toggle and marker the highlighter serves: the
 *  game-screen Definitions overlay, or the in-app source text. */
internal enum class JitenHighlightSurface {
    OVERLAY,
    SOURCE,
}

/** Outcome of validating a per-word highlight update: allowed to paint,
 *  confirmed ineligible display (clear), stale producing account session,
 *  or unknown because preferences/account state could not be read. Stale and
 *  unknown rejections are no-ops and never clear another update's colors. */
internal enum class JitenUpdateCheck {
    ALLOWED,
    INELIGIBLE,
    STALE_SESSION,
    UNKNOWN,
}

/**
 * One highlight load's colors, plus whether the Jiten palette is active
 * (eligible and current) or the surface should fall back to plain accent
 * markers, each box slot's Jiten identity for identity-bound per-word
 * updates, and a check that the account session and eligibility they were
 * resolved under are still current at publication. [isCurrent] is false for
 * [EMPTY] and catches non-cancellation failures. A result built with colors
 * defaults to an active palette; an authoritative all-neutral result passes
 * `paletteActive = true` with no colors.
 */
internal class JitenHighlightResult(
    val colors: Map<Pair<Int, Int>, Int>,
    val paletteActive: Boolean = colors.isNotEmpty(),
    /** The identity each classified box slot resolved under, keyed by
     *  `(lineIndex, tokenIndex)`, so an immediate review/add update recolors
     *  only the exact identity's slots. */
    val identitiesBySlot: Map<Pair<Int, Int>, JitenWordIdentity> = emptyMap(),
    private val current: suspend () -> Boolean = { false },
) {
    suspend fun isCurrent(): Boolean = try {
        current()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    companion object {
        val EMPTY = JitenHighlightResult(emptyMap(), paletteActive = false)
    }
}

/**
 * One source-text highlight load's colors, keyed by char range in the
 * displayed source text, plus the same publication-time eligibility/account
 * check as [JitenHighlightResult].
 */
internal class JitenSpanHighlightResult(
    val colors: Map<IntRange, Int>,
    /** The Jiten identity each claimed span range was resolved under, for
     *  matching a reviewed/added identity to only the spans it colors. */
    val rangesByIdentity: Map<JitenWordIdentity, List<IntRange>> = emptyMap(),
    private val current: suspend () -> Boolean = { false },
) {
    suspend fun isCurrent(): Boolean = try {
        current()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    companion object {
        val EMPTY = JitenSpanHighlightResult(emptyMap())
    }
}

/**
 * Resolves the Jiten status of the words boxed in a Definitions capture and
 * returns the outline color (keyed by `(lineIndex, tokenIndex)`) for the
 * states JitenReader paints. The local dictionary gives each token its
 * identity (the same identity the word detail and drag lens use), and the
 * repository resolves and reads the states in batches. Non-JA captures, an
 * unconfigured key, the surface highlight toggle being off,
 * non-authoritative/failed state reads, and every failure degrade to no
 * highlights; cancellation still propagates.
 */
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

    /** Eligibility plus the producing operation's account [session] still
     *  current: whether a per-word highlight update may paint. Never
     *  validates against a different session just because it is current. */
    suspend fun isCurrent(sourceLangId: SourceLangId, session: JitenSession): Boolean =
        updateCheck(sourceLangId, session) == JitenUpdateCheck.ALLOWED

    /** Eligibility and producing-session status for a per-word update: a
     *  stale session or an unreadable preference/account check is distinct
     *  from a confirmed inactive Jiten display so rejecting it cannot clear
     *  another account's valid colors. */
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

    /** Emits when highlights may need clearing: a Jiten account change and
     *  the given surface's highlight toggle/API key preference changing. The
     *  initial flow states are dropped as a seed, not a change. */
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

    suspend fun highlights(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): JitenHighlightResult {
        return try {
            if (!isEligible(sourceLangId)) return JitenHighlightResult.EMPTY
            withContext(Dispatchers.IO) { load(sourceLangId, lines, tokens) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jiten highlights unavailable: ${e.javaClass.simpleName}")
            JitenHighlightResult.EMPTY
        }
    }

    private suspend fun load(
        sourceLangId: SourceLangId,
        lines: List<OcrManager.OcrLine>,
        tokens: List<List<TokenSpan>>,
    ): JitenHighlightResult {
        val entryCache = HashMap<Pair<String, String?>, DictionaryEntry?>()
        val identityCache = HashMap<Triple<String, String, String?>, JitenWordIdentity?>()
        val slotsByIdentity = LinkedHashMap<JitenWordIdentity, MutableList<Pair<Int, Int>>>()

        for (lineIndex in lines.indices) {
            val lineTokens = tokens.getOrNull(lineIndex) ?: continue
            for (tokenIndex in lineTokens.indices) {
                val token = lineTokens[tokenIndex]
                val reading = token.reading?.ifBlank { null }
                val lookupKey = token.lookupForm to reading
                val entry = if (entryCache.containsKey(lookupKey)) {
                    entryCache[lookupKey]
                } else {
                    val found = lookupEntry(sourceLangId, token.lookupForm, reading)
                    entryCache[lookupKey] = found
                    found
                }
                val identityKey = Triple(token.surface, token.lookupForm, reading)
                val identity = if (identityCache.containsKey(identityKey)) {
                    identityCache[identityKey]
                } else {
                    val computed = entry?.let { e ->
                        val display = e.headwordDisplay(
                            e.selectHeadword(token.surface, token.lookupForm, reading),
                            token.surface,
                        )
                        jitenDisplayedWordIdentity(e, display, token.lookupForm, reading, token.surface)
                    }
                    identityCache[identityKey] = computed
                    computed
                } ?: continue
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
        // No authoritative state was read (resolver/state failure or stale
        // cache): Jiten styling is unavailable, so the overlay falls back to
        // plain accent markers for every word.
        if (!authoritative) return JitenHighlightResult.EMPTY
        return JitenHighlightResult(
            colors = colors,
            paletteActive = true,
            identitiesBySlot = identitiesBySlot,
        ) {
            isEligible(sourceLangId) && repo.isAccountCurrent(session)
        }
    }

    /**
     * The same JitenReader palette for the in-app source text's tap spans:
     * resolves each span's lookup identity through the local dictionary from
     * the tap span's lookup form and resolved span reading (the same identity
     * [SourceWordLookup.resolveAt] gives the lens row), batches the repository
     * reads, and returns colors keyed by the span's char range in the
     * displayed text. Only styled states get a color; neutral/unstyled spans
     * paint nothing. An eligible, session-current classification returns
     * [JitenSpanHighlightResult.rangesByIdentity] (and isCurrent true) even
     * when colors are empty, including non-authoritative snapshots or a
     * failed/empty resolve, so the caller keeps newer per-word overrides
     * merged over it. Stale sessions and ineligible surfaces stay empty.
     * Every guard and failure matches [highlights]; cancellation propagates.
     */
    suspend fun highlightsForSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): JitenSpanHighlightResult {
        return try {
            if (!isEligible(sourceLangId)) return JitenSpanHighlightResult.EMPTY
            withContext(Dispatchers.IO) { loadSpans(sourceLangId, spans) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jiten source highlights unavailable: ${e.javaClass.simpleName}")
            JitenSpanHighlightResult.EMPTY
        }
    }

    /** The identity -> ranges classification for [spans], computed from the
     *  local dictionary without touching Jiten: lets an immediate per-word
     *  review/add update land while a batch color load is still in flight. */
    suspend fun rangesByIdentityForSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): Map<JitenWordIdentity, List<IntRange>> {
        if (spans.isEmpty()) return emptyMap()
        return try {
            withContext(Dispatchers.IO) { classifySpans(sourceLangId, spans).rangesByIdentity }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Jiten span identities unavailable: ${e.javaClass.simpleName}")
            emptyMap()
        }
    }

    private class ClassifiedSpans(
        val claimedRanges: List<IntRange>,
        val rangesByIdentity: Map<JitenWordIdentity, List<IntRange>>,
    )

    private suspend fun classifySpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): ClassifiedSpans {
        val entryCache = HashMap<Pair<String, String?>, DictionaryEntry?>()
        val identityCache = HashMap<Triple<String, String, String?>, JitenWordIdentity?>()
        val rangesByIdentity = LinkedHashMap<JitenWordIdentity, MutableList<IntRange>>()
        val claimedRanges = LinkedHashSet<IntRange>()

        for (span in spans) {
            if (span.range.isEmpty() || span.range in claimedRanges) continue
            claimedRanges.add(span.range)
            val reading = span.reading.ifEmpty { null }
            val surface = span.token.surface
            val lookupForm = span.lookupForm
            val lookupKey = lookupForm to reading
            val entry = if (entryCache.containsKey(lookupKey)) {
                entryCache[lookupKey]
            } else {
                val found = lookupEntry(sourceLangId, lookupForm, reading)
                entryCache[lookupKey] = found
                found
            }
            val identityKey = Triple(surface, lookupForm, reading)
            val identity = if (identityCache.containsKey(identityKey)) {
                identityCache[identityKey]
            } else {
                val computed = entry?.let { e ->
                    val display = e.headwordDisplay(
                        e.selectHeadword(lookupForm, lookupForm, reading),
                        lookupForm,
                    )
                    jitenDisplayedWordIdentity(e, display, lookupForm, reading, surface)
                }
                identityCache[identityKey] = computed
                computed
            } ?: continue
            rangesByIdentity.getOrPut(identity) { mutableListOf() }.add(span.range)
        }
        return ClassifiedSpans(
            claimedRanges.toList(),
            rangesByIdentity.mapValues { it.value.toList() },
        )
    }

    private suspend fun loadSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
    ): JitenSpanHighlightResult {
        if (spans.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val classified = classifySpans(sourceLangId, spans)
        if (classified.claimedRanges.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val rangesByIdentity = classified.rangesByIdentity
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

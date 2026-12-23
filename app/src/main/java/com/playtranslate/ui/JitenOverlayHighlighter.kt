package com.playtranslate.ui

import android.content.Context
import android.util.Log
import com.playtranslate.OcrManager
import com.playtranslate.Prefs
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.jitenStatusKinds
import com.playtranslate.jiten.jitenWordIdentity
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
 * One highlight load's colors, plus a check that the account session and
 * eligibility they were resolved under are still current at publication.
 * [isCurrent] is false for [EMPTY] and catches non-cancellation failures.
 */
internal class JitenHighlightResult(
    val colors: Map<Pair<Int, Int>, Int>,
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
        val EMPTY = JitenHighlightResult(emptyMap())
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
 * unconfigured key, the display toggle, non-authoritative/failed state
 * reads, and every failure degrade to no highlights; cancellation still
 * propagates.
 */
internal class JitenOverlayHighlighter(
    context: Context,
    private val prefs: Prefs = Prefs(context),
    private val repository: JitenRepository? = null,
) {
    private val appContext: Context = context.applicationContext ?: context

    private enum class Eligibility { ELIGIBLE, INELIGIBLE, UNKNOWN }

    private suspend fun eligibility(sourceLangId: SourceLangId): Eligibility {
        if (sourceLangId != SourceLangId.JA) return Eligibility.INELIGIBLE
        return try {
            if (prefs.jitenApiKey.isNotBlank() && prefs.jitenShowStatus) {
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

    /** JA, a configured key and the status display toggle are all on. */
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
     *  the status display/API key preference changing. The initial flow
     *  states are dropped as a seed, not a change. */
    fun changes(sourceLangId: SourceLangId): Flow<Unit> {
        if (sourceLangId != SourceLangId.JA) return emptyFlow()
        return merge(
            prefs.observe(Prefs.KEY_JITEN_SHOW_STATUS, Prefs.KEY_JITEN_API_KEY).drop(1),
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
                        jitenWordIdentity(e, display, token.lookupForm, reading, token.surface)
                    }
                    identityCache[identityKey] = computed
                    computed
                } ?: continue
                slotsByIdentity.getOrPut(identity) { mutableListOf() }
                    .add(lineIndex to tokenIndex)
            }
        }
        if (slotsByIdentity.isEmpty()) return JitenHighlightResult.EMPTY

        val repo = repository ?: JitenRepository.get(appContext)
        val session = repo.session() ?: return JitenHighlightResult.EMPTY
        if (!isEligible(sourceLangId)) return JitenHighlightResult.EMPTY
        val resolved = repo.resolveStatuses(session, slotsByIdentity.keys.toList())
            .getOrNull() ?: return JitenHighlightResult.EMPTY
        if (!isEligible(sourceLangId) || !repo.isAccountCurrent(session)) {
            return JitenHighlightResult.EMPTY
        }

        val colors = LinkedHashMap<Pair<Int, Int>, Int>()
        for ((identity, slots) in slotsByIdentity) {
            val snapshot = resolved[identity]?.snapshot ?: continue
            // A state read that failed (or was superseded) leaves a
            // non-authoritative cached snapshot; keep the default outline
            // rather than paint a possibly stale cached color.
            if (!snapshot.authoritative) continue
            val color = jitenBoxHighlightColor(snapshot.states, snapshot.tracked) ?: continue
            for (slot in slots) colors[slot] = color
        }
        if (colors.isEmpty()) return JitenHighlightResult.EMPTY
        return JitenHighlightResult(colors) {
            isEligible(sourceLangId) && repo.isAccountCurrent(session)
        }
    }

    /**
     * The same JitenReader palette for the in-app source text's tap spans:
     * resolves each span's lookup identity through the local dictionary with
     * the SAME token inputs the definitions boxes use (the token's surface,
     * lookup form and tokenizer reading hint — never the resolved span
     * reading), batches the repository reads, and returns colors keyed by the
     * span's char range in the displayed text. When [defaultColor] is given
     * (the theme's accent, matching the boxes' default outline) every
     * tappable span starts at it: authoritative state colors override it, and
     * neutral states, missing identities and failed state reads keep it
     * while eligibility holds. With no [defaultColor], neutral states are
     * omitted as before. Every guard and failure matches [highlights];
     * cancellation propagates.
     */
    suspend fun highlightsForSpans(
        sourceLangId: SourceLangId,
        spans: List<SourceWordLookup.TapSpan>,
        defaultColor: Int? = null,
    ): JitenSpanHighlightResult {
        return try {
            if (!isEligible(sourceLangId)) return JitenSpanHighlightResult.EMPTY
            withContext(Dispatchers.IO) { loadSpans(sourceLangId, spans, defaultColor) }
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
            val reading = span.token.reading?.ifBlank { null }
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
                        e.selectHeadword(surface, lookupForm, reading),
                        surface,
                    )
                    jitenWordIdentity(e, display, lookupForm, reading, surface)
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
        defaultColor: Int?,
    ): JitenSpanHighlightResult {
        if (spans.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val classified = classifySpans(sourceLangId, spans)
        if (classified.claimedRanges.isEmpty()) return JitenSpanHighlightResult.EMPTY
        val rangesByIdentity = classified.rangesByIdentity
        val colors = LinkedHashMap<IntRange, Int>()
        if (defaultColor != null) {
            for (range in classified.claimedRanges) colors[range] = defaultColor
        }

        val repo = repository ?: JitenRepository.get(appContext)
        if (rangesByIdentity.isEmpty()) {
            if (colors.isEmpty()) return JitenSpanHighlightResult.EMPTY
            if (!isEligible(sourceLangId)) return JitenSpanHighlightResult.EMPTY
            val session = try {
                repo.session()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            val generation = repo.currentAccountGeneration()
            return JitenSpanHighlightResult(colors, rangesByIdentity) {
                isEligible(sourceLangId) &&
                    if (session != null) repo.isAccountCurrent(session)
                    else repo.currentAccountGeneration() == generation
            }
        }

        val session = repo.session()
        if (session == null) {
            if (colors.isEmpty()) return JitenSpanHighlightResult.EMPTY
            if (!isEligible(sourceLangId)) return JitenSpanHighlightResult.EMPTY
            val generation = repo.currentAccountGeneration()
            return JitenSpanHighlightResult(colors, rangesByIdentity) {
                isEligible(sourceLangId) && repo.currentAccountGeneration() == generation
            }
        }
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
        if (colors.isEmpty()) return JitenSpanHighlightResult.EMPTY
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

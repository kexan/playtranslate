package com.playtranslate.ui

import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenResolvedStatus
import com.playtranslate.jiten.JitenReviewRating
import com.playtranslate.jiten.JitenSaveOutcome
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenStatusKind
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.inJiten
import com.playtranslate.jiten.jitenStatusKinds
import com.playtranslate.jiten.saveWordToJiten
import com.playtranslate.language.SourceLangId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The compact lens's Jiten controls, shared by the drag/top lookup lens
 * ([DragLookupController]) and the source-text tap lens ([SourceTextLens]):
 * per-identity status cache + retry, review grades (four, or Again / Good
 * when the two-point pref is on), Add eligibility (only an authoritative
 * absence with a selected study deck), account/deck bindings, double-tap
 * guards, toasts, post-action refresh and the source/overlay box state
 * callback. Both surfaces only supply the section identity and the sentence
 * captured at tap time, and rebind their lens body when this controller says
 * the rendered controls changed.
 */
internal class JitenLensController(
    private val context: Context,
    private val scope: CoroutineScope,
    jitenRepositoryOverride: JitenRepository? = null,
    private val prefsOverride: Prefs? = null,
    /** Per-identity status cache; exposed so the drag controller's existing
     *  test reflection can still read the same map. */
    private val jitenStatuses: HashMap<JitenWordIdentity, JitenResolvedStatus?> = HashMap(),
) {
    private val jitenRepo: JitenRepository by lazy {
        jitenRepositoryOverride ?: JitenRepository.get(context.applicationContext)
    }

    /** Failed or non-authoritative reads stay marked so the next lookup/open
     *  retries instead of treating them as loaded. */
    private val jitenFailedStatuses = HashSet<JitenWordIdentity>()
    private val jitenLoadJobs = HashMap<JitenWordIdentity, Job>()
    private val jitenIdentityVersions = HashMap<JitenWordIdentity, Long>()
    private var jitenVersionSeq = 0L
    private var jitenEpoch = 0L
    private var jitenObservedAccount: Long? = null
    private var jitenObservedDeck: Long? = null
    private val jitenBusy = HashSet<JitenWordIdentity>()
    /** The Jiten controls last sent to the lens, by identity, so a status or
     *  deck refresh that changes none of them doesn't rebind the rows. */
    private var publishedJitenControls: Map<JitenWordIdentity, JitenControls?> = emptyMap()

    /** Identities of the sections the owner currently renders, read by
     *  [republishIfJitenChanged]. */
    var currentIdentities: (() -> List<JitenWordIdentity>)? = null
    /** Invoked when a status/deck/account refresh changes any currently
     *  rendered section's controls; the owner rebinds its lens body in place
     *  with [LensScroll.Keep]. */
    var onJitenControlsChanged: (() -> Unit)? = null
    /** Fired after a review or add refreshes a word's status, with the word's
     *  surface, the states that decide its box outline, and the account
     *  session that produced the accepted operation. */
    var onJitenStateChanged:
        ((surface: String, kinds: List<JitenStatusKind>, session: JitenSession) -> Unit)? = null
    /** The same event carrying the full Jiten identity, so a source-text
     *  highlighter can update only the spans of that exact entry (an
     *  alternative or same-surface homograph must not recolor another). */
    var onJitenIdentityStateChanged:
        ((identity: JitenWordIdentity, kinds: List<JitenStatusKind>, session: JitenSession) -> Unit)? = null

    private var accountObserverJob: Job? = null
    private var deckObserverJob: Job? = null
    private var released = false

    init {
        observeJitenChanges()
    }

    /** Stop the account/deck observers and pending status reads when the
     *  presenter or lens owning this controller is released. Idempotent. */
    fun release() {
        if (released) return
        released = true
        accountObserverJob?.cancel()
        deckObserverJob?.cancel()
        accountObserverJob = null
        deckObserverJob = null
        jitenLoadJobs.values.toList().forEach { it.cancel() }
        jitenLoadJobs.clear()
        jitenStatuses.clear()
        jitenFailedStatuses.clear()
        jitenIdentityVersions.clear()
        publishedJitenControls = emptyMap()
        currentIdentities = null
        onJitenControlsChanged = null
        onJitenStateChanged = null
        onJitenIdentityStateChanged = null
    }

    private data class JitenPrefState(
        val configured: Boolean,
        val deckSelected: Boolean,
        val useTwoGrades: Boolean,
    )

    private fun jitenPrefState(): JitenPrefState? = try {
        val prefs = prefsOverride ?: Prefs(context)
        JitenPrefState(
            configured = prefs.sourceLangId == SourceLangId.JA && prefs.jitenApiKey.isNotBlank(),
            deckSelected = prefs.jitenDeckId >= 0 && prefs.jitenDeckIsActive,
            useTwoGrades = prefs.jitenUseTwoGrades,
        )
    } catch (t: Throwable) {
        Log.w(TAG, "Jiten prefs unavailable: ${t.javaClass.simpleName}")
        null
    }

    private fun observeJitenChanges() {
        if (released) return
        accountObserverJob = scope.launch {
            try {
                jitenRepo.accountChanges.collect { generation ->
                    val previous = jitenObservedAccount
                    jitenObservedAccount = generation
                    if (previous != null && previous != generation) onJitenAccountChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Jiten account observer stopped: ${t.javaClass.simpleName}")
            }
        }
        deckObserverJob = scope.launch {
            try {
                jitenRepo.deckChanges.collect { revision ->
                    val previous = jitenObservedDeck
                    jitenObservedDeck = revision
                    if (previous != null && previous != revision) republishIfJitenChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Jiten deck observer stopped: ${t.javaClass.simpleName}")
            }
        }
    }

    private fun onJitenAccountChanged() {
        jitenEpoch++
        jitenStatuses.clear()
        jitenFailedStatuses.clear()
        jitenIdentityVersions.clear()
        jitenLoadJobs.values.toList().forEach { it.cancel() }
        jitenLoadJobs.clear()
        republishIfJitenChanged()
    }

    /** Cache [status] for controls; a failed or non-authoritative read stays
     *  marked for retry on the next lookup/open. */
    private fun rememberJitenStatus(identity: JitenWordIdentity, status: JitenResolvedStatus?) {
        jitenStatuses[identity] = status
        if (status == null || !status.snapshot.authoritative) {
            jitenFailedStatuses.add(identity)
        } else {
            jitenFailedStatuses.remove(identity)
        }
    }

    /** Forget failed reads when a lookup/open starts so each is retried. */
    fun retryFailedStatuses() {
        if (jitenFailedStatuses.isEmpty()) return
        jitenFailedStatuses.forEach { jitenStatuses.remove(it) }
        jitenFailedStatuses.clear()
    }

    /** Whether a rendered Jiten action's account/deck binding still names the
     *  live repository state. */
    fun isBindingCurrent(binding: JitenActionBinding): Boolean {
        val prefs = jitenPrefState() ?: return false
        if (!prefs.configured) return false
        if (binding.accountGeneration != jitenRepo.currentAccountGeneration()) return false
        val deck = binding.deckRevision
        if (deck != null) {
            if (!prefs.deckSelected) return false
            if (deck != jitenRepo.currentDeckRevision()) return false
        }
        return true
    }

    /** Republish the lens only when its rendered Jiten controls changed, so a
     *  no-op status or deck refresh leaves scroll and speech alone. */
    private fun republishIfJitenChanged() {
        val identities = currentIdentities?.invoke() ?: return
        val changed = identities.any { identity ->
            val controls = controlsFor(identity)
            val old = publishedJitenControls[identity]
            !publishedJitenControls.containsKey(identity) || old != controls
        }
        if (changed) onJitenControlsChanged?.invoke()
    }

    /** Remember the controls just bound to the lens's rows. */
    fun rememberPublishedControls(controls: Map<JitenWordIdentity, JitenControls?>) {
        publishedJitenControls = controls
    }

    /** Clear the published body and retry failed status reads: a new lookup,
     *  a new drag or the lens's dismissal. */
    fun clearPublishedControls() {
        publishedJitenControls = emptyMap()
        retryFailedStatuses()
    }

    private fun bumpJitenIdentity(identity: JitenWordIdentity) {
        jitenIdentityVersions[identity] = ++jitenVersionSeq
    }

    private fun jitenVersionOf(identity: JitenWordIdentity): Long =
        jitenIdentityVersions[identity] ?: 0L

    private fun jitenInJiten(status: JitenResolvedStatus): Boolean =
        status.snapshot.inJiten()

    /** True only when an authoritative status read proves the word is not
     *  in Jiten; a non-authoritative fallback or absent states is unknown and
     *  must keep Add hidden. */
    private fun jitenAuthoritativelyAbsent(status: JitenResolvedStatus): Boolean {
        val snapshot = status.snapshot
        return snapshot.authoritative && snapshot.states != null && !jitenInJiten(status)
    }

    /**
     * The row's Jiten controls now: review buttons whenever Jiten is
     * configured for a Japanese lookup with an identity (four grades, or
     * Again / Good in two-button mode), and Add only once a status read shows
     * the word is not in Jiten and a study deck is selected. Schedules one
     * status read per identity.
     */
    fun controlsFor(identity: JitenWordIdentity?): JitenControls? {
        if (identity == null) return null
        val prefs = jitenPrefState() ?: return null
        if (!prefs.configured) return null
        if (!jitenStatuses.containsKey(identity)) scheduleJitenStatusLoad(identity)
        val status = jitenStatuses[identity]
        val addable = jitenStatuses.containsKey(identity) &&
            status != null &&
            jitenAuthoritativelyAbsent(status) &&
            prefs.deckSelected
        return JitenControls(
            addable = addable,
            reviewable = true,
            accountGeneration = jitenRepo.currentAccountGeneration(),
            deckRevision = if (addable) jitenRepo.currentDeckRevision() else null,
            twoGrades = prefs.useTwoGrades,
        )
    }

    private fun scheduleJitenStatusLoad(identity: JitenWordIdentity) {
        if (jitenLoadJobs[identity]?.isActive == true) return
        val epoch = jitenEpoch
        val version = jitenVersionOf(identity)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var session: JitenSession? = null
            try {
                val s = jitenSession() ?: return@launch
                session = s
                if (!isJitenAccountCurrent(s)) return@launch
                val result = withContext(Dispatchers.IO) {
                    jitenRepo.resolveStatus(s, identity)
                }
                if (jitenEpoch != epoch || !isJitenAccountCurrent(s)) return@launch
                if (jitenVersionOf(identity) != version) return@launch
                rememberJitenStatus(identity, result.getOrNull())
                republishIfJitenChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Jiten status load failed: ${t.javaClass.simpleName}")
                val s = session
                if (s != null && jitenEpoch == epoch && jitenVersionOf(identity) == version) {
                    if (isJitenAccountCurrent(s)) {
                        rememberJitenStatus(identity, null)
                        republishIfJitenChanged()
                    }
                }
            } finally {
                val me = coroutineContext[Job]
                if (me != null && jitenLoadJobs[identity] === me) jitenLoadJobs.remove(identity)
            }
        }
        jitenLoadJobs[identity] = job
        job.start()
    }

    private suspend fun jitenSession(): JitenSession? = try {
        jitenRepo.session()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "Jiten session unavailable: ${t.javaClass.simpleName}")
        null
    }

    private suspend fun isJitenAccountCurrent(session: JitenSession): Boolean = try {
        jitenRepo.isAccountCurrent(session)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        false
    }

    /** Resolve (or re-resolve) [identity]'s key/status for an action: cached
     *  successes answer at once; an unloaded or failed cache entry resolves
     *  on demand. Cancels an older background status read for the identity. */
    private suspend fun ensureJitenStatus(
        session: JitenSession,
        identity: JitenWordIdentity,
        epoch: Long,
    ): JitenResolvedStatus? {
        if (identity !in jitenFailedStatuses) jitenStatuses[identity]?.let { return it }
        jitenLoadJobs.remove(identity)?.cancel()
        bumpJitenIdentity(identity)
        val version = jitenVersionOf(identity)
        val result = try {
            withContext(Dispatchers.IO) { jitenRepo.resolveStatus(session, identity) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Jiten status lookup failed: ${t.javaClass.simpleName}")
            return null
        }
        if (jitenEpoch != epoch || !isJitenAccountCurrent(session)) return null
        val status = result.getOrNull()
        if (jitenVersionOf(identity) == version) rememberJitenStatus(identity, status)
        return status
    }

    /** Force a live status lookup for an Add tap, ignoring any cached
     *  snapshot: only a fresh authoritative answer can authorize a write. */
    private suspend fun fetchFreshJitenStatus(
        session: JitenSession,
        identity: JitenWordIdentity,
        epoch: Long,
    ): JitenResolvedStatus? {
        jitenLoadJobs.remove(identity)?.cancel()
        bumpJitenIdentity(identity)
        val version = jitenVersionOf(identity)
        val result = try {
            withContext(Dispatchers.IO) { jitenRepo.resolveStatus(session, identity) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Jiten fresh status lookup failed: ${t.javaClass.simpleName}")
            null
        }
        if (jitenEpoch != epoch || !isJitenAccountCurrent(session)) return null
        val status = result?.getOrNull()
        if (jitenVersionOf(identity) == version) rememberJitenStatus(identity, status)
        return status
    }

    private fun updateJitenStatus(
        identity: JitenWordIdentity,
        status: JitenResolvedStatus?,
        session: JitenSession,
    ) {
        jitenLoadJobs.remove(identity)?.cancel()
        bumpJitenIdentity(identity)
        rememberJitenStatus(identity, status)
        val snapshot = status?.snapshot
        if (snapshot != null) {
            emitJitenStateChanged(
                identity,
                jitenStatusKinds(snapshot.states, snapshot.tracked),
                session,
            )
        }
        republishIfJitenChanged()
    }

    private fun emitJitenStateChanged(
        identity: JitenWordIdentity,
        kinds: List<JitenStatusKind>,
        session: JitenSession,
    ) {
        onJitenStateChanged?.invoke(identity.surface, kinds, session)
        onJitenIdentityStateChanged?.invoke(identity, kinds, session)
    }

    private fun showJitenToast(@StringRes res: Int) {
        try {
            Toast.makeText(context.applicationContext ?: context, res, Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Log.w(TAG, "Jiten toast failed: ${t.javaClass.simpleName}")
        }
    }

    /**
     * Save [identity] to Jiten for the account/deck [binding]. [sentence] must
     * be captured synchronously at tap time by the owner so a later lookup or
     * text change cannot alter what this save carries.
     */
    fun requestAdd(identity: JitenWordIdentity?, binding: JitenActionBinding, sentence: String?) {
        if (identity == null) return
        val deckRevision = binding.deckRevision ?: return
        val accountGeneration = binding.accountGeneration
        if (!jitenBusy.add(identity)) return
        val epoch = jitenEpoch
        scope.launch {
            try {
                val prefs = jitenPrefState()
                if (prefs == null || !prefs.configured || !prefs.deckSelected) {
                    showJitenToast(R.string.jiten_save_failed)
                    return@launch
                }
                val session = jitenSession()
                if (session == null ||
                    session.generation != accountGeneration ||
                    session.deckRevision != deckRevision ||
                    jitenRepo.currentAccountGeneration() != accountGeneration ||
                    jitenRepo.currentDeckRevision() != deckRevision
                ) {
                    showJitenToast(R.string.jiten_save_failed)
                    return@launch
                }
                val status = fetchFreshJitenStatus(session, identity, epoch)
                republishIfJitenChanged()
                val currentPrefs = jitenPrefState()
                val bindingCurrent = jitenEpoch == epoch &&
                    jitenRepo.currentAccountGeneration() == accountGeneration &&
                    jitenRepo.currentDeckRevision() == deckRevision &&
                    isJitenAccountCurrent(session)
                if (!bindingCurrent ||
                    status == null ||
                    !jitenAuthoritativelyAbsent(status) ||
                    currentPrefs == null ||
                    !currentPrefs.configured ||
                    !currentPrefs.deckSelected
                ) {
                    showJitenToast(R.string.jiten_save_failed)
                    return@launch
                }
                val outcome = try {
                    saveWordToJiten(jitenRepo, session, identity, sentence)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Jiten save failed: ${t.javaClass.simpleName}")
                    JitenSaveOutcome.Failed
                }
                // Only the account invalidates a completed save; a deck switch
                // after acceptance must not turn a successful Add into a failure.
                if (jitenEpoch != epoch ||
                    jitenRepo.currentAccountGeneration() != accountGeneration ||
                    !isJitenAccountCurrent(session)
                ) {
                    showJitenToast(R.string.jiten_save_failed)
                    return@launch
                }
                if (outcome is JitenSaveOutcome.AlreadyInDeck) {
                    // No repeat write was sent; remember the word as in Jiten
                    // for this session and hide Add without a saved toast.
                    val present = status.snapshot.copy(
                        decks = (status.snapshot.decks + session.deckId).distinct(),
                        authoritative = true,
                    )
                    updateJitenStatus(
                        identity,
                        JitenResolvedStatus(status.key, present),
                        session,
                    )
                    return@launch
                }
                if (outcome is JitenSaveOutcome.PreflightFailed) {
                    showJitenToast(R.string.jiten_save_failed)
                    republishIfJitenChanged()
                    return@launch
                }
                showJitenToast(jitenSaveOutcomeRes(outcome))
                if (outcome is JitenSaveOutcome.Added) {
                    jitenLoadJobs.remove(identity)?.cancel()
                    bumpJitenIdentity(identity)
                    val version = jitenVersionOf(identity)
                    val refreshed = try {
                        withContext(Dispatchers.IO) { jitenRepo.resolveStatus(session, identity) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w(TAG, "Jiten status refresh failed: ${t.javaClass.simpleName}")
                        null
                    }
                    // Refresh membership/highlight for the same account even if
                    // the deck changed after the Add was accepted.
                    if (jitenEpoch != epoch ||
                        jitenRepo.currentAccountGeneration() != accountGeneration ||
                        !isJitenAccountCurrent(session)
                    ) {
                        return@launch
                    }
                    if (jitenVersionOf(identity) != version) return@launch
                    val updated = refreshed?.getOrNull()
                    rememberJitenStatus(identity, updated)
                    updated?.snapshot?.let { snapshot ->
                        emitJitenStateChanged(
                            identity,
                            jitenStatusKinds(snapshot.states, snapshot.tracked),
                            session,
                        )
                    }
                    republishIfJitenChanged()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Jiten add failed: ${t.javaClass.simpleName}")
                showJitenToast(R.string.jiten_save_failed)
            } finally {
                jitenBusy.remove(identity)
            }
        }
    }

    /** Submit a review for [identity] with [rating] under [binding]. */
    fun requestReview(
        identity: JitenWordIdentity?,
        rating: JitenReviewRating,
        binding: JitenActionBinding,
    ) {
        if (identity == null) return
        val accountGeneration = binding.accountGeneration
        if (!jitenBusy.add(identity)) return
        val epoch = jitenEpoch
        scope.launch {
            try {
                val session = jitenSession()
                if (session == null ||
                    session.generation != accountGeneration ||
                    jitenRepo.currentAccountGeneration() != accountGeneration
                ) {
                    showJitenToast(R.string.jiten_review_failed)
                    return@launch
                }
                val status = ensureJitenStatus(session, identity, epoch)
                val key = status?.key
                if (key == null ||
                    jitenEpoch != epoch ||
                    jitenRepo.currentAccountGeneration() != accountGeneration ||
                    !isJitenAccountCurrent(session)
                ) {
                    showJitenToast(R.string.jiten_review_failed)
                    return@launch
                }
                val result = try {
                    withContext(Dispatchers.IO) {
                        jitenRepo.reviewWord(session, key, rating)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Jiten review failed: ${t.javaClass.simpleName}")
                    null
                }
                if (jitenEpoch != epoch ||
                    jitenRepo.currentAccountGeneration() != accountGeneration ||
                    !isJitenAccountCurrent(session)
                ) {
                    showJitenToast(R.string.jiten_review_failed)
                    return@launch
                }
                if (result == null || result.isFailure) {
                    showJitenToast(R.string.jiten_review_failed)
                    return@launch
                }
                val reviewed = result.getOrNull()
                val updated: JitenResolvedStatus? = if (reviewed != null) {
                    JitenResolvedStatus(key, reviewed)
                } else {
                    val refresh = try {
                        withContext(Dispatchers.IO) {
                            jitenRepo.resolveStatus(session, identity)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        Log.w(TAG, "Jiten status refresh failed: ${t.javaClass.simpleName}")
                        null
                    }
                    if (jitenEpoch != epoch ||
                        jitenRepo.currentAccountGeneration() != accountGeneration ||
                        !isJitenAccountCurrent(session)
                    ) {
                        showJitenToast(R.string.jiten_review_failed)
                        return@launch
                    }
                    refresh?.getOrNull()
                }
                if (jitenEpoch != epoch ||
                    jitenRepo.currentAccountGeneration() != accountGeneration ||
                    !isJitenAccountCurrent(session)
                ) {
                    showJitenToast(R.string.jiten_review_failed)
                    return@launch
                }
                updateJitenStatus(identity, updated, session)
                showJitenToast(
                    when (rating) {
                        JitenReviewRating.AGAIN -> R.string.jiten_reviewed_again_toast
                        JitenReviewRating.HARD -> R.string.jiten_reviewed_hard_toast
                        JitenReviewRating.GOOD -> R.string.jiten_reviewed_good_toast
                        JitenReviewRating.EASY -> R.string.jiten_reviewed_easy_toast
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Jiten review failed: ${t.javaClass.simpleName}")
                showJitenToast(R.string.jiten_review_failed)
            } finally {
                jitenBusy.remove(identity)
            }
        }
    }

    private companion object {
        const val TAG = "JitenLens"
    }
}

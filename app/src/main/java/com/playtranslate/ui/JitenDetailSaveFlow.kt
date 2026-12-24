package com.playtranslate.ui

import com.playtranslate.R
import com.playtranslate.jiten.JitenRepository
import com.playtranslate.jiten.JitenSaveOutcome
import com.playtranslate.jiten.JitenSession
import com.playtranslate.jiten.JitenWordIdentity
import com.playtranslate.jiten.inJiten
import com.playtranslate.jiten.saveWordToJiten
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The word detail page's Jiten save lifecycle: the membership it renders,
 * the callback gate that keeps a pending write from being reopened by stale
 * reaches, the fresh pre-POST membership/handshake check, and the outcome ->
 * membership transitions. The binder owns only views, loading and toasts.
 */
internal class JitenDetailSaveFlow(
    private val scope: CoroutineScope,
    private val isAlive: () -> Boolean,
    private val onRender: () -> Unit,
    private val onToast: (Int) -> Unit,
) {
    var membership: JitenWordMembership = JitenWordMembership()
        private set

    var saving: Boolean = false
        private set

    /** Once an Add tap starts, stale attach membership callbacks must not
     *  restore an absent membership for a write that may have landed; only
     *  invalidating answers (unknown or in-Jiten) apply while gated. A
     *  definitive no-write outcome restores the gate and applies the latest
     *  callback observed while pending. */
    private var callbacksGated = false
    private var addPending = false
    private var bufferedMembership: JitenWordMembership? = null

    fun resetMembership() {
        membership = JitenWordMembership()
    }

    /** A membership reported by the header's Jiten attach/actions. */
    fun onMembershipChanged(value: JitenWordMembership) {
        if (!callbacksGated) {
            membership = value
            onRender()
            return
        }
        if (addPending) bufferedMembership = value
        val restoresEligibility = value.known && !value.inJiten
        if (!restoresEligibility) {
            membership = value
            onRender()
        }
    }

    /**
     * Save [identity] for [boundSession], the exact account/deck binding
     * rendered for an eligible pill. [priorMembership] is restored on a
     * preflight rejection before any write.
     */
    fun startSave(
        repo: JitenRepository,
        identity: JitenWordIdentity,
        boundSession: JitenSession,
        sentence: String?,
        priorMembership: JitenWordMembership,
    ) {
        callbacksGated = true
        addPending = true
        bufferedMembership = null
        saving = true
        onRender()
        scope.launch {
            try {
                val stillBound =
                    boundSession.generation == repo.currentAccountGeneration() &&
                        boundSession.deckRevision == repo.currentDeckRevision() &&
                        repo.isAccountCurrent(boundSession) &&
                        repo.isDeckCurrent(boundSession)
                if (!stillBound) {
                    withContext(Dispatchers.Main) {
                        if (isAlive()) {
                            // Rejected before any write: callbacks may apply
                            // again, including one observed while pending.
                            addPending = false
                            callbacksGated = false
                            val buffered = bufferedMembership
                            bufferedMembership = null
                            membership = buffered ?: JitenWordMembership()
                            onRender()
                        }
                    }
                    return@launch
                }
                // Membership may have changed since this page loaded (e.g. a
                // lens saved the same word): a fresh authoritative read gates
                // the write.
                val freshResult = try {
                    withContext(Dispatchers.IO) {
                        repo.resolveStatus(boundSession, identity)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                val stillBoundAfter =
                    boundSession.generation == repo.currentAccountGeneration() &&
                        boundSession.deckRevision == repo.currentDeckRevision() &&
                        repo.isAccountCurrent(boundSession) &&
                        repo.isDeckCurrent(boundSession)
                if (!stillBoundAfter) {
                    withContext(Dispatchers.Main) {
                        if (isAlive()) {
                            // No write was attempted: reopen callbacks, but do
                            // not replay a stale buffered answer over this
                            // fresh check.
                            addPending = false
                            callbacksGated = false
                            bufferedMembership = null
                            membership = JitenWordMembership()
                            onRender()
                        }
                    }
                    return@launch
                }
                val freshSnapshot = freshResult?.getOrNull()?.snapshot
                val freshAuthoritative = freshSnapshot != null &&
                    freshSnapshot.authoritative &&
                    freshSnapshot.states != null
                if (!freshAuthoritative) {
                    withContext(Dispatchers.Main) {
                        if (isAlive()) {
                            addPending = false
                            callbacksGated = false
                            bufferedMembership = null
                            membership = JitenWordMembership()
                            if (repo.isDeckCurrent(boundSession)) {
                                onToast(R.string.jiten_save_failed)
                            }
                            onRender()
                        }
                    }
                    return@launch
                }
                if (freshSnapshot.inJiten()) {
                    withContext(Dispatchers.Main) {
                        if (isAlive()) {
                            addPending = false
                            callbacksGated = false
                            bufferedMembership = null
                            membership = JitenWordMembership(
                                known = true,
                                inJiten = true,
                                session = boundSession,
                            )
                            onRender()
                        }
                    }
                    return@launch
                }
                val saved = saveWordToJiten(repo, boundSession, identity, sentence)
                withContext(Dispatchers.Main) {
                    if (isAlive()) {
                        if (repo.currentAccountGeneration() != boundSession.generation) {
                            addPending = false
                            bufferedMembership = null
                            membership = JitenWordMembership()
                        } else {
                            when (saved) {
                                is JitenSaveOutcome.Added -> {
                                    addPending = false
                                    bufferedMembership = null
                                    membership = JitenWordMembership(
                                        known = true,
                                        inJiten = true,
                                        session = boundSession,
                                    )
                                }
                                // The server already has this word in the
                                // destination deck (even if inactive): treat
                                // membership as present and hide the pill
                                // without a misleading saved toast.
                                is JitenSaveOutcome.AlreadyInDeck -> {
                                    addPending = false
                                    bufferedMembership = null
                                    membership = JitenWordMembership(
                                        known = true,
                                        inJiten = true,
                                        session = boundSession,
                                    )
                                }
                                // Ambiguous failure: the server may have
                                // applied the write even if the response was
                                // lost, so membership is unknown and the pill
                                // stays hidden until re-read.
                                is JitenSaveOutcome.Failed -> {
                                    addPending = false
                                    bufferedMembership = null
                                    membership = JitenWordMembership()
                                }
                                // Preflight failures happen before any POST:
                                // reopen callbacks, discard stale buffer, and
                                // restore the prior eligible membership.
                                is JitenSaveOutcome.PreflightFailed -> {
                                    addPending = false
                                    callbacksGated = false
                                    bufferedMembership = null
                                    membership = priorMembership
                                }
                                // Definitive rejection: no write landed, so
                                // re-allow attach callbacks and apply any
                                // authoritative callback observed while
                                // pending.
                                is JitenSaveOutcome.NoDeck,
                                is JitenSaveOutcome.DeckMissing,
                                is JitenSaveOutcome.WordNotResolved -> {
                                    addPending = false
                                    callbacksGated = false
                                    val buffered = bufferedMembership
                                    bufferedMembership = null
                                    if (buffered != null) {
                                        membership = buffered
                                    }
                                }
                            }
                        }
                        if (saved !is JitenSaveOutcome.AlreadyInDeck &&
                            repo.isDeckCurrent(boundSession)
                        ) {
                            onToast(jitenSaveOutcomeRes(saved))
                        }
                        onRender()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Optional Jiten action: a preference/storage error must not
                // take the word page down, but an interrupted/unexpected
                // failure is not proof the word is still absent from Jiten.
                withContext(NonCancellable + Dispatchers.Main) {
                    if (isAlive()) {
                        addPending = false
                        bufferedMembership = null
                        membership = JitenWordMembership()
                        onRender()
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    saving = false
                    onRender()
                }
            }
        }
    }
}

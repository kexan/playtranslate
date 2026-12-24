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

/** The word detail page's Jiten save lifecycle: membership, the callback gate
 *  against stale attach answers, the fresh pre-POST check and outcome
 *  transitions. The binder owns views, loading and toasts. */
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

    /** While a write may have landed, stale callbacks cannot restore absent
     *  membership; only unknown/in-Jiten apply. No-write outcomes reopen the
     *  gate and apply the latest buffered answer. */
    private var callbacksGated = false
    private var addPending = false
    private var bufferedMembership: JitenWordMembership? = null

    private suspend fun mainIfAlive(nonCancellable: Boolean = false, block: suspend () -> Unit) {
        val context = if (nonCancellable) NonCancellable + Dispatchers.Main else Dispatchers.Main
        withContext(context) {
            if (isAlive()) block()
        }
    }

    private fun inJitenMembership(session: JitenSession) = JitenWordMembership(
        known = true,
        inJiten = true,
        session = session,
    )

    private fun unknownMembership() {
        addPending = false
        bufferedMembership = null
        membership = JitenWordMembership()
    }

    private fun reopen(applyBuffered: Boolean = false): JitenWordMembership {
        // No-write rejection: re-allow callbacks; restore buffered answer if asked.
        addPending = false
        callbacksGated = false
        val buffered = if (applyBuffered) bufferedMembership else null
        bufferedMembership = null
        return buffered ?: JitenWordMembership()
    }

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

    /** Save [identity] for [boundSession], the rendered account/deck binding;
     *  [priorMembership] is restored on a preflight rejection. */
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
                if (!repo.isDeckCurrent(boundSession)) {
                    mainIfAlive {
                        membership = reopen(applyBuffered = true)
                        onRender()
                    }
                    return@launch
                }
                // Membership may have changed since load (e.g. the lens saved
                // this word): a fresh authoritative read gates the write.
                val freshResult = try {
                    withContext(Dispatchers.IO) {
                        repo.resolveStatus(boundSession, identity)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (!repo.isDeckCurrent(boundSession)) {
                    mainIfAlive {
                        // No write attempted: reopen, but discard stale buffer.
                        membership = reopen()
                        onRender()
                    }
                    return@launch
                }
                val freshSnapshot = freshResult?.getOrNull()?.snapshot
                val freshAuthoritative = freshSnapshot != null &&
                    freshSnapshot.authoritative &&
                    freshSnapshot.states != null
                if (!freshAuthoritative) {
                    mainIfAlive {
                        membership = reopen()
                        if (repo.isDeckCurrent(boundSession)) {
                            onToast(R.string.jiten_save_failed)
                        }
                        onRender()
                    }
                    return@launch
                }
                if (freshSnapshot.inJiten()) {
                    mainIfAlive {
                        reopen()
                        membership = inJitenMembership(boundSession)
                        onRender()
                    }
                    return@launch
                }
                val saved = saveWordToJiten(repo, boundSession, identity, sentence)
                mainIfAlive {
                    if (repo.currentAccountGeneration() != boundSession.generation) {
                        unknownMembership()
                    } else {
                        when (saved) {
                            // Added and AlreadyInDeck make the word present;
                            // AlreadyInDeck suppresses the saved toast.
                            is JitenSaveOutcome.Added,
                            is JitenSaveOutcome.AlreadyInDeck -> {
                                addPending = false
                                bufferedMembership = null
                                membership = inJitenMembership(boundSession)
                            }
                            // Ambiguous failure: server may have applied it.
                            is JitenSaveOutcome.Failed -> unknownMembership()
                            is JitenSaveOutcome.PreflightFailed -> {
                                addPending = false
                                callbacksGated = false
                                bufferedMembership = null
                                membership = priorMembership
                            }
                            // Definitive rejection: no write landed.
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
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Optional action: preference/storage errors must not take the
                // page down, but are not proof the word is absent.
                mainIfAlive(nonCancellable = true) {
                    unknownMembership()
                    onRender()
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

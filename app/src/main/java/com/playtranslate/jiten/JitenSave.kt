package com.playtranslate.jiten

import kotlinx.coroutines.CancellationException

sealed interface JitenSaveOutcome {
    data class Added(
        val sentenceStored: Boolean?,
        val sentenceSkipped: Boolean,
        val sentenceLimitReached: Boolean,
    ) : JitenSaveOutcome

    data object NoDeck : JitenSaveOutcome
    data object DeckMissing : JitenSaveOutcome
    data object WordNotResolved : JitenSaveOutcome
    /** The word already belongs to the destination deck (even an inactive
     *  one whose membership is omitted from lookup-vocabulary). No write. */
    data object AlreadyInDeck : JitenSaveOutcome
    /** Preflight failed before any word POST (deck/word-key fetch or stale
     *  binding); definitive no-write. */
    data object PreflightFailed : JitenSaveOutcome
    data object Failed : JitenSaveOutcome
}

suspend fun saveWordToJiten(
    repo: JitenRepository,
    session: JitenSession,
    identity: JitenWordIdentity,
    sentence: String?,
): JitenSaveOutcome {
    if (session.deckId < 0) return JitenSaveOutcome.NoDeck
    val key = try {
        repo.resolveResult(session, identity).getOrElse { e ->
            if (e is CancellationException) throw e
            return JitenSaveOutcome.Failed
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: JitenAccountChangedException) {
        return JitenSaveOutcome.Failed
    } catch (_: Throwable) {
        return JitenSaveOutcome.Failed
    } ?: return JitenSaveOutcome.WordNotResolved

    // Serialize the membership check through the POST for this exact
    // account/deck/key so overlapping detail and lens saves cannot both Add.
    return repo.withSaveLock(session, key) {
        saveWordToJitenLocked(repo, session, key, identity, sentence)
    }
}

private suspend fun saveWordToJitenLocked(
    repo: JitenRepository,
    session: JitenSession,
    key: JitenKey,
    identity: JitenWordIdentity,
    sentence: String?,
): JitenSaveOutcome {
    val bindingCurrent = try {
        repo.isDeckBindingCurrent(session)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
    if (!bindingCurrent) return JitenSaveOutcome.PreflightFailed

    // Check actual destination-deck membership before posting. The
    // lookup-vocabulary membership list omits inactive decks, so this live
    // deck-key read is what prevents repeated Adds after a deck is paused.
    val containsResult = try {
        repo.deckContainsWord(session, key)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return JitenSaveOutcome.PreflightFailed
    }
    if (containsResult.isFailure) {
        val error = containsResult.exceptionOrNull()
        if (error is CancellationException) throw error
        if (!repo.isDeckBindingCurrent(session)) return JitenSaveOutcome.PreflightFailed
        if (error is JitenApiException && error.statusCode == 404) {
            // The bound destination deck was deleted/inaccessible: hide it
            // only if this exact binding is still current. A stale 404 for
            // an older A -> B -> A binding must not clear the new one.
            val invalidated = repo.invalidateDeckIfCurrent(session, session.deckId)
            return if (invalidated) JitenSaveOutcome.DeckMissing
            else JitenSaveOutcome.PreflightFailed
        }
        return JitenSaveOutcome.PreflightFailed
    }
    if (!repo.isDeckBindingCurrent(session)) return JitenSaveOutcome.PreflightFailed
    if (containsResult.getOrDefault(false)) return JitenSaveOutcome.AlreadyInDeck

    // For an absent word, require the destination deck to be live-active.
    val studyDecksResult = try {
        repo.studyDecks(session)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return JitenSaveOutcome.PreflightFailed
    }
    if (studyDecksResult.isFailure) return JitenSaveOutcome.PreflightFailed
    val studyDecks = studyDecksResult.getOrThrow()
    val selectedDeck = studyDecks.firstOrNull { it.userStudyDeckId == session.deckId }
    if (selectedDeck == null || selectedDeck.deckType != 2 || !selectedDeck.isActive) {
        return JitenSaveOutcome.DeckMissing
    }
    val deckCurrent = try {
        repo.isDeckCurrent(session)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
    if (!deckCurrent) return JitenSaveOutcome.PreflightFailed

    val formatted = formatJitenSentence(sentence, identity.surface)
    val skipped = !sentence.isNullOrBlank() && formatted == null
    val result = repo.addToDeck(session, key, formatted, "PlayTranslate")
    val response = result.getOrElse { e ->
        if (e is JitenApiException && e.statusCode == 404) return JitenSaveOutcome.DeckMissing
        return JitenSaveOutcome.Failed
    }
    if (!response.success) {
        return JitenSaveOutcome.Failed
    }
    return JitenSaveOutcome.Added(
        sentenceStored = response.sentenceStored,
        sentenceSkipped = skipped,
        sentenceLimitReached = response.sentenceLimitReached,
    )
}

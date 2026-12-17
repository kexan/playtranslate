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
    data class Failed(val statusCode: Int? = null, val message: String? = null) : JitenSaveOutcome
}

suspend fun saveWordToJiten(
    repo: JitenRepository,
    session: JitenSession,
    identity: JitenWordIdentity,
    sentence: String?,
    beforeAdd: suspend () -> Unit = {},
): JitenSaveOutcome {
    if (session.deckId < 0) return JitenSaveOutcome.NoDeck
    val key = try {
        repo.resolveResult(session, identity).getOrElse { e ->
            if (e is CancellationException) throw e
            return JitenSaveOutcome.Failed(
                statusCode = (e as? JitenApiException)?.statusCode,
                message = e.message,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: JitenAccountChangedException) {
        return JitenSaveOutcome.Failed(message = e.message)
    } catch (e: Throwable) {
        return JitenSaveOutcome.Failed(message = e.message)
    } ?: return JitenSaveOutcome.WordNotResolved

    beforeAdd()

    val formatted = formatJitenSentence(sentence, identity.surface)
    val skipped = !sentence.isNullOrBlank() && formatted == null
    val result = repo.addToDeck(session, key, formatted, "PlayTranslate")
    val response = result.getOrElse { e ->
        if (e is JitenApiException && e.statusCode == 404) return JitenSaveOutcome.DeckMissing
        return JitenSaveOutcome.Failed(
            statusCode = (e as? JitenApiException)?.statusCode,
            message = e.message,
        )
    }
    if (!response.success) {
        return JitenSaveOutcome.Failed(message = "Jiten rejected the word")
    }
    return JitenSaveOutcome.Added(
        sentenceStored = response.sentenceStored,
        sentenceSkipped = skipped,
        sentenceLimitReached = response.sentenceLimitReached,
    )
}

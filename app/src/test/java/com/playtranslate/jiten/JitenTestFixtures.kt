package com.playtranslate.jiten

import com.playtranslate.TestSecretCodec
import com.playtranslate.security.SecretCodec
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList

fun jitenLookupBody(states: List<Int> = listOf(0), decks: List<Int> = emptyList()): String =
    """{"result":[[${states.joinToString(",")}]],"decks":[[${decks.joinToString(",")}]]}"""

fun jitenLookupBody(vararg states: Int, decks: List<Int> = emptyList()): String =
    jitenLookupBody(states.toList(), decks)

fun jitenLookupBatchBody(
    rows: List<List<Int>>,
    decks: List<List<Int>> = rows.map { emptyList() },
): String =
    """{"result":[${rows.joinToString(",") { row -> "[${row.joinToString(",")}]" }}],""" +
        """"decks":[${decks.joinToString(",") { row -> "[${row.joinToString(",")}]" }}]}"""

fun jitenValidateBody(mastered: Int = 0): String = """{"mastered":$mastered}"""

fun jitenResolvedRow(wordId: Int = 10, word: String = "食べる", reading: String = "たべる", readingIndex: Int = 0): String =
    """{"word":"$word","reading":"$reading","wordId":$wordId,"readingIndex":$readingIndex}"""

fun jitenResolvedBody(wordId: Int = 10, word: String = "食べる", reading: String = "たべる", readingIndex: Int = 0): String =
    """{"resolved":[${jitenResolvedRow(wordId, word, reading, readingIndex)}]}"""

fun jitenResolvedRowsBody(vararg rows: String): String = """{"resolved":[${rows.joinToString(",")}]}"""
/** Valid `wordId`/`readingIndex` list response shared by tracked-keys and
 *  deck word-key endpoints; malformed key shapes stay inline in contract tests. */
fun jitenKeysBody(vararg keys: JitenKey): String =
    keys.joinToString(",", "[", "]") { """{"wordId":${it.wordId},"readingIndex":${it.readingIndex}}""" }

fun jitenAddBody(success: Boolean = true, sentenceStored: Boolean? = null, sentenceLimitReached: Boolean = false): String =
    listOfNotNull(
        "\"success\":$success",
        sentenceStored?.let { "\"sentenceStored\":$it" },
        "\"sentenceLimitReached\":true".takeIf { sentenceLimitReached },
    ).joinToString(",", "{", "}")

fun jitenStudyDecksBody(vararg decks: JitenStudyDeck): String =
    decks.joinToString(",", "[", "]") { d ->
        """{"userStudyDeckId":${d.userStudyDeckId},"name":"${d.name}","deckType":${d.deckType},"isActive":${d.isActive}}"""
    }

fun jitenActiveDeckBody(deckId: Int = 9, name: String = "Mining"): String =
    jitenStudyDecksBody(JitenStudyDeck(deckId, name, deckType = 2, isActive = true))

fun jitenInactiveDeckBody(deckId: Int = 9, name: String = "Mining"): String =
    jitenStudyDecksBody(JitenStudyDeck(deckId, name, deckType = 2, isActive = false))
/** A reversible test codec whose decrypt rejects [rejectedPlaintexts]
 *  ciphertexts, simulating a candidate key that cannot be verified. */
internal fun rejectingSecretCodec(vararg rejectedPlaintexts: String): SecretCodec = object : SecretCodec {
    private val delegate = TestSecretCodec()
    override fun encrypt(context: String, plaintext: String): String? = delegate.encrypt(context, plaintext)
    override fun decrypt(context: String, stored: String): String? =
        if (rejectedPlaintexts.any { stored == TestSecretCodec.enc(context, it) }) null
        else delegate.decrypt(context, stored)
}

/** Controlled transport hold: [entered] signals that the request is in flight
 *  (recorded, awaiting release), and [release] lets the queued response return. */
class JitenGate {
    val entered = CompletableDeferred<Unit>()
    internal val release = CompletableDeferred<Unit>()
    fun release() { release.complete(Unit) }
}

class RecordingTransport : JitenTransport {
    data class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?)
    /** Thread-safe and snapshot-iterable: transports may append from a
     *  background dispatcher while tests inspect or iterate this list. */
    val calls: MutableList<Call> = CopyOnWriteArrayList()
    val last get() = calls.last()
    private val queueLock = Any()
    private val queue = ArrayDeque<suspend () -> JitenHttpResponse>()
    var gate: CompletableDeferred<Unit>? = null
    fun respond(code: Int, body: String) {
        synchronized(queueLock) { queue.addLast { JitenHttpResponse(code, body) } }
    }
    /** Queues a response held behind [gate]. [onEnter] runs when this
     *  request starts (after the call is recorded, before awaiting [gate]),
     *  giving tests a deterministic in-flight signal without polling calls. */
    fun respondDelayed(
        code: Int,
        body: String,
        gate: CompletableDeferred<Unit>,
        onEnter: (() -> Unit)? = null,
    ) {
        synchronized(queueLock) {
            queue.addLast {
                onEnter?.invoke()
                gate.await()
                JitenHttpResponse(code, body)
            }
        }
    }
    fun respondDelayed(code: Int, body: String, gate: JitenGate): Unit = synchronized(queueLock) {
        queue.addLast {
            gate.entered.complete(Unit)
            gate.release.await()
            JitenHttpResponse(code, body)
        }
    }
    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?): JitenHttpResponse {
        calls += Call(method, url, headers, body)
        val response = synchronized(queueLock) { queue.removeFirst() }
        return response()
    }
}

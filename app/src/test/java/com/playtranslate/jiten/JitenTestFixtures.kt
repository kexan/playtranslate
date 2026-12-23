package com.playtranslate.jiten

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CopyOnWriteArrayList

fun jitenLookupBody(
    states: List<Int> = listOf(0),
    decks: List<Int> = emptyList(),
): String =
    """{"result":[[${states.joinToString(",")}]],"decks":[[${decks.joinToString(",")}]]}"""

fun jitenLookupBatchBody(
    rows: List<List<Int>>,
    decks: List<List<Int>> = rows.map { emptyList() },
): String =
    """{"result":[${rows.joinToString(",") { row -> "[${row.joinToString(",")}]" }}],""" +
        """"decks":[${decks.joinToString(",") { row -> "[${row.joinToString(",")}]" }}]}"""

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
    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?): JitenHttpResponse {
        calls += Call(method, url, headers, body)
        val response = synchronized(queueLock) { queue.removeFirst() }
        return response()
    }
}

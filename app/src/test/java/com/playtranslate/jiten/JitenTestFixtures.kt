package com.playtranslate.jiten

import kotlinx.coroutines.CompletableDeferred

class RecordingTransport : JitenTransport {
    data class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?)
    val calls = mutableListOf<Call>()
    val last get() = calls.last()
    private val queue = ArrayDeque<suspend () -> JitenHttpResponse>()
    var gate: CompletableDeferred<Unit>? = null
    fun respond(code: Int, body: String) { queue.addLast { JitenHttpResponse(code, body) } }
    fun respondDelayed(code: Int, body: String, gate: CompletableDeferred<Unit>) {
        queue.addLast { gate.await(); JitenHttpResponse(code, body) }
    }
    override suspend fun request(method: String, url: String, headers: Map<String, String>, body: String?): JitenHttpResponse {
        calls += Call(method, url, headers, body)
        return queue.removeFirst()()
    }
}

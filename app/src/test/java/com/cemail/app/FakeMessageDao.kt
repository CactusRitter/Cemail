package com.cemail.app

import com.cemail.app.data.db.MessageDao
import com.cemail.app.data.db.MessageEntity
import com.cemail.app.data.db.PendingChange
import com.cemail.app.data.db.SendState
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * A [MessageDao] in memory with the queries the Outbox and the pending changes use. The methods written in the interface
 * itself (the ones that join several queries) run as they are, so they are tested too.
 */
class FakeMessageDao {
    val rows = sortedMapOf<Long, MessageEntity>()
    val states = HashMap<Long, SendState>()
    val pending = LinkedHashMap<Pair<String, String>, PendingChange>()
    private var next = 1L

    /** What the screens see; nothing until it is told to emit, as when the app has just started. */
    val observed = MutableSharedFlow<List<MessageEntity>>(replay = 1)
    suspend fun emit() = observed.emit(rows.values.toList())

    val dao: MessageDao = Proxy.newProxyInstance(
        MessageDao::class.java.classLoader, arrayOf(MessageDao::class.java),
        InvocationHandler { proxy, method, args ->
            // One at a time, and those that join several queries as a whole: they are transactions in the real one.
            synchronized(rows) { if (method.isDefault) INVOKE_DEFAULT.invoke(null, proxy, method, args) else answer(method, args.orEmpty()) }
        },
    ) as MessageDao

    private fun change(id: Long, edit: (MessageEntity) -> MessageEntity) {
        rows[id]?.let { rows[id] = edit(it) }
    }

    private fun answer(method: Method, a: Array<out Any?>): Any? {
        fun id() = a[0] as Long
        return when (method.name) {
            "insert" -> (a[0] as MessageEntity).let { m ->
                val id = if (m.localId == 0L) next++ else m.localId
                rows[id] = m.copy(localId = id)
                id
            }
            "observe" -> observed
            "remoteOnes" -> rows.values.filter { it.accountId == a[0] && it.remoteId != null }
            "keptIds", "remoteIdsWithInlineImages" -> emptyList<String>()
            "mutedCount" -> 0
            "deleteAll" -> { rows.keys.removeAll((a[1] as List<*>).toSet()); Unit }
            "updateState" -> change(id()) { it.copy(folder = a[1] as String, read = a[2] as Boolean, starred = a[3] as Boolean, labelIds = a[4] as String) }
            "light" -> rows[id()]?.copy(body = "", bodyHtml = null)
            "delete" -> { rows.remove(id()); Unit }
            "setSendAt" -> change(id()) { it.copy(sendAt = a[1] as Long) }
            "moveToDrafts" -> change(id()) { it.copy(folder = "DRAFTS", sendAt = null) }
            "saveSendState" -> { (a[0] as SendState).let { states[it.localId] = it }; Unit }
            "sendState" -> states[id()]
            "forgetSendState" -> { states.remove(id()); Unit }
            "forgetSendStatesWithoutMessage" -> { states.keys.retainAll(rows.keys); Unit }
            "startSending" -> {
                val now = a[1] as Long
                val state = states[id()]
                if (state == null || rows[id()]?.folder != "OUTBOX") {
                    0
                } else {
                    states[id()] = state.copy(startedAt = now, firstTryAt = state.firstTryAt ?: now)
                    1
                }
            }
            "didNotLeave" -> { states[id()]?.let { states[id()] = it.copy(startedAt = null) }; Unit }
            "leftHalfWay" -> rows.values.filter { it.remoteId == null && (it.folder == "SENT" || it.folder == "OUTBOX" && it.sendAt == null) }.map { it.localId }
            "deleteRemotes" -> { rows.values.removeAll { it.accountId == a[0] && it.remoteId in (a[1] as List<*>) }; Unit }
            "drafts" -> rows.values.filter { it.accountId == a[0] && it.folder == "DRAFTS" }.map { com.cemail.app.data.db.DraftRef(it.localId, it.remoteId) }
            "unsentIds" -> rows.values.filter { it.folder == "OUTBOX" || it.folder == "DRAFTS" }.map { it.localId }
            "remoteIdOf" -> rows[id()]?.remoteId
            "localIdOf" -> rows.values.firstOrNull { it.accountId == a[0] && it.remoteId == a[1] }?.localId
            "deleteByRemote" -> { rows.values.removeAll { it.accountId == a[0] && it.remoteId == a[1] && it.localId != a[2] }; Unit }
            "setRemoteId" -> change(id()) { it.copy(remoteId = a[1] as String) }
            "relinkKept" -> Unit
            "savePending" -> { (a[0] as PendingChange).let { pending[it.accountId to it.remoteId] = it }; Unit }
            "pendingOf" -> pending[a[0] as String to a[1] as String]
            "pendingOfAccount" -> pending.values.filter { it.accountId == a[0] }.sortedBy { it.changedAt }
            "forgetPending" -> {
                val key = a[0] as String to a[1] as String
                if (pending[key]?.changedAt == a[2]) pending.remove(key)
                Unit
            }
            "relinkPending" -> {
                val to = a[2] as String
                pending.remove(a[0] as String to a[1] as String)?.let { pending[it.accountId to to] = it.copy(remoteId = to) }
                Unit
            }
            "updateFlags" -> change(id()) {
                it.copy(folder = a[1] as String, read = a[2] as Boolean, starred = a[3] as Boolean, pinned = a[4] as Boolean, snoozedUntil = a[5] as Long?)
            }
            "updateLabelIds" -> change(id()) { it.copy(labelIds = a[1] as String) }
            else -> error("not in the fake: ${method.name}")
        }
    }

    private companion object {
        /** Java 16's way of running an interface's own method on a proxy (it is not in Android's classes, hence by name). */
        val INVOKE_DEFAULT: Method =
            InvocationHandler::class.java.getMethod("invokeDefault", Any::class.java, Method::class.java, Array<Any>::class.java)
    }
}

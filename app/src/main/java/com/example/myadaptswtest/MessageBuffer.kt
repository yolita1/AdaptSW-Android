package com.example.myadaptswtest

class MessageBuffer {

    private val messages = mutableListOf<AdaptMessage>()

    fun add(message: AdaptMessage) {
        if (!contains(message.sourceId, message.messageId))
            messages.add(message)
    }

    fun contains(sourceId: Int, messageId: Int): Boolean =
        messages.any { it.sourceId == sourceId && it.messageId == messageId }

    fun get(sourceId: Int, messageId: Int): AdaptMessage? =
        messages.firstOrNull { it.sourceId == sourceId && it.messageId == messageId && !it.delivered }

    fun all(): List<AdaptMessage> = messages.toList()

    // Rotation : on alterne entre les messages actifs pour tous les diffuser.
    private var roundRobinIndex = 0
    fun nextActive(nowMs: Long): AdaptMessage? {
        val active = messages.filter { !it.delivered && !it.isExpired(nowMs) && it.copies > 0 }
        if (active.isEmpty()) return null
        roundRobinIndex = roundRobinIndex % active.size
        val msg = active[roundRobinIndex]
        roundRobinIndex = (roundRobinIndex + 1) % active.size
        return msg
    }

    fun markDelivered(sourceId: Int, messageId: Int): Boolean {
        val msg = messages.firstOrNull {
            it.sourceId == sourceId && it.messageId == messageId
        } ?: return false
        msg.delivered = true
        return true
    }

    fun purge(nowMs: Long) {
        messages.removeAll { it.delivered || it.isExpired(nowMs) }
    }

    fun size(): Int = messages.size
    fun activeCount(nowMs: Long) = messages.count { !it.delivered && !it.isExpired(nowMs) && it.copies > 0 }
}
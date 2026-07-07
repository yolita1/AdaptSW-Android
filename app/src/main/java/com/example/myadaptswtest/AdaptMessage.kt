package com.example.myadaptswtest

data class AdaptMessage(
    val messageId: Int,
    val sourceId: Int,
    val destinationId: Int,
    val creationTimeMs: Long,
    val ttlInitialSeconds: Double,
    var copies: Int,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val messageType: String,
    var delivered: Boolean = false
) {
    fun ttlRemainingSeconds(nowMs: Long): Double {
        val age = (nowMs - creationTimeMs) / 1000.0
        return (ttlInitialSeconds - age).coerceAtLeast(0.0)
    }

    fun isExpired(nowMs: Long): Boolean = ttlRemainingSeconds(nowMs) <= 0.0
}
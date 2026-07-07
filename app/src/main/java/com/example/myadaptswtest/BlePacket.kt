package com.example.myadaptswtest

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

// Quatre types de paquets BLE, tous dans les 26 octets disponibles.
//
// BEACON   (5 o) : presence + donnees gossip (ci, lambda)
// SOS     (17 o) : message SOS avec coordonnees GPS
// ACK      (6 o) : confirmation de livraison -> arrete la propagation
// TAKEN    (5 o) : signale combien de copies un relais a pris
//                  -> permet a la source de decrementer exactement ses copies

sealed class BlePacket {

    data class Beacon(
        val senderId:     Int,
        val contactCount: Int,
        val lambdaHat:    Double
    ) : BlePacket()

    data class SosMessage(
        val senderId:            Int,
        val messageId:           Int,
        val sourceId:            Int,
        val destinationId:       Int,
        val copies:              Int,
        val ttlRemainingSeconds: Int,
        val latitude:            Double,
        val longitude:           Double
    ) : BlePacket()

    data class DeliveredAck(
        val senderId:     Int,
        val messageId:    Int,
        val sourceId:     Int,
        val destinationId: Int
    ) : BlePacket()

    // Envoye par un relais juste apres avoir pris des copies d'un SOS.
    // Permet a la source de decrementer son compteur exactement plutot qu'approximativement.
    data class CopiesTaken(
        val relayId:      Int,
        val messageId:    Int,
        val sourceId:     Int,
        val copiesTaken:  Int
    ) : BlePacket()
}

object BlePacketCodec {

    private const val TYPE_BEACON: Byte = 0
    private const val TYPE_SOS:    Byte = 1
    private const val TYPE_ACK:    Byte = 2
    private const val TYPE_TAKEN:  Byte = 3

    // BEACON : 5 octets
    fun encodeBeacon(senderId: Int, contactCount: Int, lambdaHat: Double): ByteArray {
        val lambdaE4 = (lambdaHat * 10_000.0).roundToInt().coerceIn(0, 65535)
        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        buf.put(TYPE_BEACON)
        buf.put(senderId.coerceIn(0, 255).toByte())
        buf.put(contactCount.coerceIn(0, 255).toByte())
        buf.putShort(lambdaE4.toShort())
        return buf.array()
    }

    // SOS : 17 octets
    fun encodeSos(packet: BlePacket.SosMessage): ByteArray {
        val latE5 = (packet.latitude  * 100_000.0).roundToInt()
        val lonE5 = (packet.longitude * 100_000.0).roundToInt()
        val buf = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
        buf.put(TYPE_SOS)
        buf.put(packet.senderId.coerceIn(0, 255).toByte())
        buf.putShort(packet.messageId.coerceIn(0, 65535).toShort())
        buf.put(packet.sourceId.coerceIn(0, 255).toByte())
        buf.put(packet.destinationId.coerceIn(0, 255).toByte())
        buf.put(packet.copies.coerceIn(0, 255).toByte())
        buf.putShort(packet.ttlRemainingSeconds.coerceIn(0, 65535).toShort())
        buf.putInt(latE5)
        buf.putInt(lonE5)
        return buf.array()
    }

    // ACK : 6 octets
    fun encodeAck(senderId: Int, messageId: Int, sourceId: Int, destinationId: Int): ByteArray {
        val buf = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
        buf.put(TYPE_ACK)
        buf.put(senderId.coerceIn(0, 255).toByte())
        buf.putShort(messageId.coerceIn(0, 65535).toShort())
        buf.put(sourceId.coerceIn(0, 255).toByte())
        buf.put(destinationId.coerceIn(0, 255).toByte())
        return buf.array()
    }

    // TAKEN : 5 octets
    // Diffuse brievement par un relais pour signaler a la source combien il a pris.
    fun encodeTaken(relayId: Int, messageId: Int, sourceId: Int, copiesTaken: Int): ByteArray {
        val buf = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        buf.put(TYPE_TAKEN)
        buf.put(relayId.coerceIn(0, 255).toByte())
        buf.putShort(messageId.coerceIn(0, 65535).toShort())
        buf.put(sourceId.coerceIn(0, 255).toByte())
        // copiesTaken encode dans les 4 bits de poids faible du dernier octet
        // (max 15 copies, largement suffisant pour N=6 noeuds)
        buf.array()[4] = copiesTaken.coerceIn(0, 15).toByte()
        return buf.array()
    }

    fun decode(data: ByteArray): BlePacket? {
        if (data.size < 2) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val type     = buf.get()
        val senderId = buf.get().toInt() and 0xFF

        return when (type) {
            TYPE_BEACON -> {
                if (data.size < 5) return null
                val ci       = buf.get().toInt() and 0xFF
                val lambdaE4 = buf.short.toInt() and 0xFFFF
                BlePacket.Beacon(senderId, ci, lambdaE4 / 10_000.0)
            }
            TYPE_SOS -> {
                if (data.size < 17) return null
                val msgId  = buf.short.toInt() and 0xFFFF
                val srcId  = buf.get().toInt() and 0xFF
                val dstId  = buf.get().toInt() and 0xFF
                val copies = buf.get().toInt() and 0xFF
                val ttl    = buf.short.toInt() and 0xFFFF
                val latE5  = buf.int
                val lonE5  = buf.int
                BlePacket.SosMessage(senderId, msgId, srcId, dstId, copies, ttl,
                    latE5 / 100_000.0, lonE5 / 100_000.0)
            }
            TYPE_ACK -> {
                if (data.size < 6) return null
                val msgId = buf.short.toInt() and 0xFFFF
                val srcId = buf.get().toInt() and 0xFF
                val dstId = buf.get().toInt() and 0xFF
                BlePacket.DeliveredAck(senderId, msgId, srcId, dstId)
            }
            TYPE_TAKEN -> {
                if (data.size < 5) return null
                val msgId       = buf.short.toInt() and 0xFFFF
                val srcId       = buf.get().toInt() and 0xFF
                val copiesTaken = data[4].toInt() and 0x0F
                BlePacket.CopiesTaken(senderId, msgId, srcId, copiesTaken)
            }
            else -> null
        }
    }
}
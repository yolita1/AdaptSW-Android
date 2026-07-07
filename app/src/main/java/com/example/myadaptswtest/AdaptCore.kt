package com.example.myadaptswtest

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow

object AdaptCore {

    // P(L) = 1 - q^(L-1) * exp(-lambda * TTL)
    // Formule des probabilites totales : la livraison echoue ssi
    // la destination n'est pas un relais ET la source ne la croise pas en wait.
    fun pDelivery(L: Int, lambda: Double, q: Double, ttl: Double): Double {
        return 1.0 - q.pow(L - 1) * exp(-lambda * ttl)
    }

    // T(L) = (L-1) + P(L) / (1 - q^(L-1))
    // Premier terme : transmissions phase spray. Second terme : phase wait.
    fun tCost(L: Int, pL: Double, q: Double): Double {
        val d = 1.0 - q.pow(L - 1)
        return if (d > 1e-9) (L - 1) + pL / d else 1.0
    }

    fun rScore(L: Int, lambda: Double, q: Double, ttl: Double): Double {
        val pL = pDelivery(L, lambda, q, ttl)
        val tL = tCost(L, pL, q)
        return if (tL > 1e-9) pL / tL else 0.0
    }

    // Recherche ternaire sur {1..n} : O(log n) evaluations.
    // Valide parce que R est unimodale (consequence de la concavite de P).
    fun computeLStar(lambda: Double, n: Int, ttl: Double): Int {
        val safeLambda = lambda.coerceAtLeast(1e-6)
        val q = if (n > 1) max(1.0 - 1.0 / (n - 1), 1e-6) else 0.5
        var lo = 1
        var hi = n
        while (hi - lo > 2) {
            val m1 = lo + (hi - lo) / 3
            val m2 = hi - (hi - lo) / 3
            if (rScore(m1, safeLambda, q, ttl) < rScore(m2, safeLambda, q, ttl)) lo = m1
            else hi = m2
        }
        var best = lo
        for (L in lo + 1..hi)
            if (rScore(L, safeLambda, q, ttl) > rScore(best, safeLambda, q, ttl)) best = L
        return best
    }

    // Estimateur MLE sans biais de lambda depuis les contacts observes.
    // E[lambda_hat] = lambda car E[c] = (N-1)*lambda*W.
    fun estimateLambdaLocal(nContacts: Int, n: Int, windowSeconds: Double): Double {
        if (n <= 1 || windowSeconds <= 0.0) return 1e-6
        return nContacts.toDouble() / ((n - 1) * windowSeconds)
    }

    // Gossip pondere optimal : alpha_i = (ci+1)/(ci+cj+2).
    // Minimise la variance de l'estimation resultante.
    // Les deux noeuds convergent vers la meme valeur apres un echange.
    fun gossipUpdate(
        myLambda: Double,
        neighborLambda: Double,
        myContacts: Int,
        neighborContacts: Int,
        beta: Double = 1.0
    ): Double {
        val w1 = myContacts + beta
        val w2 = neighborContacts + beta
        return (w1 * myLambda + w2 * neighborLambda) / (w1 + w2)
    }

    // L_eff(tau') = max(1, floor(1 + (L*-1) * tau'/tau0))
    // Interpolation affine : message frais -> L*, message expire -> 1.
    fun lEffective(LStar: Int, ttlRemaining: Double, ttlInitial: Double): Int {
        if (ttlInitial <= 0.0) return 1
        val ratio = (ttlRemaining / ttlInitial).coerceIn(0.0, 1.0)
        val leff = floor(1.0 + (LStar - 1) * ratio).toInt()
        return leff.coerceIn(1, LStar)
    }
}
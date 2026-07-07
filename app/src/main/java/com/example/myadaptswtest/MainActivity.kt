package com.example.myadaptswtest

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.delay
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.max

// ====================================================================== //
//  Constantes du protocole                                                //
// ====================================================================== //

private const val N_PHONES      = 6
private const val EMERGENCY_ID  = 6
private const val TTL_SOS       = 600.0

// Fenetre W adaptative : bornes et valeur initiale
private const val W_INIT        = 300.0   // secondes
private const val W_MIN         =  30.0   // minimum : 30 s
private const val W_MAX         = 600.0   // maximum : 10 min

// ACK diffuse pendant 5 min max (couvre le multi-hop)
private const val ACK_TTL_MS    = 300_000L

// TAKEN diffuse brievement (5 s suffisent si la source est proche)
private const val TAKEN_TTL_MS  = 5_000L

// Valeur initiale de lambda : lambda_0 = 2*R*v / A^2
// R=10m (BLE), v=1m/s (marche), A=500m => 8e-5 contact/s par paire
private const val LAMBDA_INIT   = 8e-5

class MainActivity : ComponentActivity() {

    // ------------------------------------------------------------------ //
    // Etat du protocole                                                   //
    // ------------------------------------------------------------------ //

    private var phoneId = 1

    // Fenetre W adaptative (valeur courante, mise a jour apres chaque contact)
    private var windowS  = W_INIT
    private var windowMs = (W_INIT * 1000).toLong()

    private val contactTimes = ArrayDeque<Long>()
    private var lambdaHat    = LAMBDA_INIT
    private var lambdaPrev   = LAMBDA_INIT   // pour calculer |DeltaLambda/lambda|

    // Donnees gossip memorisees par voisin (via leurs beacons recents)
    private val nbrLambda = HashMap<Int, Double>()
    private val nbrCi     = HashMap<Int, Int>()

    private data class NbrState(
        var present: Boolean    = false,
        var lastSeenMs: Long    = 0L,
        var meanMs: Double      = 1_000.0
    )
    private val nbrStates = HashMap<Int, NbrState>()

    private val buffer = MessageBuffer()

    // deliveredKeys : livraisons confirmees (filtre permanent)
    private val deliveredKeys   = HashSet<String>()
    // acksToBroadcast : ACKs a diffuser activement (expire apres ACK_TTL_MS)
    private val acksToBroadcast = LinkedHashSet<String>()

    // TAKEN : copie prise notifiee par un relais
    // La source reçoit ce paquet et decremente exactement ses copies.
    private var pendingTaken: BlePacket.CopiesTaken? = null
    private var takenExpiryMs = 0L

    // Pour eviter de traiter le meme TAKEN plusieurs fois (le paquet est repete 5s)
    private val takenAcknowledged = HashMap<String, HashSet<Int>>() // "srcId:msgId" -> relay IDs

    // SOS recus par le secours
    data class SosRecord(val msgId: Int, val srcId: Int, val lat: Double,
                         val lon: Double, val timeMs: Long)
    private val receivedSosList = mutableListOf<SosRecord>()

    private var totalTx         = 0
    private var totalDelivered  = 0
    private var nextMsgId       = 1
    private var currentDiffType = "BEACON"
    private var sessionStartMs  = 0L
    private var mySOSDelivered  = false

    private val eventHistory = ArrayDeque<String>()
    private fun addEvent(msg: String) {
        if (msg.isEmpty()) return
        eventHistory.addFirst(msg)
        if (eventHistory.size > 4) eventHistory.removeLast()
        uiRefresh?.invoke()
    }

    // ------------------------------------------------------------------ //
    // Callbacks UI                                                        //
    // ------------------------------------------------------------------ //

    private var uiOnPacket:  ((BlePacket) -> Unit)? = null
    private var uiSetStatus: ((String)    -> Unit)? = null
    private var uiRefresh:   (() -> Unit)?           = null

    // ------------------------------------------------------------------ //
    // Infra Android                                                       //
    // ------------------------------------------------------------------ //

    private lateinit var logger: CsvLogger
    private lateinit var btMgr:  BluetoothContactManager
    private val handler = Handler(Looper.getMainLooper())
    private var permCallback: (() -> Unit)? = null

    private val ttlRefresh = object : Runnable {
        override fun run() {
            if (currentDiffType == "SOS") btMgr.updatePayload(buildPayload())
            handler.postDelayed(this, 30_000)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasAllPermissions()) permCallback?.invoke()
        else uiSetStatus?.invoke("Permission refusee.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        logger = CsvLogger(this)
        btMgr  = BluetoothContactManager(
            context          = this,
            onPacketReceived = { pkt -> runOnUiThread { uiOnPacket?.invoke(pkt) } },
            onStatus         = { msg -> runOnUiThread { uiSetStatus?.invoke(msg) } }
        )
        handler.postDelayed(ttlRefresh, 30_000)
        setContent { MaterialTheme { AdaptSWScreen() } }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        btMgr.stop()
    }

    // ------------------------------------------------------------------ //
    // Permissions                                                         //
    // ------------------------------------------------------------------ //

    private fun hasAllPermissions(): Boolean {
        val loc = ContextCompat.checkSelfPermission(this,
            Manifest.permission.ACCESS_FINE_LOCATION)   == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this,
                    Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!loc) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val s = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)      == PackageManager.PERMISSION_GRANTED
            val a = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            val c = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)   == PackageManager.PERMISSION_GRANTED
            s && a && c
        } else true
    }

    private fun withPermissions(action: () -> Unit) {
        if (hasAllPermissions()) { action(); return }
        permCallback = action
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        permLauncher.launch(perms)
    }

    private fun getLocation(onOk: (Location) -> Unit, onFail: (String) -> Unit) {
        try {
            LocationServices.getFusedLocationProviderClient(this)
                .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                .addOnSuccessListener { loc ->
                    if (loc != null) onOk(loc) else onFail("GPS indisponible. Essaie a l'exterieur.")
                }
                .addOnFailureListener { onFail("Erreur GPS : ${it.message}") }
        } catch (e: SecurityException) { onFail("Permission GPS manquante.") }
    }

    // ====================================================================== //
    //  Fenetre W adaptative                                                   //
    // ====================================================================== //

    // Apres chaque contact (mise a jour de lambdaHat par gossip), on ajuste W
    // selon la variation relative de lambda.
    //
    // Grande variation => reseau en train de changer (changement de phase)
    //   => reduire W pour etre plus reactif, meme si l'estimateur devient moins precis.
    //
    // Faible variation => reseau stable => augmenter W pour reduire la variance.
    //
    // Formule : |Delta_lambda / lambda_prev| mesure la "surprise" au dernier contact.
    // C'est un proxy naturel du taux de variation de lambda.
    private fun adaptWindow() {
        if (lambdaPrev <= 0.0) { lambdaPrev = lambdaHat; return }
        val variation = Math.abs(lambdaHat - lambdaPrev) / lambdaPrev
        lambdaPrev = lambdaHat
        windowS = when {
            variation > 0.30 -> (windowS * 0.70).coerceAtLeast(W_MIN)
            variation < 0.05 -> (windowS * 1.25).coerceAtMost(W_MAX)
            else             -> windowS   // zone intermediaire : pas de changement
        }
        windowMs = (windowS * 1000.0).toLong()
    }

    // ====================================================================== //
    //  Payload BLE                                                           //
    // ====================================================================== //

    // Priorite : ACK > TAKEN > SOS > BEACON
    private fun buildPayload(nowMs: Long = System.currentTimeMillis()): ByteArray {
        buffer.purge(nowMs)
        val ci = contactTimes.count { it >= nowMs - windowMs }

        // 1. ACK
        val ackKey = acksToBroadcast.firstOrNull()
        if (ackKey != null) {
            val (srcStr, msgStr) = ackKey.split(":")
            return BlePacketCodec.encodeAck(phoneId, msgStr.toInt(), srcStr.toInt(), EMERGENCY_ID)
        }

        // 2. TAKEN (expire apres TAKEN_TTL_MS)
        val taken = pendingTaken
        if (taken != null && nowMs < takenExpiryMs) {
            return BlePacketCodec.encodeTaken(phoneId, taken.messageId, taken.sourceId, taken.copiesTaken)
        }
        if (taken != null && nowMs >= takenExpiryMs) pendingTaken = null

        // 3. SOS (avec rotation round-robin si plusieurs messages)
        val msg = buffer.nextActive(nowMs)
        if (msg != null) {
            val ttlR  = msg.ttlRemainingSeconds(nowMs).toInt()
            val lStar = AdaptCore.computeLStar(lambdaHat, N_PHONES, msg.ttlInitialSeconds)
            val leff  = AdaptCore.lEffective(lStar, ttlR.toDouble(), msg.ttlInitialSeconds)
            return BlePacketCodec.encodeSos(BlePacket.SosMessage(
                senderId = phoneId, messageId = msg.messageId,
                sourceId = msg.sourceId, destinationId = msg.destinationId,
                copies = msg.copies.coerceAtMost(leff),
                ttlRemainingSeconds = ttlR,
                latitude = msg.latitude, longitude = msg.longitude
            ))
        }

        // 4. BEACON
        return BlePacketCodec.encodeBeacon(phoneId, ci, lambdaHat)
    }

    private fun syncPayload(force: Boolean = false, bleRunning: Boolean) {
        val nowMs = System.currentTimeMillis()
        buffer.purge(nowMs)
        val newType = when {
            acksToBroadcast.isNotEmpty()                               -> "ACK"
            pendingTaken != null && nowMs < takenExpiryMs              -> "TAKEN"
            buffer.activeCount(nowMs) > 0                              -> "SOS"
            else                                                       -> "BEACON"
        }
        val changed = newType != currentDiffType || force
        currentDiffType = newType
        if (changed && bleRunning) btMgr.updatePayload(buildPayload(nowMs))
        uiRefresh?.invoke()
    }

    private fun scheduleAckExpiry(key: String, bleRunning: Boolean) {
        handler.postDelayed({
            if (acksToBroadcast.remove(key)) syncPayload(bleRunning = bleRunning)
        }, ACK_TTL_MS)
    }

    // ====================================================================== //
    //  Protocole AdaptSW                                                     //
    // ====================================================================== //

    private fun registerContact(senderId: Int, nbCi: Int, nbLambda: Double): Boolean {
        val now   = System.currentTimeMillis()
        val state = nbrStates.getOrPut(senderId) { NbrState() }

        if (state.lastSeenMs > 0L) {
            val iv = (now - state.lastSeenMs).toDouble()
            state.meanMs = 0.8 * state.meanMs + 0.2 * iv
        }
        val thresh  = (state.meanMs * 3.0).coerceAtLeast(4_000.0)
        val wasGone = !state.present || now - state.lastSeenMs > thresh

        state.present    = true
        state.lastSeenMs = now
        nbrLambda[senderId] = nbLambda
        nbrCi[senderId]     = nbCi

        if (!wasGone) return false

        // Nouveau contact : gossip + fenetre glissante
        contactTimes.addLast(now)
        while (contactTimes.isNotEmpty() && contactTimes.first() < now - windowMs)
            contactTimes.removeFirst()

        val ciLocal     = contactTimes.size
        val localLambda = AdaptCore.estimateLambdaLocal(ciLocal, N_PHONES, windowS)

        lambdaHat = AdaptCore.gossipUpdate(
            myLambda         = localLambda,
            neighborLambda   = nbLambda,
            myContacts       = ciLocal,
            neighborContacts = nbCi
        )

        // W adaptatif : ajuster la fenetre selon la variation de lambda
        adaptWindow()

        val lStar = if (phoneId != EMERGENCY_ID)
            AdaptCore.computeLStar(lambdaHat, N_PHONES, TTL_SOS) else -1

        logger.log(now, phoneId, "CONTACT",
            "neighbor=$senderId; ci=$ciLocal; nbrCi=$nbCi; lambdaGossip=$lambdaHat;" +
                    "LStar=$lStar; W=${windowS.toInt()}")

        return true
    }

    // --- Beacon ---
    private fun handleBeacon(pkt: BlePacket.Beacon, bleRunning: Boolean) {
        if (pkt.senderId == phoneId) return
        val isNew = registerContact(pkt.senderId, pkt.contactCount, pkt.lambdaHat)
        if (isNew) addEvent("Contact ID ${pkt.senderId} — W=${windowS.toInt()}s, lambda mis a jour.")
    }

    // --- SOS ---
    private fun handleSos(pkt: BlePacket.SosMessage, bleRunning: Boolean) {
        if (pkt.senderId == phoneId) return

        // Notre propre SOS rediffuse par un relais : le TAKEN gerera le decrement exact.
        // On ne fait rien ici pour eviter les doubles corrections.
        if (pkt.sourceId == phoneId) return

        val key = "${pkt.sourceId}:${pkt.messageId}"
        if (deliveredKeys.contains(key)) return

        val nbL = nbrLambda[pkt.senderId] ?: lambdaHat
        val nbC = nbrCi[pkt.senderId] ?: 0
        registerContact(pkt.senderId, nbC, nbL)

        val now = System.currentTimeMillis()

        if (pkt.destinationId == phoneId) {
            totalDelivered++; totalTx++
            deliveredKeys.add(key)
            acksToBroadcast.add(key)
            receivedSosList.add(SosRecord(pkt.messageId, pkt.sourceId,
                pkt.latitude, pkt.longitude, now))
            logger.log(now, phoneId, "DELIVERED",
                "msgId=${pkt.messageId}; source=${pkt.sourceId}; sender=${pkt.senderId};" +
                        "lat=${pkt.latitude}; lon=${pkt.longitude}; ttl=${pkt.ttlRemainingSeconds}")
            syncPayload(force = true, bleRunning = bleRunning)
            scheduleAckExpiry(key, bleRunning)
            val df = DecimalFormat("0.00000")
            addEvent("SOS RECU de ID ${pkt.sourceId} — lat=${df.format(pkt.latitude)}")
            return
        }

        if (buffer.contains(pkt.sourceId, pkt.messageId)) return
        if (pkt.copies <= 1) return   // phase wait du voisin

        val rcvCopies = max(1, pkt.copies / 2)
        val elapsed   = (TTL_SOS - pkt.ttlRemainingSeconds).coerceAtLeast(0.0)

        buffer.add(AdaptMessage(
            messageId         = pkt.messageId,
            sourceId          = pkt.sourceId,
            destinationId     = pkt.destinationId,
            creationTimeMs    = now - (elapsed * 1000).toLong(),
            ttlInitialSeconds = TTL_SOS,
            copies            = rcvCopies,
            latitude          = pkt.latitude,
            longitude         = pkt.longitude,
            accuracyMeters    = null,
            messageType       = "SOS"
        ))
        totalTx++

        // Signaler a la source combien on a pris : diffuser brievement un paquet TAKEN.
        // La source le recevra et decrementera ses copies exactement.
        pendingTaken  = BlePacket.CopiesTaken(
            relayId     = phoneId,
            messageId   = pkt.messageId,
            sourceId    = pkt.sourceId,
            copiesTaken = rcvCopies
        )
        takenExpiryMs = now + TAKEN_TTL_MS

        logger.log(now, phoneId, "RELAY",
            "msgId=${pkt.messageId}; source=${pkt.sourceId}; sender=${pkt.senderId};" +
                    "copies=$rcvCopies; lat=${pkt.latitude}; lon=${pkt.longitude};" +
                    "ttlRemaining=${pkt.ttlRemainingSeconds}; W=${windowS.toInt()}")

        // TAKEN a la priorite 2 => syncPayload detectera le changement BEACON->TAKEN->SOS
        syncPayload(bleRunning = bleRunning)
        addEvent("SOS de ID ${pkt.sourceId} stocke — $rcvCopies copies. TAKEN diffuse.")
    }

    // --- ACK ---
    private fun handleAck(pkt: BlePacket.DeliveredAck, bleRunning: Boolean) {
        if (pkt.senderId == phoneId) return
        val key = "${pkt.sourceId}:${pkt.messageId}"
        if (deliveredKeys.contains(key)) return

        val nbL = nbrLambda[pkt.senderId] ?: lambdaHat
        val nbC = nbrCi[pkt.senderId] ?: 0
        registerContact(pkt.senderId, nbC, nbL)

        deliveredKeys.add(key)

        // Notre propre SOS confirme : marquer independamment de l'etat du buffer
        if (pkt.sourceId == phoneId) {
            mySOSDelivered = true
            buffer.markDelivered(pkt.sourceId, pkt.messageId)
            buffer.purge(System.currentTimeMillis())
            syncPayload(bleRunning = bleRunning)
            addEvent("CONFIRME — votre SOS est arrive aux secours.")
            return
        }

        val wasCarrying = buffer.markDelivered(pkt.sourceId, pkt.messageId)
        buffer.purge(System.currentTimeMillis())

        logger.log(System.currentTimeMillis(), phoneId, "ACK_RECV",
            "msgId=${pkt.messageId}; source=${pkt.sourceId}; sender=${pkt.senderId}; wasCarrying=$wasCarrying")

        if (wasCarrying) {
            acksToBroadcast.add(key)
            syncPayload(bleRunning = bleRunning)
            scheduleAckExpiry(key, bleRunning)
            addEvent("SOS ${pkt.messageId} livre. Propagation arretee.")
        } else {
            syncPayload(bleRunning = bleRunning)
        }
    }

    // --- TAKEN ---
    // Recu par la source quand un relais signale combien il a pris.
    // Decrement exact et sans approximation.
    private fun handleTaken(pkt: BlePacket.CopiesTaken, bleRunning: Boolean) {
        if (pkt.sourceId != phoneId) return   // pas notre SOS
        if (pkt.copiesTaken <= 0) return

        val msgKey = "${phoneId}:${pkt.messageId}"
        val acked  = takenAcknowledged.getOrPut(msgKey) { HashSet() }

        // Chaque relais n'est traite qu'une seule fois (le paquet TAKEN dure 5s)
        if (acked.contains(pkt.relayId)) return
        acked.add(pkt.relayId)

        val myMsg = buffer.get(phoneId, pkt.messageId) ?: return
        val before = myMsg.copies
        myMsg.copies = (myMsg.copies - pkt.copiesTaken).coerceAtLeast(1)

        logger.log(System.currentTimeMillis(), phoneId, "TAKEN_RECV",
            "msgId=${pkt.messageId}; relay=${pkt.relayId}; taken=${pkt.copiesTaken};" +
                    "before=$before; after=${myMsg.copies}")

        addEvent("Relais ID ${pkt.relayId} a pris ${pkt.copiesTaken} copies — il en reste ${myMsg.copies}.")
    }

    // ====================================================================== //
    //  Interface utilisateur                                                  //
    // ====================================================================== //

    @Composable
    fun AdaptSWScreen() {

        val civilColor    = Color(0xFF1565C0)
        val secoursColor  = Color(0xFFC62828)
        val bleGreen      = Color(0xFF2E7D32)
        val blueGray      = Color(0xFF546E7A)
        val orangeWarn    = Color(0xFFE65100)
        val surfaceCard   = Color(0xFFF5F5F5)

        var selectedId  by remember { mutableStateOf(1) }
        var bleRunning  by remember { mutableStateOf(false) }
        var ci          by remember { mutableStateOf(0) }
        var lambdaDisp  by remember { mutableStateOf(LAMBDA_INIT) }
        var wDisp       by remember { mutableStateOf(W_INIT) }
        var lStar       by remember { mutableStateOf(1) }
        var bufActive   by remember { mutableStateOf(0) }
        var txCount     by remember { mutableStateOf(0) }
        var sosCount    by remember { mutableStateOf(0) }
        var diffType    by remember { mutableStateOf("BEACON") }
        var logsText    by remember { mutableStateOf("") }
        var history     by remember { mutableStateOf(listOf<String>()) }
        var sosList     by remember { mutableStateOf(listOf<SosRecord>()) }
        var bufferInfo  by remember { mutableStateOf(listOf<String>()) }
        var timerStr    by remember { mutableStateOf("00:00") }
        var sosConfirmed by remember { mutableStateOf(false) }

        val df5     = DecimalFormat("0.00000")
        val df6     = DecimalFormat("0.000000")
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val isSecours = selectedId == EMERGENCY_ID
        val roleColor = if (isSecours) secoursColor else civilColor

        LaunchedEffect(bleRunning) {
            while (bleRunning) {
                val elapsed = System.currentTimeMillis() - sessionStartMs
                val m = elapsed / 60000; val s = (elapsed % 60000) / 1000
                timerStr = "%02d:%02d".format(m, s)
                delay(1_000)
            }
        }

        fun refresh() {
            val now = System.currentTimeMillis()
            buffer.purge(now)
            ci           = contactTimes.count { it >= now - windowMs }
            lambdaDisp   = lambdaHat
            wDisp        = windowS
            lStar        = if (phoneId != EMERGENCY_ID)
                AdaptCore.computeLStar(lambdaHat, N_PHONES, TTL_SOS) else -1
            bufActive    = buffer.activeCount(now)
            txCount      = totalTx
            sosCount     = totalDelivered
            diffType     = currentDiffType
            history      = eventHistory.toList()
            sosList      = receivedSosList.toList()
            sosConfirmed = mySOSDelivered
            bufferInfo   = buffer.all().filter { !it.delivered && !it.isExpired(now) }.map { msg ->
                val ttlR = msg.ttlRemainingSeconds(now).toInt()
                val ls   = AdaptCore.computeLStar(lambdaHat, N_PHONES, TTL_SOS)
                val leff = AdaptCore.lEffective(ls, ttlR.toDouble(), msg.ttlInitialSeconds)
                "SOS #${msg.messageId} src=ID${msg.sourceId} — ${msg.copies} copies, TTL ${ttlR}s, Leff=$leff"
            }
        }

        uiRefresh   = { refresh() }
        uiSetStatus = { msg -> if (msg.isNotEmpty()) addEvent(msg) }
        uiOnPacket  = { pkt ->
            when (pkt) {
                is BlePacket.Beacon        -> handleBeacon(pkt, bleRunning)
                is BlePacket.SosMessage    -> handleSos(pkt, bleRunning)
                is BlePacket.DeliveredAck  -> handleAck(pkt, bleRunning)
                is BlePacket.CopiesTaken   -> handleTaken(pkt, bleRunning)
            }
            refresh()
        }

        @Composable
        fun InfoCard(title: String, content: @Composable ColumnScope.() -> Unit) {
            Column(modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp)).background(surfaceCard).padding(12.dp)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFF37474F))
                Spacer(Modifier.height(6.dp))
                content()
            }
        }

        @Composable
        fun Stat(label: String, value: String, highlight: Boolean = false) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, fontSize = 13.sp, color = Color(0xFF607D8B))
                Text(value, fontSize = 13.sp, fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal,
                    color = if (highlight) roleColor else Color(0xFF263238),
                    fontFamily = FontFamily.Monospace)
            }
        }

        @Composable
        fun DiffBadge(type: String) {
            val (bg, fg) = when (type) {
                "SOS"    -> Pair(orangeWarn,           Color.White)
                "ACK"    -> Pair(Color(0xFF7B1FA2),    Color.White)
                "TAKEN"  -> Pair(Color(0xFF00838F),    Color.White)
                "BEACON" -> Pair(bleGreen,             Color.White)
                else     -> Pair(blueGray,             Color.White)
            }
            Box(modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(bg)
                .padding(horizontal = 8.dp, vertical = 2.dp)) {
                Text(type, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }

        Column(modifier = Modifier.fillMaxSize().background(Color(0xFFECEFF1))
            .verticalScroll(rememberScrollState()).padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {

            // HEADER
            Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(roleColor).padding(16.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth()) {
                    Text("AdaptSW", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(if (isSecours) "SECOURS" else "CIVIL",
                        color = Color.White.copy(alpha = 0.9f), fontSize = 14.sp)
                }
            }

            Spacer(Modifier.height(10.dp))

            // CHOIX ID
            InfoCard("Identifiant du telephone") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    for (id in 1..6) {
                        val isMe = id == selectedId
                        val btnColor = if (id == EMERGENCY_ID) secoursColor else civilColor
                        Button(
                            onClick = {
                                selectedId = id; phoneId = id
                                addEvent("ID $id — ${if (id == EMERGENCY_ID) "SECOURS" else "CIVIL"}")
                                if (bleRunning) syncPayload(force = true, bleRunning = true)
                                refresh()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isMe) btnColor else Color(0xFFB0BEC5)),
                            modifier = Modifier.width(46.dp).height(40.dp),
                            contentPadding = PaddingValues(0.dp)
                        ) { Text("$id", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // BLE
            InfoCard("Etat BLE") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp))
                            .background(if (bleRunning) bleGreen else Color(0xFFB0BEC5)))
                        Spacer(Modifier.width(6.dp))
                        Text(if (bleRunning) "Actif — $timerStr" else "Arrete",
                            fontSize = 13.sp, color = if (bleRunning) bleGreen else blueGray)
                    }
                    DiffBadge(diffType)
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        phoneId = selectedId
                        withPermissions {
                            btMgr.start(buildPayload())
                            bleRunning = true; currentDiffType = "BEACON"
                            sessionStartMs = System.currentTimeMillis()
                            refresh()
                        }
                    }, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = bleGreen)) {
                        Text("Demarrer BLE")
                    }
                    OutlinedButton(onClick = { btMgr.stop(); bleRunning = false; timerStr = "00:00"; refresh() },
                        modifier = Modifier.weight(1f)) { Text("Arreter") }
                }
            }

            Spacer(Modifier.height(8.dp))

            // PROTOCOLE
            InfoCard("Protocole AdaptSW") {
                Stat("ci (contacts)", "$ci")
                Stat("W (fenetre adaptative)", "${wDisp.toInt()} s", highlight = true)
                Stat("lambda estime", df6.format(lambdaDisp), highlight = true)
                if (!isSecours) Stat("L* (copies optimales)", "$lStar", highlight = true)
                Stat("Buffer actif", "$bufActive msg")
                Stat("Transmissions", "$txCount")
                if (isSecours) Stat("SOS recus", "$sosCount", highlight = true)
                if (bufferInfo.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Divider(color = Color(0xFFCFD8DC))
                    Spacer(Modifier.height(4.dp))
                    bufferInfo.forEach { info ->
                        Text(info, fontSize = 11.sp, color = Color(0xFF546E7A),
                            fontFamily = FontFamily.Monospace)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // ACTION PRINCIPALE
            if (!isSecours) {
                if (sosConfirmed) {
                    Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF1B5E20)).padding(20.dp),
                        contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("SOS CONFIRME", color = Color.White,
                                fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(4.dp))
                            Text("Les secours ont bien recu votre message.",
                                color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp)
                            Spacer(Modifier.height(4.dp))
                            Text("Restez en place et attendez les secours.",
                                color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                        }
                    }
                } else {
                    Button(
                        onClick = {
                            withPermissions {
                                getLocation(
                                    onOk = { loc ->
                                        val now   = System.currentTimeMillis()
                                        val lInit = AdaptCore.computeLStar(
                                            lambdaHat, N_PHONES, TTL_SOS).coerceAtLeast(1)
                                        val msg = AdaptMessage(
                                            messageId = nextMsgId++, sourceId = phoneId,
                                            destinationId = EMERGENCY_ID, creationTimeMs = now,
                                            ttlInitialSeconds = TTL_SOS, copies = lInit,
                                            latitude = loc.latitude, longitude = loc.longitude,
                                            accuracyMeters = loc.accuracy, messageType = "SOS"
                                        )
                                        buffer.add(msg)
                                        logger.log(now, phoneId, "CREATE",
                                            "msgId=${msg.messageId}; copies=$lInit; ttl=$TTL_SOS;" +
                                                    "lat=${loc.latitude}; lon=${loc.longitude};" +
                                                    "lambda=$lambdaHat; LStar=$lInit; W=${windowS.toInt()}")
                                        syncPayload(force = true, bleRunning = bleRunning)
                                        addEvent("SOS #${msg.messageId} cree. L*=$lInit copies, W=${windowS.toInt()}s")
                                    },
                                    onFail = { err -> addEvent(err) }
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(60.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = secoursColor),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text("ENVOYER SOS AU SECOURS", fontSize = 17.sp,
                        fontWeight = FontWeight.Bold, color = Color.White) }
                }
            } else {
                InfoCard("SOS recus") {
                    if (sosList.isEmpty()) {
                        Text("En attente de SOS...", fontSize = 13.sp, color = blueGray)
                    } else {
                        sosList.reversed().forEachIndexed { idx, rec ->
                            if (idx > 0) { Spacer(Modifier.height(8.dp)); Divider(color = Color(0xFFCFD8DC)); Spacer(Modifier.height(8.dp)) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(36.dp).clip(RoundedCornerShape(18.dp))
                                    .background(secoursColor), contentAlignment = Alignment.Center) {
                                    Text("${rec.srcId}", color = Color.White,
                                        fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text("Civil ID ${rec.srcId} — SOS #${rec.msgId}",
                                        fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    Text(timeFmt.format(Date(rec.timeMs)), fontSize = 12.sp, color = blueGray)
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text("Lat : ${df5.format(rec.lat)}", fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace, color = Color(0xFF1B5E20))
                            Text("Lon : ${df5.format(rec.lon)}", fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace, color = Color(0xFF1B5E20))
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // HISTORIQUE
            if (history.isNotEmpty()) {
                InfoCard("Derniers evenements") {
                    history.forEachIndexed { idx, evt ->
                        if (idx > 0) Spacer(Modifier.height(4.dp))
                        Text("• $evt", fontSize = 12.sp, color = Color(0xFF37474F))
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // LOGS + RESET
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { logsText = logger.readAll() },
                    modifier = Modifier.weight(1f)) { Text("Voir logs") }
                OutlinedButton(
                    onClick = {
                        logger.clear(); logsText = ""
                        totalTx = 0; totalDelivered = 0; nextMsgId = 1
                        contactTimes.clear()
                        nbrStates.clear(); nbrLambda.clear(); nbrCi.clear()
                        deliveredKeys.clear(); acksToBroadcast.clear()
                        takenAcknowledged.clear(); pendingTaken = null
                        receivedSosList.clear(); eventHistory.clear()
                        lambdaHat = LAMBDA_INIT; lambdaPrev = LAMBDA_INIT
                        windowS = W_INIT; windowMs = (W_INIT * 1000).toLong()
                        currentDiffType = "BEACON"; mySOSDelivered = false
                        sessionStartMs = System.currentTimeMillis()
                        handler.removeCallbacksAndMessages(ttlRefresh)
                        handler.postDelayed(ttlRefresh, 30_000)
                        if (bleRunning) btMgr.updatePayload(buildPayload())
                        refresh()
                    }, modifier = Modifier.weight(1f)) { Text("Reinitialiser") }
            }

            if (logsText.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF263238)).padding(10.dp)) {
                    Text(logsText, fontSize = 9.sp, color = Color(0xFF80CBC4),
                        fontFamily = FontFamily.Monospace)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
package com.example.myadaptswtest

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

class BluetoothContactManager(
    private val context: Context,
    private val onPacketReceived: (BlePacket) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val adapter:    BluetoothAdapter?        = BluetoothAdapter.getDefaultAdapter()
    private val advertiser: BluetoothLeAdvertiser?   get() = adapter?.bluetoothLeAdvertiser
    private val scanner:    BluetoothLeScanner?      get() = adapter?.bluetoothLeScanner

    private val MFR_ID  = 0x1234
    private val handler = Handler(Looper.getMainLooper())

    private var running = false

    // Payload courant — mis a jour par updatePayload()
    private var currentPayload: ByteArray = BlePacketCodec.encodeBeacon(1, 0, 1e-6)

    // Android 8+ : reference vers l'AdvertisingSet actif.
    // Permet de changer les donnees diffusees sans stop/start.
    private var advSet: AdvertisingSet? = null

    // ------------------------------------------------------------------ //
    // Permissions                                                         //
    // ------------------------------------------------------------------ //

    private fun hasPermissions(): Boolean {
        val loc = ContextCompat.checkSelfPermission(context,
            Manifest.permission.ACCESS_FINE_LOCATION)   == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context,
                    Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!loc) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val s = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN)      == PackageManager.PERMISSION_GRANTED
            val a = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
            val c = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)   == PackageManager.PERMISSION_GRANTED
            s && a && c
        } else true
    }

    // ------------------------------------------------------------------ //
    // Start / stop                                                        //
    // ------------------------------------------------------------------ //

    @SuppressLint("MissingPermission")
    fun start(initialPayload: ByteArray) {
        if (running) return
        if (!hasPermissions())          { onStatus("Permissions manquantes."); return }
        if (adapter?.isEnabled != true) { onStatus("Bluetooth desactive."); return }
        if (advertiser == null)         { onStatus("BLE advertising non supporte."); return }

        currentPayload = initialPayload
        doStartAdvertising()
        doStartScanning()
        running = true
        onStatus("BLE actif.")
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!hasPermissions()) return
        handler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try { advertiser?.stopAdvertisingSet(advSetCallback) } catch (_: Exception) {}
            advSet = null
        } else {
            try { advertiser?.stopAdvertising(legacyCallback) } catch (_: Exception) {}
        }
        try { scanner?.stopScan(scanCallback) } catch (_: Exception) {}
        running = false
        onStatus("BLE arrete.")
    }

    // Met a jour le payload diffuse.
    //
    // Sur Android 8+ : on appelle setAdvertisingData() sur l'AdvertisingSet existant.
    // Pas de stop/start donc pas d'erreur ALREADY_STARTED ou TOO_MANY_ADVERTISERS.
    //
    // Sur Android < 8 : stop + restart avec 500ms de delai (fallback).
    @SuppressLint("MissingPermission")
    fun updatePayload(payload: ByteArray) {
        currentPayload = payload
        if (!running || !hasPermissions()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val set = advSet
            if (set != null) {
                // Modification en place, sans stopper l'advertising
                set.setAdvertisingData(buildAdvertiseData())
                onStatus("Payload mis a jour (${payload.size} octets).")
                return
            }
            // advSet pas encore pret (demarrage en cours) : on attend
            handler.postDelayed({ updatePayload(payload) }, 300)
        } else {
            // Fallback Android < 8
            try { advertiser?.stopAdvertising(legacyCallback) } catch (_: Exception) {}
            handler.postDelayed({
                if (running && hasPermissions()) doStartAdvertising()
            }, 500)
        }
    }

    // ------------------------------------------------------------------ //
    // Advertising                                                         //
    // ------------------------------------------------------------------ //

    private fun buildAdvertiseData(): AdvertiseData =
        AdvertiseData.Builder()
            .addManufacturerData(MFR_ID, currentPayload)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()

    @SuppressLint("MissingPermission")
    private fun doStartAdvertising() {
        val data = buildAdvertiseData()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // API 26+ : startAdvertisingSet permet de modifier les donnees sans stop/start
            val params = AdvertisingSetParameters.Builder()
                .setLegacyMode(true)          // compatible avec les scanners BLE classiques
                .setConnectable(false)
                .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
                .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
                .build()
            advertiser?.startAdvertisingSet(params, data, null, null, null, advSetCallback)
        } else {
            // Fallback < API 26
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                .setConnectable(false)
                .build()
            advertiser?.startAdvertising(settings, data, legacyCallback)
        }
    }

    // Callback Android 8+ (AdvertisingSet)
    private val advSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
            if (status == ADVERTISE_SUCCESS) {
                advSet = set
                onStatus("Diffusion active (${currentPayload.size} octets).")
            } else {
                onStatus("Echec advertising : code $status")
            }
        }
        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            advSet = null
        }
        override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
            if (status != ADVERTISE_SUCCESS)
                onStatus("Echec mise a jour payload : code $status")
        }
    }

    // Callback fallback Android < 8
    private val legacyCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings?) {
            onStatus("Diffusion active (${currentPayload.size} octets).")
        }
        override fun onStartFailure(err: Int) {
            val desc = when (err) {
                1 -> "donnees trop grandes"
                2 -> "trop d'advertisers — arrete/redémarre BLE"
                3 -> "deja actif"
                4 -> "erreur interne"
                5 -> "non supporte sur ce telephone"
                else -> "code $err"
            }
            onStatus("Echec advertising : $desc")
        }
    }

    // ------------------------------------------------------------------ //
    // Scanning                                                            //
    // ------------------------------------------------------------------ //

    @SuppressLint("MissingPermission")
    private fun doStartScanning() {
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner?.startScan(null, settings, scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult)              { handle(r) }
        override fun onBatchScanResults(rs: MutableList<ScanResult>)     { rs.forEach { handle(it) } }
        override fun onScanFailed(err: Int)                              { onStatus("Echec scan : $err") }
    }

    private fun handle(result: ScanResult) {
        val raw    = result.scanRecord?.getManufacturerSpecificData(MFR_ID) ?: return
        val packet = BlePacketCodec.decode(raw) ?: return
        onPacketReceived(packet)
    }
}
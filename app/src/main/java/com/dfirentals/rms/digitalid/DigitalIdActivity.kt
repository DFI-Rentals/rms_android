package com.dfirentals.rms.digitalid

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import com.dfirentals.rms.R
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.multipaz.context.initializeApplication
import org.multipaz.mdoc.connectionmethod.MdocConnectionMethodBle
import org.multipaz.mdoc.nfc.MdocReaderNfcHandoverOptions
import org.multipaz.mdoc.nfc.scanMdocReader
import org.multipaz.mdoc.transport.MdocTransportOptions
import org.multipaz.nfc.NfcIsoTag
import org.multipaz.nfc.NfcIsoTagAndroid
import org.multipaz.nfc.NfcScanOptions
import org.multipaz.nfc.NfcTagLostException
import org.multipaz.nfc.NfcTagReader
import org.multipaz.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * "Read digital ID" screen, opened by the RMS web page through RmsAndroid.readDigitalId().
 *
 * Two ways in, both live at once:
 *   - tap: hold the customer's phone to the back of this device (NFC),
 *   - QR: scan the code the wallet shows with the hardware scanner (it types "mdoc:..." into a hidden field).
 * The result goes back to MainActivity through [lastResult] and on to the page as an 'rms-digital-id' event.
 */
class DigitalIdActivity : Activity() {
    companion object {
        /** Read once by MainActivity.onActivityResult. Kept out of the Intent because of the portrait's size. */
        @JvmStatic @Volatile var lastResult: String? = null
        private const val PERMISSION_REQUEST = 301
        private const val BLUETOOTH_REQUEST = 302

        @JvmStatic fun support(context: Context): JSONObject {
            val o = JSONObject()
            val pm = context.packageManager
            o.put("version", 1)
            o.put("nfc", pm.hasSystemFeature(PackageManager.FEATURE_NFC) && NfcAdapter.getDefaultAdapter(context) != null)
            o.put("ble", pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
            o.put("qr", true)
            return o
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var hint: TextView
    private lateinit var progress: ProgressBar
    private lateinit var wedge: EditText
    private var nfcJob: Job? = null
    private var reading = false
    private var finished = false
    private var askedForBluetooth = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_digital_id)
        status = findViewById(R.id.digitalIdStatus)
        hint = findViewById(R.id.digitalIdHint)
        progress = findViewById(R.id.digitalIdProgress)
        wedge = findViewById(R.id.digitalIdWedge)
        findViewById<Button>(R.id.digitalIdCancel).setOnClickListener { finishWith(null) }
        lastResult = null
        initializeApplication(applicationContext)

        // The hardware scanner types the QR text here. No soft keyboard; a pause in typing ends the scan.
        wedge.showSoftInputOnFocus = false
        wedge.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(wedgeDone)
                handler.postDelayed(wedgeDone, 350)
            }
        })

        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST) else ready()
    }

    private val wedgeDone = Runnable {
        val text = wedge.text.toString().trim()
        wedge.setText("")
        if (text.isEmpty() || reading) return@Runnable
        val engagement = DigitalIdReader.engagementFromQr(text)
        if (engagement == null) {
            status.text = "That code is not a digital ID. Ask the customer for the QR code in their wallet app."
            return@Runnable
        }
        nfcJob?.cancel()
        run(engagement)
    }

    private fun neededPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_REQUEST) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) ready()
        else finishWith(DigitalIdReader.fail(JSONObject(), "no_bluetooth_permission", "This device needs the Nearby devices (Bluetooth) permission to read a digital ID. Allow it in Settings > Apps > DFI Rentals RMS > Permissions."))
    }

    private fun ready() {
        val bluetooth = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (bluetooth == null) {
            finishWith(DigitalIdReader.fail(JSONObject(), "bluetooth_off", "This device has no Bluetooth, so it cannot read a digital ID."))
            return
        }
        if (!bluetooth.isEnabled) {
            // Android's own "turn on Bluetooth?" prompt. We come back through onActivityResult.
            if (!askedForBluetooth) {
                askedForBluetooth = true
                status.text = "Bluetooth is off. Allow it to be turned on to read the ID"
                try {
                    startActivityForResult(android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE), BLUETOOTH_REQUEST)
                    return
                } catch (_: Throwable) {}
            }
            finishWith(DigitalIdReader.fail(JSONObject(), "bluetooth_off", "Turn on Bluetooth on this device, then try again. The ID is sent over Bluetooth."))
            return
        }
        wedge.requestFocus()
        val nfc = NfcAdapter.getDefaultAdapter(this)
        if (nfc == null) {
            hint.text = "Ask the customer to show the QR code for their ID in their wallet app, then scan it with this device's scanner."
            status.text = "Ready to scan the QR code"
            return
        }
        if (!nfc.isEnabled) {
            hint.text = "NFC is off on this device, so tapping will not work. Ask the customer to show the QR code for their ID, then scan it with this device's scanner."
            status.text = "Ready to scan the QR code"
            return
        }
        status.text = "Ready. Hold the phone still against the back of this device until it buzzes, or scan its QR code"
        startNfc(nfc)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BLUETOOTH_REQUEST) handler.postDelayed({ if (!finished) ready() }, 600)
    }

    /** Waits for a tap, does the NFC handover, and hands the session to [run]. */
    private fun startNfc(adapter: NfcAdapter) {
        val reader = ActivityNfcReader(adapter)
        nfcJob = scope.launch {
            while (!reading && !finished) {
                try {
                    val scan = reader.scanMdocReader(
                        message = null,
                        options = MdocTransportOptions(),
                        handoverOptions = MdocReaderNfcHandoverOptions(),
                        selectConnectionMethod = { methods -> methods.first() },
                        negotiatedHandoverConnectionMethods = listOf(
                            MdocConnectionMethodBle(
                                supportsPeripheralServerMode = false,
                                supportsCentralClientMode = true,
                                peripheralServerModeUuid = null,
                                centralClientModeUuid = UUID.randomUUID(),
                            )
                        ),
                        nfcScanOptions = NfcScanOptions(),
                        context = Dispatchers.IO,
                    )
                    if (scan != null && !reading) {
                        run(DigitalIdReader.Engagement(scan.encodedDeviceEngagement, scan.handover, scan.transport, "nfc"))
                        break
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    android.util.Log.w("DigitalIdActivity", "NFC scan failed, listening again", e)
                    if (!reading) status.text = if (e is NfcTagLostException)
                        "The phone moved away too soon. Ask the customer to close the ID and open it again, then hold the top of their phone still against the back of this device until it buzzes"
                    else "That tap did not work. Ask the customer to close the ID and open it again, then hold the top of their phone still against the back of this device"
                }
            }
        }
    }

    private fun run(engagement: DigitalIdReader.Engagement) {
        if (reading) return
        reading = true
        buzz()
        progress.visibility = View.VISIBLE
        status.text = "Connecting to the phone"
        try { NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this) } catch (_: Throwable) {}
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                DigitalIdReader.read(applicationContext, engagement) { message -> handler.post { status.text = message } }
            }
            finishWith(result)
        }
    }

    private fun buzz() {
        try {
            (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Throwable) {}
    }

    /** null = the tech cancelled. */
    private fun finishWith(result: JSONObject?) {
        if (finished) return
        finished = true
        lastResult = (result ?: DigitalIdReader.fail(JSONObject(), "cancelled", "Cancelled.")).toString()
        setResult(RESULT_OK)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { finishWith(null) }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this) } catch (_: Throwable) {}
        scope.cancel()
        super.onDestroy()
    }

    /**
     * The library's own NFC reader shows a Compose dialog; this one drives Android reader mode straight from
     * this activity so the app does not need Compose. Same flags and tag handling as the library's dialog.
     */
    private inner class ActivityNfcReader(private val adapter: NfcAdapter) : NfcTagReader {
        override val external = false
        override val dialogAlwaysShown = false
        override val dialogNeverShown = true

        override suspend fun <T : Any> scan(
            message: String?,
            tagInteractionFunc: suspend (tag: NfcIsoTag) -> T?,
            options: NfcScanOptions,
            context: CoroutineContext,
        ): T = try {
            suspendCancellableCoroutine { continuation: CancellableContinuation<T> ->
                adapter.enableReaderMode(
                    this@DigitalIdActivity,
                    { tag: Tag? -> onTag(tag, tagInteractionFunc, continuation, context) },
                    NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                        NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                    null,
                )
            }
        } finally {
            try { adapter.disableReaderMode(this@DigitalIdActivity) } catch (_: Throwable) {}
        }

        private fun <T : Any> onTag(tag: Tag?, interact: suspend (NfcIsoTag) -> T?, continuation: CancellableContinuation<T>, context: CoroutineContext) {
            if (tag == null || !continuation.isActive) return
            if (!tag.techList.contains(IsoDep::class.java.name)) return
            val isoDep = IsoDep.get(tag) ?: return
            try {
                isoDep.connect()
                isoDep.timeout = 20_000
                handler.post { if (!reading) status.text = "Reading. Keep holding the phone still" }
                // Reader-mode callbacks run on their own thread and must not return until the tag is done with.
                val result = runBlocking { interact(NfcIsoTagAndroid(isoDep, context) { }) }
                if (result != null && continuation.isActive) continuation.resume(result)
            } catch (e: NfcTagLostException) {
                // The phone moved away mid-tap. It may already have taken our Bluetooth details and be trying to
                // connect to a session we never finished setting up, so this scan cannot be reused: fail it and
                // let the loop start a fresh one (new Bluetooth id).
                if (continuation.isActive) continuation.resumeWithException(e)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
        }
    }
}

package com.dfirentals.rms.digitalid

import android.content.Context
import android.util.Base64
import com.dfirentals.rms.R
import kotlinx.io.bytestring.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.multipaz.cbor.Bstr
import org.multipaz.cbor.Cbor
import org.multipaz.cbor.DataItem
import org.multipaz.cbor.Simple
import org.multipaz.cbor.Tagged
import org.multipaz.cbor.buildCborArray
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.X509Cert
import org.multipaz.mdoc.connectionmethod.MdocConnectionMethod
import org.multipaz.mdoc.engagement.DeviceEngagement
import org.multipaz.mdoc.request.buildDeviceRequest
import org.multipaz.mdoc.response.DeviceResponse
import org.multipaz.mdoc.role.MdocRole
import org.multipaz.mdoc.sessionencryption.SessionEncryption
import org.multipaz.mdoc.transport.MdocTransport
import org.multipaz.mdoc.transport.MdocTransportFactory
import org.multipaz.mdoc.transport.MdocTransportOptions
import org.multipaz.storage.ephemeral.EphemeralStorage
import org.multipaz.trustmanagement.TrustManager
import org.multipaz.trustmanagement.TrustMetadata
import org.multipaz.util.Constants
import kotlin.time.Clock

/**
 * Reads a mobile driver's licence (ISO 18013-5) from a customer's phone and checks it.
 *
 * The phone hands over connection details by NFC tap or QR code ("engagement"), the licence data then comes
 * over Bluetooth, and three things are checked before anything is trusted:
 *   1. the data is signed by the issuer and unchanged (issuer signature + per-field digests),
 *   2. the phone presenting it holds the key the issuer bound the licence to (so a copy cannot be replayed),
 *   3. the issuer's certificate chains to a state root we ship in the app (res/raw/iaca_*.pem).
 * A licence that passes 1 and 2 but not 3 is reported as "issuer not on our list", never as verified.
 */
object DigitalIdReader {
    const val MDL_DOCTYPE = "org.iso.18013.5.1.mDL"
    const val MDL_NAMESPACE = "org.iso.18013.5.1"

    /** What we ask the phone for. `true` = we keep it (shown to the customer on their consent screen). */
    private val REQUESTED = mapOf(
        "family_name" to true,
        "given_name" to true,
        "expiry_date" to true,
        "issuing_authority" to true,
        "issuing_country" to true,
        // Shown to the tech to compare with the person in front of them, then dropped.
        "portrait" to false,
    )

    /** State roots shipped with the app. Add a state by adding its published IACA root here. */
    private val ROOTS = listOf(
        // https://trust.dmv.ca.gov/certificates/ca-dmv-iaca-root-ca-crt.cer (valid to 2033-01-07)
        Triple(R.raw.iaca_us_ca, "California DMV", "US-CA"),
    )

    @Volatile private var trustManager: TrustManager? = null

    private suspend fun trust(context: Context): TrustManager {
        trustManager?.let { return it }
        val tm = TrustManager(EphemeralStorage(), "rms-issuers")
        for ((res, name, _) in ROOTS) {
            val pem = context.resources.openRawResource(res).bufferedReader().use { it.readText() }
            tm.addX509Cert(X509Cert.fromPem(pem), TrustMetadata(displayName = name))
        }
        trustManager = tm
        return tm
    }

    class Engagement(
        val encodedDeviceEngagement: ByteString,
        /** Simple.NULL for a QR code, the NFC handover structure for a tap. */
        val handover: DataItem,
        /** Set for a tap (the library already built the transport); null for a QR code. */
        val transport: MdocTransport?,
        val how: String,
    )

    /** Runs one read. Never throws for an ordinary failure: the JSON says what happened. */
    suspend fun read(context: Context, engagement: Engagement, onStatus: (String) -> Unit): JSONObject {
        val out = JSONObject()
        out.put("engagement", engagement.how)
        out.put("read_at", System.currentTimeMillis())
        try {
            val deviceEngagement = DeviceEngagement.fromDataItem(Cbor.decode(engagement.encodedDeviceEngagement.toByteArray()))
            val eReaderKey = Crypto.createEcPrivateKey(deviceEngagement.eDeviceKey.curve)
            val encodedEReaderKey = Cbor.encode(eReaderKey.publicKey.toCoseKey().toDataItem())
            val encodedSessionTranscript = Cbor.encode(
                buildCborArray {
                    add(Tagged(24, Bstr(engagement.encodedDeviceEngagement.toByteArray())))
                    add(Tagged(24, Bstr(encodedEReaderKey)))
                    add(engagement.handover)
                }
            )
            val sessionTranscript = Cbor.decode(encodedSessionTranscript)
            val deviceRequest = buildDeviceRequest(sessionTranscript = sessionTranscript) {
                addDocRequest(docType = MDL_DOCTYPE, nameSpaces = mapOf(MDL_NAMESPACE to REQUESTED), docRequestInfo = null)
            }
            val encodedDeviceRequest = Cbor.encode(deviceRequest.toDataItem())

            val transport = engagement.transport ?: run {
                val methods = MdocConnectionMethod.disambiguate(deviceEngagement.connectionMethods, MdocRole.MDOC_READER)
                if (methods.isEmpty()) return fail(out, "no_transport", "The phone did not offer a way to send the ID.")
                MdocTransportFactory.Default.createTransport(methods.first(), MdocRole.MDOC_READER, MdocTransportOptions())
            }
            val session = SessionEncryption(MdocRole.MDOC_READER, eReaderKey, deviceEngagement.eDeviceKey, encodedSessionTranscript)

            val encodedResponse: ByteArray?
            try {
                onStatus("Connecting to the phone")
                // A phone that walked out of Bluetooth range, or gave up, would otherwise leave this spinning forever.
                val connected = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                    transport.open(deviceEngagement.eDeviceKey)
                    transport.sendMessage(session.encryptMessage(encodedDeviceRequest, null))
                    true
                }
                if (connected == null) return fail(out, "timeout", "Could not connect to the phone over Bluetooth. Ask the customer to close the ID and open it again, then try once more.")
                onStatus("Waiting for the customer to approve on their phone")
                val sessionData = kotlinx.coroutines.withTimeoutOrNull(90_000) { transport.waitForMessage() }
                    ?: return fail(out, "timeout", "The phone did not answer. Ask the customer to approve the request on their phone, then try once more.")
                if (sessionData.isEmpty()) return fail(out, "declined", "The phone closed the connection without sending the ID.")
                val (message, status) = session.decryptMessage(sessionData)
                encodedResponse = message
                if (status != Constants.SESSION_DATA_STATUS_SESSION_TERMINATION) {
                    try { transport.sendMessage(SessionEncryption.encodeStatus(Constants.SESSION_DATA_STATUS_SESSION_TERMINATION)) } catch (_: Throwable) {}
                }
                if (message == null) return fail(out, "declined", "The customer did not share the ID (status ${status ?: "none"}).")
            } finally {
                try { transport.close() } catch (_: Throwable) {}
            }

            onStatus("Checking the ID")
            val response = DeviceResponse.fromDataItem(Cbor.decode(encodedResponse!!))
            // Issuer signature, field digests, validity window and device binding. Throws if any fails.
            try {
                response.verify(sessionTranscript = sessionTranscript, eReaderKey = AsymmetricKey.AnonymousExplicit(privateKey = eReaderKey))
            } catch (e: Throwable) {
                return fail(out, "invalid", "The ID did not pass its signature checks: ${e.message ?: e.javaClass.simpleName}")
            }
            val document = response.documents.firstOrNull { it.docType == MDL_DOCTYPE }
                ?: return fail(out, "no_document", "The phone did not send a driver's licence or state ID.")

            val trustResult = trust(context).verify(document.issuerCertChain.certificates, Clock.System.now())
            val issuerName = if (trustResult.isTrusted) trustResult.trustPoints.firstOrNull()?.metadata?.displayName else null
            val items = document.issuerNamespaces.data[MDL_NAMESPACE] ?: emptyMap()
            fun text(name: String): String? = items[name]?.dataElementValue?.let { v ->
                try { v.asTstr } catch (_: Throwable) { try { v.asDateString.toString() } catch (_: Throwable) { try { v.asTagged.asTstr } catch (_: Throwable) { null } } }
            }

            out.put("signature_valid", true)
            out.put("issuer_trusted", trustResult.isTrusted)
            out.put("issuer_name", issuerName ?: JSONObject.NULL)
            out.put("issuer_certificate_subject", document.issuerCertChain.certificates.last().subject.name)
            out.put("doc_type", document.docType)
            out.put("given_name", text("given_name") ?: JSONObject.NULL)
            out.put("family_name", text("family_name") ?: JSONObject.NULL)
            out.put("expiry_date", text("expiry_date") ?: JSONObject.NULL)
            out.put("issuing_authority", text("issuing_authority") ?: JSONObject.NULL)
            out.put("issuing_country", text("issuing_country") ?: JSONObject.NULL)
            out.put("valid_until", document.mso.validUntil.toString())
            val portrait = try { items["portrait"]?.dataElementValue?.asBstr } catch (_: Throwable) { null }
            if (portrait != null && portrait.size > 3) {
                // JPEG starts FF D8 FF; some issuers send JPEG 2000, which a web page cannot draw.
                val jpeg = portrait[0] == 0xFF.toByte() && portrait[1] == 0xD8.toByte()
                out.put("portrait_mime", if (jpeg) "image/jpeg" else "image/jp2")
                if (jpeg) out.put("portrait_base64", Base64.encodeToString(portrait, Base64.NO_WRAP))
            }
            val missing = JSONArray()
            for (name in REQUESTED.keys) if (!items.containsKey(name)) missing.put(name)
            out.put("not_shared", missing)
            out.put("ok", true)
            if (!trustResult.isTrusted) {
                out.put("error", "issuer_not_listed")
                out.put("message", "This ID is genuine-looking but its issuer is not on our list of states yet.")
            }
            return out
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            android.util.Log.w("DigitalIdReader", "read failed", e)
            return fail(out, "failed", e.message ?: e.javaClass.simpleName)
        }
    }

    fun fail(out: JSONObject, code: String, message: String): JSONObject {
        out.put("ok", false)
        out.put("error", code)
        out.put("message", message)
        return out
    }

    /** `mdoc:<base64url device engagement>` as shown in a wallet's QR code. */
    fun engagementFromQr(text: String): Engagement? {
        val t = text.trim()
        if (!t.startsWith("mdoc:", ignoreCase = true)) return null
        return try {
            val bytes = Base64.decode(t.substring(5).trimStart('/'), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            Engagement(ByteString(bytes), Simple.NULL, null, "qr")
        } catch (_: Throwable) { null }
    }
}

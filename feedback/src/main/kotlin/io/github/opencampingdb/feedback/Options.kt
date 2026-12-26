package io.github.opencampingdb.feedback

import java.util.UUID
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * How a [FeedbackClient] or [PhotoClient] reaches its intake.
 *
 * The calls the app gives run away from the main thread. What one throws is
 * taken as written below, and never stops the queue.
 */
public class FeedbackOptions(
    /** The intake's base address, such as `https://feedback.example.org`. */
    public val endpoint: String,
    /** The app key, given by whoever runs the intake. */
    public val appKey: String,
    /** The version of the app that is sending. */
    public val appVersion: String,
    /** Where the queue and device id are kept, such as `FileFeedbackStorage(context)`. */
    public val storage: FeedbackStorage,
    public val transport: FeedbackTransport = HttpTransport(),
    /** The longest wait for one request, and for one attestation. Past it the item is tried again later. A photo upload has half an hour instead. */
    public val timeout: Duration = 30.seconds,
    /** The most items kept. Past it the oldest is dropped, but never a request to erase something. */
    public val maxQueueLength: Int = 100,
    /** Items older than this are dropped unsent. */
    public val maxQueueAge: Duration = 30.days,
    /** The start of each storage key. `ocdb.feedback` or `ocdb.photos` by default. */
    public val storagePrefix: String? = null,
    /** The most items sent in one request, from 1 to 50. */
    public val maxBatchSize: Int = 50,
    /** The device id to send, a UUID, in place of the one kept in storage. For a server that sends for many installs. */
    public val deviceId: String? = null,
    /**
     * Proves the install to an intake whose app key needs attestation. Called
     * for each request with the exact body and its SHA-256. Give back
     * `x-attest-platform: android` and `x-attest-token`, a Play Integrity
     * token for a standard request with the SHA-256 as its request hash. When it
     * throws, the item stays queued.
     */
    public val attest: (suspend (AttestationRequest) -> Map<String, String>)? = null,
    /** Called when the intake refuses an attestation. The item stays queued. */
    public val onAttestationRejected: (suspend (AttestationRefusal) -> Unit)? = null,
    /** Gives a Cloudflare Turnstile token for an app key that needs a human check, made with the body's SHA-256 as its `cData`. Each token works once. */
    public val humanCheck: (suspend (AttestationRequest) -> String)? = null,
    /** Called once for each queued item when it is sent or dropped, by the call that queued it or a later `flush`. Match it to the app's own record by `ref`. Two calls can overlap, when two calls of the client settle items at once. */
    public val onAnswered: (suspend (Answer) -> Unit)? = null,
    /** Called when the stored queue cannot be read, with the storage key its text was moved to. The queue starts again empty. */
    public val onQueueUnreadable: (suspend (String) -> Unit)? = null,
) {
    // Fixed by tests.
    internal var now: () -> Long = System::currentTimeMillis
    internal var makeUuid: () -> String = { UUID.randomUUID().toString() }
    internal var random: () -> Double = Random::nextDouble

    internal fun check() {
        val problem = when {
            maxBatchSize !in 1..50 -> "maxBatchSize must be a whole number from 1 to 50"
            !isIntakeEndpoint(endpoint) -> "endpoint must be an https URL with no user name, password, query or fragment (http only on localhost, 127.0.0.1 or [::1])"
            timeout <= Duration.ZERO -> "timeout must be above 0"
            deviceId != null && !Validation.uuid.matches(deviceId) -> "deviceId must be a UUID"
            appKey.isEmpty() -> "appKey is required"
            appVersion.isEmpty() -> "appVersion is required"
            else -> return
        }
        throw FeedbackException.Options(problem)
    }

    internal companion object {
        private const val PATH = "(?:/[^\\s?#@\\\\\\u0000-\\u001f\\u007f]*)?$"
        private const val LABEL = "[a-z0-9](?:[a-z0-9\\-]{0,61}[a-z0-9])?"
        private val secure = Pattern("^https://((?:$LABEL\\.)*$LABEL)(?::(\\d{1,5}))?$PATH", ignoresCase = true)
        private val local = Pattern("^http://(?:localhost|127\\.0\\.0\\.1|\\[::1\\])(?::(\\d{1,5}))?$PATH", ignoresCase = true)
        private val number = Pattern("^(?:\\d+|0x[0-9a-f]*)$", ignoresCase = true)

        /** Whether requests may be sent to an address: https to a named host, or http to this device. */
        fun isIntakeEndpoint(endpoint: String): Boolean {
            if (endpoint.length > 2048) return false
            val named = secure.first(endpoint)
            // A host whose last label is a number is an IP address.
            if (named != null && number.matches(named.groups[1]!!.substringAfterLast('.'))) return false
            val found = named ?: local.first(endpoint) ?: return false
            return found.groups.last()?.let { it.toInt() in 1..65535 } ?: true
        }
    }
}

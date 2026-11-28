package com.caller

import com.caller.security.*
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.telephony.SubscriptionManager
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CallMade
import androidx.compose.material.icons.filled.CallMissed
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AccountDeviceRegistration(
    val accountId: String,
    val deviceId: String,
    val deviceName: String,
    val verifiedNumbers: List<String>,
    val lastSyncTimestamp: Long = 0L,
    val isCurrentDevice: Boolean = false,
    // Peer's current Tailscale IPv4 (100.64.0.0/10), learned automatically; empty if unknown.
    val tailscaleIp: String = ""
)

data class SyncedCallRecord(
    val remoteNumber: String,
    val contactName: String,
    val callTypeInt: Int,
    val timestamp: Long,
    val durationSec: Long,
    val sourceDeviceId: String,
    val sourceDeviceName: String
)

/**
 * How often linked devices are synced while the phone is in use (display on): as quick as before. What drained the
 * battery was the same sync running all day and night - display off, and with no device linked at all (a network request,
 * a call-log read and Recents reloads every 45 s for nothing).
 */
internal const val PERIODIC_SYNC_INTERVAL_MS = 45_000L

/**
 * Whether the periodic sync runs now: only with a linked device to sync with, and only while the display is on. While
 * the display is off nothing polls; the linked phone still pushes its new calls straight to this one when it can reach
 * it, and the moment the display comes on (or the app is opened) a sync runs at once (shouldSyncOnEvent).
 */
internal fun shouldRunPeriodicSync(hasLinkedDevice: Boolean, displayOn: Boolean): Boolean = hasLinkedDevice && displayOn

/** Event syncs (display on, app opened) closer together than this are merged: one sync, not a burst. */
internal const val EVENT_SYNC_MIN_GAP_MS = 15_000L

/**
 * Whether an event (display switched on, app opened) syncs right away, so the user sees the linked phone's latest calls
 * the moment they look: with a linked device, unless a sync ran less than EVENT_SYNC_MIN_GAP_MS ago.
 */
internal fun shouldSyncOnEvent(hasLinkedDevice: Boolean, msSinceLastSyncStart: Long): Boolean =
    hasLinkedDevice && msSinceLastSyncStart >= EVENT_SYNC_MIN_GAP_MS

object AccountDeviceHistoryManager {
    private const val TAG = "AccountDeviceHistory"
    private const val PREFS_NAME = "account_device_history_prefs"
    private const val KEY_ACCOUNT_ID = "account_id"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_VERIFIED_NUMBERS_JSON = "verified_numbers_json"
    private const val KEY_PEER_DEVICES_JSON = "peer_devices_json"
    private const val KEY_SYNCED_CALLS_JSON = "synced_calls_history_json"
    private const val KEY_FILTERING_ENABLED = "multi_device_filtering_enabled"
    private const val KEY_MERGE_TO_NATIVE_LOG = "merge_synced_to_native_call_log"
    private const val KEY_LAST_ACCOUNT_SYNC_MS = "last_account_sync_ms"
    private const val KEY_LAST_CLOUD_STATUS = "last_cloud_status"
    private const val KEY_LAST_CLOUD_OK_MS = "last_cloud_ok_ms"
    private const val KEY_LAST_PUBLISHED_ROSTER_SIG = "last_published_roster_sig"
    private const val KEY_LAST_PUBLISHED_CALLS_SIG = "last_published_calls_sig"
    private const val KEY_NATIVE_LOG_CLEANED = "native_log_peer_cleanup_v2"
    // Private sync channels: one per 6-digit pairing, so a phone linked to two others never joins them together.
    private const val KEY_LINK_ACCOUNT_IDS = "link_account_ids_json"
    private const val LINK_ACCOUNT_PREFIX = "link_"
    // Which way each private link shares call history on this phone ("<linkId>:SOURCE,<linkId>:RECEIVER"); see LinkRole.
    private const val KEY_LINK_ROLES = "link_roles_v1"
    // Trust-store ids of phones that joined one of MY pairing codes: they may read my calls, they are not my sources.
    private const val KEY_RECEIVER_ONLY_PEERS = "receiver_only_peers_v1"
    private const val KEY_REMOVED_PEERS_JSON = "removed_peers_json"
    // ntfy.sh keeps a message of up to 4096 bytes as text for 12 h. A larger body is stored as a file attachment that
    // expires after 3 h and whose message text is only "You received a file", which cloudGet cannot read. Stay under it.
    private const val CLOUD_MAX_BODY_BYTES = 4_000
    private const val CLOUD_MAX_OWN_CALLS = 80

    private const val ACCOUNT_CLOUD_BUCKET_URL = "https://ntfy.sh/caller_kv_"

    @Volatile private var rateLimit429UntilMs: Long = 0L

    private fun isRateLimitActive(): Boolean = System.currentTimeMillis() < rateLimit429UntilMs

    private fun markRateLimited(backoffMs: Long = 300_000L) {
        rateLimit429UntilMs = System.currentTimeMillis() + backoffMs
        Log.w(TAG, "ntfy.sh rate limited (HTTP 429); backing off for ${backoffMs / 1000}s")
    }

    private fun computeRosterSignature(rosterJson: JSONObject): String {
        val devArr = rosterJson.optJSONArray("devices") ?: JSONArray()
        val devTokens = mutableListOf<String>()
        for (i in 0 until devArr.length()) {
            val d = devArr.optJSONObject(i) ?: continue
            devTokens.add("${d.optString("deviceId")}_${d.optString("deviceName")}")
        }
        devTokens.sort()
        return Crypto.sha256Hex(devTokens.joinToString(";").toByteArray(Charsets.UTF_8)).take(16)
    }

    private fun computeOwnCallsSignature(ownCalls: List<SyncedCallRecord>): String {
        val tokens = ownCalls.map { "${it.timestamp}_${it.remoteNumber}_${it.durationSec}_${it.callTypeInt}" }
        // The format tag makes every phone upload its document once more after this change: the documents it uploaded
        // before are oversized attachments that nobody can read.
        return Crypto.sha256Hex(("small_docs|" + tokens.joinToString(";")).toByteArray(Charsets.UTF_8)).take(16)
    }

    private fun isPublishNeeded(context: Context, prefKey: String, currentSignature: String): Boolean {
        val prefs = getPrefs(context)
        val lastSig = prefs.getString(prefKey, null)
        val lastPubMs = prefs.getLong("${prefKey}_ms", 0L)
        val now = System.currentTimeMillis()

        if (lastSig != currentSignature) return true
        if (now - lastPubMs > 12 * 3600 * 1000L) return true // Refresh publish every 12 hours
        return false
    }

    private fun recordPublishedSignature(context: Context, prefKey: String, signature: String) {
        val now = System.currentTimeMillis()
        getPrefs(context).edit()
            .putString(prefKey, signature)
            .putLong("${prefKey}_ms", now)
            .apply()
    }

    private fun cloudTopicUrl(key: String): String {
        val cleanKey = key.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return "$ACCOUNT_CLOUD_BUCKET_URL$cleanKey"
    }

    private const val TCP_SYNC_PORT = 8902
    private const val UDP_DISCOVERY_PORT = 8903
    // Direct sync over Tailscale crosses the internet (possibly via a DERP relay), so allow more time than LAN.
    private const val TAILSCALE_CONNECT_TIMEOUT_MS = 6000
    private const val TAILSCALE_READ_TIMEOUT_MS = 8000
    // A peer counts as reachable through the cloud if its own uploaded document is this fresh. A phone uploads only when
    // its calls change and at least every 12 h (isPublishNeeded), so anything older than that is stale data.
    private const val CLOUD_FRESH_WINDOW_MS = 12 * 3600 * 1000L + 15 * 60 * 1000L
    // Key used when a peer completed a direct sync but did not identify itself (older app build).
    private const val UNKNOWN_PEER_KEY = "?"
    private const val MAX_STORED_SYNCED_CALLS = 300

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineRunning = AtomicBoolean(false)
    private val syncInProgress = AtomicBoolean(false)
    // deviceId -> time of the last direct (LAN or Tailscale) TCP sync that actually completed, in either direction.
    private val lastDirectSyncMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // account key + peer id -> last time all alternative topic names of a silent peer were probed.
    private val altTopicProbeAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Sealed link documents (CloudDocSeal.kt). A phone seals a link's documents only once the other phone has shown,
    // with a sealed marker of its own, that it can open them: an older build on the other side keeps getting plain ones.
    private const val KEY_CLOUD_SEALED_LINKS = "cloud_sealed_links_v1"
    private const val KEY_LAST_PUBLISHED_SEAL_MARKER = "last_published_seal_marker"
    private val sealMarkerProbeAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val ALT_TOPIC_PROBE_INTERVAL_MS = 10 * 60 * 1000L
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()

    // Reuses the app's own client (P2PServerClient.kt) so cloud sync gets the same DNS fallback
    // (system DNS, then Cloudflare/Google DNS-over-HTTPS) as the name server. Without it, a network
    // that can't or won't resolve kvdb.io silently breaks sync on that network only.
    private val http: OkHttpClient by lazy {
        serverHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun getPrefs(context: Context) =
        p2pContext(context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun addStateListener(listener: () -> Unit) {
        if (!stateListeners.contains(listener)) stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        mainHandler.post {
            stateListeners.forEach { runCatching { it.invoke() } }
        }
    }

    fun getDeviceIdentity(context: Context): DeviceIdentity {
        val file = java.io.File(p2pContext(context).filesDir, "device_identity_v1.key")
        return DeviceIdentity.loadOrCreate(file)
    }

    private fun getTrustStoreIntegrityKey(context: Context): ByteArray {
        val prefs = getPrefs(context)
        var b64Key = prefs.getString("trust_store_integrity_key_v1", null)
        if (b64Key.isNullOrBlank()) {
            val keyFile = java.io.File(p2pContext(context).filesDir, "trust_store_v1.key")
            if (keyFile.exists() && keyFile.length() == 32L) {
                val bytes = keyFile.readBytes()
                b64Key = Crypto.encodeB64(bytes)
                prefs.edit().putString("trust_store_integrity_key_v1", b64Key).apply()
                return bytes
            }
            val newKey = Crypto.randomBytes(32)
            b64Key = Crypto.encodeB64(newKey)
            prefs.edit().putString("trust_store_integrity_key_v1", b64Key).apply()
            runCatching { keyFile.writeBytes(newKey) }
            return newKey
        }
        return Crypto.decodeB64(b64Key)
    }

    fun getTrustStore(context: Context): TrustStore {
        val file = java.io.File(p2pContext(context).filesDir, "trust_store_v1.tsv")
        val key = getTrustStoreIntegrityKey(context)
        return FileTrustStore(file, key)
    }

    fun getPairingHost(context: Context): PairingHost {
        val identity = getDeviceIdentity(context)
        val trustStore = getTrustStore(context)
        return PairingHost(identity, trustStore, getCurrentDeviceName(context))
    }

    fun getAuthenticator(context: Context): SyncAuthenticator {
        val identity = getDeviceIdentity(context)
        val trustStore = getTrustStore(context)
        return SyncAuthenticator(identity, trustStore)
    }

    fun isFilteringEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_FILTERING_ENABLED, true)

    fun setFilteringEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_FILTERING_ENABLED, enabled).apply()
        notifyStateChanged()
    }

    fun getAccountId(context: Context): String {
        val prefs = getPrefs(context)
        var accId = prefs.getString(KEY_ACCOUNT_ID, null)?.trim()
        if (accId.isNullOrBlank()) {
            accId = p2pServerVerifiedNumber(context)
                ?: detectSimPhoneNumbers(context).firstOrNull()
                        ?: "default_account"
            prefs.edit().putString(KEY_ACCOUNT_ID, accId).apply()
        }
        return accId
    }

    /**
     * Cloud bucket / LAN match key of an account id. Link ids ("link_<random hex>") are hashed as they are:
     * the phone-number normalisation would keep only their digits and make them guessable.
     */
    private fun canonicalKeyFor(accountId: String): String {
        val raw = accountId.trim()
        val canonical = if (raw.startsWith(LINK_ACCOUNT_PREFIX)) {
            raw.lowercase(Locale.ROOT)
        } else {
            val snap = buildP2PNumberSnapshot(raw)
            when {
                snap.last10.length == 10 -> snap.last10
                snap.normalized.isNotBlank() -> snap.normalized
                else -> raw.lowercase(Locale.ROOT)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("caller_acct_v2|$canonical".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun getCanonicalAccountKey(context: Context): String = canonicalKeyFor(getAccountId(context))

    private fun newLinkAccountId(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return LINK_ACCOUNT_PREFIX + bytes.joinToString("") { "%02x".format(it) }
    }

    fun getLinkAccountIds(context: Context): List<String> {
        val raw = getPrefs(context).getString(KEY_LINK_ACCOUNT_IDS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.startsWith(LINK_ACCOUNT_PREFIX)) add(id)
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * One cloud key per private link, for sharing spam reports with the paired phones. It is derived differently from
     * [canonicalKeyFor] (which names the public ntfy topics), so knowing a call-sync topic name never gives access to
     * the reports. Only the hash leaves the phone, never the link id.
     */
    fun getLinkSpamShareKeys(context: Context): List<String> = getLinkAccountIds(context).map { linkId ->
        MessageDigest.getInstance("SHA-256")
            .digest("caller_spam_v1|${linkId.trim().lowercase(Locale.ROOT)}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun saveLinkAccountIds(context: Context, ids: List<String>) {
        getPrefs(context).edit().putString(KEY_LINK_ACCOUNT_IDS, JSONArray(ids.distinct()).toString()).apply()
    }

    private fun addLinkAccountId(context: Context, linkId: String) {
        val clean = linkId.trim()
        if (!clean.startsWith(LINK_ACCOUNT_PREFIX)) return
        saveLinkAccountIds(context, getLinkAccountIds(context) + clean)
    }

    /**
     * What this phone is on a private link. Pairing is one-way: the phone that generated the code is the SOURCE of
     * that link (it shares its calls and never reads the other phone's), the phone that entered it is the RECEIVER
     * (it reads the source's calls and shares none through that link). A link made before this rule has no stored
     * role and stays MUTUAL, as it always was: the old records do not say who generated the code, so no direction is
     * guessed and nothing is switched off. Removing the phone and pairing again makes the link one-way.
     */
    private fun linkRole(context: Context, accountId: String): LinkRole {
        if (!accountId.startsWith(LINK_ACCOUNT_PREFIX)) return LinkRole.MUTUAL
        return parseLinkRoles(getPrefs(context).getString(KEY_LINK_ROLES, null).orEmpty())[accountId.trim()] ?: LinkRole.MUTUAL
    }

    private fun setLinkRole(context: Context, linkId: String, role: LinkRole) {
        val clean = linkId.trim()
        if (!clean.startsWith(LINK_ACCOUNT_PREFIX)) return
        val roles = parseLinkRoles(getPrefs(context).getString(KEY_LINK_ROLES, null).orEmpty()) + (clean to role)
        getPrefs(context).edit().putString(KEY_LINK_ROLES, formatLinkRoles(roles)).apply()
    }

    private fun receiverOnlyIds(context: Context): Set<String> =
        getPrefs(context).getString(KEY_RECEIVER_ONLY_PEERS, null).orEmpty().split(',').filter { it.isNotBlank() }.toSet()

    private fun markReceiverOnly(context: Context, ids: Collection<String>) {
        val all = receiverOnlyIds(context) + ids.map { it.trim() }.filter { it.isNotBlank() }
        getPrefs(context).edit().putString(KEY_RECEIVER_ONLY_PEERS, all.joinToString(",")).apply()
    }

    /** A trust-store phone that only joined one of my pairing codes: it reads my calls, it is not one of my sources. */
    private fun isReceiverOnly(context: Context, tp: TrustedPeerRecord): Boolean {
        val ids = receiverOnlyIds(context)
        if (ids.isEmpty()) return false
        return tp.deviceId in ids || (tp.modelDeviceId.isNotBlank() && tp.modelDeviceId in ids) ||
            (tp.fingerprint.isNotBlank() && "dev_" + tp.fingerprint in ids)
    }

    /** The shared (legacy / manually signed-in) account first, then one private account per direct link. */
    private fun getAllAccountIds(context: Context): List<String> =
        (listOf(getAccountId(context)) + getLinkAccountIds(context)).distinct()

    /** The linked phones that belong to exactly this account, never the whole peer list. */
    private fun peersInAccount(context: Context, accountId: String): List<AccountDeviceRegistration> {
        val myDeviceId = getCurrentDeviceId(context)
        val primary = getAccountId(context)
        return getPeerDevices(context).filter {
            it.deviceId.isNotBlank() && it.deviceId != myDeviceId &&
                (it.accountId == accountId || (accountId == primary && it.accountId.isBlank()))
        }
    }

    /**
     * Whether this phone may sync through [accountId]. Everyone holding a private link id was paired by code. For the
     * shared Account ID the phone must already be a registered or trusted peer: the same ID alone is not a pairing.
     */
    private fun isPairedForAccount(context: Context, accountId: String, deviceId: String, deviceName: String): Boolean {
        if (accountId.startsWith(LINK_ACCOUNT_PREFIX)) return true
        if (deviceId.isBlank()) return false
        if (peersInAccount(context, accountId).any {
                it.deviceId == deviceId || (deviceName.isNotBlank() && it.deviceName.equals(deviceName, ignoreCase = true))
            }) return true
        return runCatching {
            getTrustStore(context).getAllApprovedPeers().any {
                (it.deviceId == deviceId || it.modelDeviceId == deviceId || "dev_" + it.fingerprint == deviceId) &&
                    !isReceiverOnly(context, it)
            }
        }.getOrDefault(false)
    }

    /** Which of my accounts a peer is linked through; the shared account for legacy peers. */
    private fun accountIdForPeer(context: Context, peer: AccountDeviceRegistration): String {
        val all = getAllAccountIds(context)
        return peer.accountId.takeIf { it in all } ?: all.first()
    }

    /** Link accounts whose phone was removed would only cost cloud requests, so drop them. */
    private fun pruneUnusedLinkAccounts(context: Context) {
        val links = getLinkAccountIds(context)
        if (links.isEmpty()) return
        val used = getPeerDevices(context).map { it.accountId }.toSet()
        // A link this phone generated stays while its receiver reads it, although the receiver is not listed as a peer.
        val keep = links.filter { keepLinkWhenPruning(linkRole(context, it), it in used) }
        if (keep.size != links.size) saveLinkAccountIds(context, keep)
    }

    /** Removing a phone also forgets the calls it had shared, so unlinking really removes them. */
    private fun purgeSyncedCallsFrom(context: Context, deviceId: String, deviceName: String = "") {
        val all = getSyncedCallHistory(context)
        val kept = all.filterNot {
            it.sourceDeviceId == deviceId ||
                (deviceName.isNotBlank() && it.sourceDeviceName.equals(deviceName, ignoreCase = true))
        }
        if (kept.size == all.size) return
        val arr = JSONArray()
        kept.forEach { c ->
            arr.put(JSONObject().apply {
                put("remoteNumber", c.remoteNumber)
                put("contactName", c.contactName)
                put("callTypeInt", c.callTypeInt)
                put("timestamp", c.timestamp)
                put("durationSec", c.durationSec)
                put("sourceDeviceId", c.sourceDeviceId)
                put("sourceDeviceName", c.sourceDeviceName)
            })
        }
        getPrefs(context).edit().putString(KEY_SYNCED_CALLS_JSON, arr.toString()).apply()
    }

    private fun publishSigKey(base: String, accountKey: String, isPrimary: Boolean): String =
        if (isPrimary) base else "${base}_$accountKey"

    // Phones the user removed. Without this a removed phone comes straight back: the trust store lists it again, and
    // every shared roster or direct-sync snapshot that still names it adds it to the peer list.
    private fun removedPeerKeys(context: Context): Set<String> {
        val raw = getPrefs(context).getString(KEY_REMOVED_PEERS_JSON, null).orEmpty()
        if (raw.isBlank()) return emptySet()
        return runCatching {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i)
                    if (k.isNotBlank()) add(k)
                }
            }
        }.getOrDefault(emptySet())
    }

    private fun saveRemovedPeerKeys(context: Context, keys: Set<String>) {
        getPrefs(context).edit().putString(KEY_REMOVED_PEERS_JSON, JSONArray(keys.toList()).toString()).apply()
    }

    /** A phone is matched by id and by name, because the same phone shows up under several ids. */
    private fun peerRemovalKeys(deviceId: String, deviceName: String): List<String> = buildList {
        if (deviceId.isNotBlank()) add("id:" + deviceId.trim())
        if (deviceName.isNotBlank()) add("name:" + deviceName.trim().lowercase(Locale.ROOT))
    }

    private fun isPeerRemoved(context: Context, deviceId: String, deviceName: String): Boolean {
        val removed = removedPeerKeys(context)
        return removed.isNotEmpty() && peerRemovalKeys(deviceId, deviceName).any { it in removed }
    }

    private fun markPeerRemoved(context: Context, deviceId: String, deviceName: String) {
        saveRemovedPeerKeys(context, removedPeerKeys(context) + peerRemovalKeys(deviceId, deviceName))
    }

    /** Pairing the phone again is the only thing that undoes a removal. */
    private fun clearPeerRemoved(context: Context, deviceId: String, deviceName: String) {
        val removed = removedPeerKeys(context)
        val drop = peerRemovalKeys(deviceId, deviceName).toSet()
        if (removed.any { it in drop }) saveRemovedPeerKeys(context, removed - drop)
    }

    /** The name a direct-sync snapshot gives to one of its devices (snapshots carry no top-level name). */
    private fun snapshotDeviceName(root: JSONObject, deviceId: String): String {
        if (deviceId.isBlank()) return ""
        val arr = root.optJSONArray("devices") ?: return ""
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            if (d.optString("deviceId") == deviceId) return d.optString("deviceName").trim()
        }
        return ""
    }

    fun setAccountId(context: Context, accountId: String) {
        val clean = accountId.trim()
        if (clean.isBlank()) return
        getPrefs(context).edit().putString(KEY_ACCOUNT_ID, clean).apply()
        notifyStateChanged()
        syncAccountNow(context, showToast = true)
    }

    fun getCurrentDeviceId(context: Context): String {
        val prefs = getPrefs(context)
        var devId = prefs.getString(KEY_DEVICE_ID, null)
        if (devId.isNullOrBlank()) {
            devId = "dev_" + Build.MODEL.replace(Regex("[^A-Za-z0-9]"), "") + "_" + (System.currentTimeMillis() % 100000)
            prefs.edit().putString(KEY_DEVICE_ID, devId).apply()
        }
        return devId
    }

    // =========================================================================
    // Tailscale peer addressing
    // =========================================================================

    /** True only for IPv4 addresses in Tailscale's CGNAT range 100.64.0.0/10 (strict dotted-quad). */
    private fun isTailscaleIpv4(ip: String): Boolean {
        val parts = ip.trim().split(".")
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255 || v.toString() != parts[i]) return false
            octets[i] = v
        }
        return octets[0] == 100 && octets[1] in 64..127
    }

    /** This phone's current Tailscale IPv4, read from its own network interfaces; empty if Tailscale is not up. */
    private fun getOwnTailscaleIp(): String = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces != null && interfaces.hasMoreElements()) {
            val intf = interfaces.nextElement()
            if (!intf.isUp || intf.isLoopback) continue
            for (addr in java.util.Collections.list(intf.inetAddresses)) {
                val host = (addr as? java.net.Inet4Address)?.hostAddress ?: continue
                if (isTailscaleIpv4(host)) return@runCatching host
            }
        }
        ""
    }.getOrDefault("")

    /** Updates the stored Tailscale address of an already-linked peer. Ignores anything outside the Tailscale range. */
    private fun updatePeerTailscaleIp(context: Context, deviceId: String, ip: String) {
        val clean = ip.trim()
        if (deviceId.isBlank() || !isTailscaleIpv4(clean)) return
        val peers = getPeerDevices(context)
        val existing = peers.firstOrNull { it.deviceId == deviceId } ?: return
        if (existing.tailscaleIp == clean) return
        Log.i(TAG, "Peer '${existing.deviceName}' Tailscale address: ${existing.tailscaleIp.ifBlank { "(none)" }} -> $clean")
        savePeersList(getPrefs(context), peers.map { if (it.deviceId == deviceId) it.copy(tailscaleIp = clean) else it })
        notifyStateChanged()
    }

    fun getCurrentDeviceName(context: Context): String {
        val prefs = getPrefs(context)
        return prefs.getString(KEY_DEVICE_NAME, null)
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    }

    @Suppress("MissingPermission")
    private fun detectSimPhoneNumbers(context: Context): List<String> {
        val detected = mutableListOf<String>()
        runCatching {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED)
            ) {
                val subMgr = context.getSystemService(SubscriptionManager::class.java)
                subMgr?.activeSubscriptionInfoList?.forEach { info ->
                    val num = info.number?.trim().orEmpty()
                    if (num.isNotBlank()) detected.add(num)
                }
            }
        }
        return detected
    }

    fun getVerifiedNumbers(context: Context): List<String> {
        val prefs = getPrefs(context)
        val rawJson = prefs.getString(KEY_VERIFIED_NUMBERS_JSON, null).orEmpty()
        val numbers = mutableListOf<String>()
        if (rawJson.isNotBlank()) {
            runCatching {
                val array = JSONArray(rawJson)
                for (i in 0 until array.length()) {
                    val num = array.optString(i).trim()
                    if (num.isNotEmpty()) numbers.add(num)
                }
            }
        }
        p2pServerVerifiedNumber(context)?.let { serverNum ->
            if (serverNum.isNotBlank() && !numbers.contains(serverNum)) {
                numbers.add(serverNum)
            }
        }
        detectSimPhoneNumbers(context).forEach { simNum ->
            if (simNum.isNotBlank() && !numbers.contains(simNum)) {
                numbers.add(simNum)
            }
        }
        return distinctMobileNumbers(numbers)
    }

    fun registerVerifiedNumber(context: Context, number: String) {
        if (number.isBlank()) return
        val current = getVerifiedNumbers(context).toMutableList()
        if (!current.contains(number.trim())) {
            current.add(number.trim())
            val array = JSONArray(current)
            getPrefs(context).edit().putString(KEY_VERIFIED_NUMBERS_JSON, array.toString()).apply()
            notifyStateChanged()
            syncAccountNow(context, showToast = false)
        }
    }

    fun removeVerifiedNumber(context: Context, number: String) {
        val key = buildP2PNumberSnapshot(number).last10.ifEmpty { number.trim() }
        val current = getVerifiedNumbers(context).filterNot { buildP2PNumberSnapshot(it).last10.ifEmpty { it } == key }
        val array = JSONArray(current)
        getPrefs(context).edit().putString(KEY_VERIFIED_NUMBERS_JSON, array.toString()).apply()
        notifyStateChanged()
        syncAccountNow(context, showToast = false)
    }

    fun registerPeerDevice(context: Context, peer: AccountDeviceRegistration) {
        if (peer.deviceId == getCurrentDeviceId(context)) return
        clearPeerRemoved(context, peer.deviceId, peer.deviceName)
        val prefs = getPrefs(context)
        val peers = getPeerDevices(context).toMutableList()
        val previous = peers.firstOrNull { it.deviceId == peer.deviceId }
        peers.removeAll { it.deviceId == peer.deviceId || it.deviceName.equals(peer.deviceName, ignoreCase = true) }
        peers.add(0, if (peer.tailscaleIp.isBlank() && previous != null) peer.copy(tailscaleIp = previous.tailscaleIp) else peer)
        savePeersList(prefs, peers)
        pruneUnusedLinkAccounts(context)
        notifyStateChanged()
    }

    private fun savePeersList(prefs: android.content.SharedPreferences, peers: List<AccountDeviceRegistration>) {
        val array = JSONArray()
        peers.forEach { p ->
            array.put(JSONObject().apply {
                put("accountId", p.accountId)
                put("deviceId", p.deviceId)
                put("deviceName", p.deviceName)
                put("verifiedNumbers", JSONArray(p.verifiedNumbers))
                put("lastSyncTimestamp", p.lastSyncTimestamp)
                put("tailscaleIp", p.tailscaleIp)
            })
        }
        prefs.edit().putString(KEY_PEER_DEVICES_JSON, array.toString()).apply()
    }

    fun removePeerDevice(context: Context, deviceId: String) {
        val prefs = getPrefs(context)
        val all = getPeerDevices(context)
        val targetName = all.firstOrNull { it.deviceId == deviceId }?.deviceName.orEmpty()
        markPeerRemoved(context, deviceId, targetName)
        // Drop the cryptographic trust too: otherwise the trust store lists the phone again, and a Tailscale sender
        // would still count as linked. Pairing again approves it afresh.
        runCatching {
            val store = getTrustStore(context)
            store.getAllApprovedPeers()
                .filter { tp ->
                    tp.deviceId == deviceId || tp.modelDeviceId == deviceId || "dev_" + tp.fingerprint == deviceId ||
                        (targetName.isNotBlank() && tp.deviceName.equals(targetName, ignoreCase = true))
                }
                .forEach { store.revokePeer(it.deviceId) }
        }.onFailure { Log.w(TAG, "Could not revoke trust for removed phone: ${it.message}") }
        savePeersList(prefs, all.filterNot { it.deviceId == deviceId })
        purgeSyncedCallsFrom(context, deviceId, targetName)
        pruneUnusedLinkAccounts(context)
        notifyStateChanged()
    }

    fun getPeerDevices(context: Context): List<AccountDeviceRegistration> {
        val prefs = getPrefs(context)
        val rawJson = prefs.getString(KEY_PEER_DEVICES_JSON, null).orEmpty()
        val storedAll = if (rawJson.isBlank()) emptyList() else runCatching {
            val array = JSONArray(rawJson)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val numbersArray = obj.optJSONArray("verifiedNumbers")
                    val nums = buildList {
                        if (numbersArray != null) {
                            for (j in 0 until numbersArray.length()) {
                                val n = numbersArray.optString(j).trim()
                                if (n.isNotEmpty()) add(n)
                            }
                        }
                    }
                    add(
                        AccountDeviceRegistration(
                            accountId = obj.optString("accountId"),
                            deviceId = obj.optString("deviceId"),
                            deviceName = obj.optString("deviceName"),
                            verifiedNumbers = distinctMobileNumbers(nums),
                            lastSyncTimestamp = obj.optLong("lastSyncTimestamp", 0L),
                            tailscaleIp = obj.optString("tailscaleIp").trim().takeIf { isTailscaleIpv4(it) }.orEmpty()
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())

        val myAccountId = getAccountId(context)
        val myDeviceId = getCurrentDeviceId(context)
        val approvedTrustPeers = runCatching { getTrustStore(context).getAllApprovedPeers() }.getOrDefault(emptyList())

        // Only a phone that was paired with a code is a linked device: it either sits on a private link, or it was
        // approved in the trust store. An entry that only came from a roster of the shared Account ID is dropped,
        // so having the same Account ID never lists (or syncs with) a phone.
        fun isPaired(p: AccountDeviceRegistration) =
            p.accountId.startsWith(LINK_ACCOUNT_PREFIX) || approvedTrustPeers.any { tp ->
                tp.deviceId == p.deviceId || tp.modelDeviceId == p.deviceId || "dev_" + tp.fingerprint == p.deviceId ||
                    (p.deviceName.isNotBlank() && tp.deviceName.equals(p.deviceName, ignoreCase = true))
            }
        val stored = storedAll.filter { isPaired(it) }

        // A stored entry with my own name and another id is an old registration of this very phone (the id changes
        // when the app data is cleared). It never uploads and the shared roster would add it back, so ignore it everywhere.
        val myName = getCurrentDeviceName(context)
        fun isHidden(p: AccountDeviceRegistration) =
            (p.deviceId != myDeviceId && p.deviceName.equals(myName, ignoreCase = true)) ||
                isPeerRemoved(context, p.deviceId, p.deviceName)

        if (approvedTrustPeers.isEmpty()) return onePerDevice(stored.filterNot { isHidden(it) })

        val result = stored.toMutableList()
        for (tp in approvedTrustPeers) {
            val primaryId = tp.deviceId.ifBlank { "dev_" + tp.fingerprint }
            if (primaryId == myDeviceId) continue
            val exists = result.any {
                it.deviceId == primaryId ||
                (tp.modelDeviceId.isNotBlank() && it.deviceId == tp.modelDeviceId) ||
                (tp.fingerprint.isNotBlank() && it.deviceId == "dev_" + tp.fingerprint) ||
                (it.deviceName.equals(tp.deviceName, ignoreCase = true))
            }
            // A phone that only joined one of my pairing codes reads my calls; it is not listed as a source of mine.
            if (!exists && !isReceiverOnly(context, tp)) {
                result.add(
                    AccountDeviceRegistration(
                        accountId = myAccountId,
                        deviceId = primaryId,
                        deviceName = tp.deviceName.ifBlank { "Account Phone" },
                        verifiedNumbers = emptyList(),
                        lastSyncTimestamp = tp.approvedAtMs,
                        tailscaleIp = ""
                    )
                )
            }
        }
        return onePerDevice(result.filterNot { isHidden(it) })
    }

    /**
     * One row per phone. A phone is already replaced when it is registered again, but a repeat that is already stored
     * (from an older version) is never touched, so linking the same phone again listed it twice. A phone on a private link
     * wins over one that only came from a roster, as in ingestAccountSnapshotJson.
     */
    private fun onePerDevice(peers: List<AccountDeviceRegistration>): List<AccountDeviceRegistration> {
        val kept = keepOnePerDevice(
            items = peers,
            id = { it.deviceId },
            name = { it.deviceName },
            isPreferred = { it.accountId.startsWith(LINK_ACCOUNT_PREFIX) }
        )
        if (kept.size != peers.size) Log.w(P2P_FORENSIC_TAG, "peer_list_dedupe before=${peers.size} after=${kept.size}")
        return kept
    }

    fun getLastAccountSyncTime(context: Context): Long =
        getPrefs(context).getLong(KEY_LAST_ACCOUNT_SYNC_MS, 0L)

    @Volatile var activePairingHost: PairingHost? = null
    @Volatile var activePairingCode: String? = null
    // Private account id created for the pairing that is currently offered; both phones join it, nobody else.
    @Volatile var activePairingLinkId: String? = null
    @Volatile var pendingPairingRequest: PairingHost.PendingView? = null

    // =========================================================================
    // 6-DIGIT LINK CODE (PAIRING PASSCODE) GENERATION & EXPLICIT APPROVAL
    // =========================================================================

    fun generate6DigitPairingCode(context: Context, onCodeGenerated: (String) -> Unit) {
        val appCtx = context.applicationContext
        val host = getPairingHost(appCtx)
        activePairingHost = host
        val code = (100000..999999).random().toString()
        activePairingCode = code
        val linkId = newLinkAccountId()
        activePairingLinkId = linkId
        val offer = host.createOfferWithCode(code)

        val accountKey = "pair_$code"
        val endpoint = cloudTopicUrl(accountKey)

        scope.launch {
            runCatching {
                val snapshot = JSONObject().apply {
                    put("code", code)
                    put("ownerId", offer.ownerId)
                    put("accountId", getAccountId(appCtx))
                    put("linkAccountId", linkId)
                    put("deviceId", getCurrentDeviceId(appCtx))
                    put("deviceName", getCurrentDeviceName(appCtx))
                    put("verifiedNumbers", JSONArray(getVerifiedNumbers(appCtx)))
                    put("expiresAt", offer.expiresAt)
                }
                val postRes = cloudPost(endpoint, snapshot.toString())
                if (postRes.ok) {
                    mainHandler.post { onCodeGenerated(code) }
                } else {
                    mainHandler.post { toast(appCtx, "Failed to generate pairing code. Try again.") }
                    return@launch
                }

                // Poll Cloud KV for incoming PairRequest from Phone 2
                val reqEndpoint = cloudTopicUrl("req_$code")
                val deadline = System.currentTimeMillis() + 120_000L
                var lastRequestLog = ""
                while (System.currentTimeMillis() < deadline && activePairingCode == code) {
                    delay(1500L)
                    runCatching {
                        val getRes = cloudGet(reqEndpoint)
                        if (getRes.ok && getRes.body.orEmpty().startsWith("{")) {
                            val pairReq = PairRequest.fromWire(getRes.body!!)
                            if (pairReq != null) {
                                val handleRes = host.handleRequest(pairReq)
                                // Proof for "the approval prompt did not come": what happened to the request that arrived.
                                val requestLog = when (handleRes) {
                                    is PairingHost.RequestResult.Accepted -> "waiting for approval, ${host.pendingRequests().size} prompt(s)"
                                    is PairingHost.RequestResult.Rejected -> "refused: ${handleRes.reason}"
                                }
                                if (requestLog != lastRequestLog) {
                                    lastRequestLog = requestLog
                                    Log.w(TAG, "Pairing request from the joining phone: $requestLog")
                                }
                                val joinerKnowsLinks = runCatching {
                                    JSONObject(getRes.body!!).optBoolean("linkCapable", false)
                                }.getOrDefault(false)
                                if (handleRes is PairingHost.RequestResult.Accepted && !joinerKnowsLinks) {
                                    // A joiner on an older build would join this phone's shared account (and with it every
                                    // phone ever linked here) instead of a private link. Refuse so nothing syncs wrongly.
                                    host.deny(handleRes.pairingId)
                                    cloudPost(cloudTopicUrl("status_$code"), host.status(handleRes.pairingId).toWire())
                                    activePairingCode = null
                                    activePairingLinkId = null
                                    Log.w(TAG, "Pairing refused: the joining phone is on an older app version")
                                    mainHandler.post {
                                        toast(appCtx, "Pairing refused: the other phone has an older app version. Update it, then pair again.")
                                    }
                                } else if (handleRes is PairingHost.RequestResult.Accepted) {
                                    val pendingList = host.pendingRequests()
                                    if (pendingList.isNotEmpty()) {
                                        mainHandler.post {
                                            pendingPairingRequest = pendingList.first()
                                            notifyStateChanged()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }.onFailure { e ->
                Log.e(TAG, "Failed to generate pairing code", e)
                mainHandler.post { toast(appCtx, "Network error generating code: ${e.message}") }
            }
        }
    }

    fun confirm6DigitPairingCode(context: Context, codeInput: String, onComplete: (Boolean, String) -> Unit) {
        val appCtx = context.applicationContext
        val cleanCode = codeInput.filter { it.isDigit() }.trim()
        if (cleanCode.length != 6) {
            onComplete(false, "Please enter a valid 6-digit code")
            return
        }

        val accountKey = "pair_$cleanCode"
        val endpoint = cloudTopicUrl(accountKey)

        scope.launch {
            runCatching {
                val getRes = cloudGet(endpoint)
                var pairObj: JSONObject? = null
                if (getRes.ok && getRes.body.orEmpty().startsWith("{")) {
                    pairObj = JSONObject(getRes.body!!)
                }

                if (pairObj == null) {
                    val errMsg = if (getRes.error != null) {
                        "Network error (${getRes.error}). Check internet connection."
                    } else {
                        "Invalid or expired 6-digit code. Generate a new code on Phone 1."
                    }
                    mainHandler.post { onComplete(false, errMsg) }
                    return@launch
                }

                val remoteLinkId = pairObj.optString("linkAccountId").trim()
                if (!remoteLinkId.startsWith(LINK_ACCOUNT_PREFIX)) {
                    // An older host would put this phone into its shared account, which also holds every phone it was
                    // ever linked to. Refuse instead of silently syncing with the wrong phones.
                    Log.w(TAG, "Pairing refused: host sent no link account (older app version)")
                    mainHandler.post {
                        onComplete(false, "The other phone has an older app version. Update it to the latest version, then pair again.")
                    }
                    return@launch
                }
                val remoteDeviceId = pairObj.optString("deviceId")
                val remoteDeviceName = pairObj.optString("deviceName").ifBlank { "Linked Phone" }
                val ownerId = pairObj.optString("ownerId")
                val numsArr = pairObj.optJSONArray("verifiedNumbers")
                val remoteNums = buildList {
                    if (numsArr != null) {
                        for (i in 0 until numsArr.length()) {
                            val n = numsArr.optString(i).trim()
                            if (n.isNotEmpty()) add(n)
                        }
                    }
                }

                // Build signed PairRequest via PairingClient
                val client = PairingClient(getDeviceIdentity(appCtx), getCurrentDeviceName(appCtx), getCurrentDeviceId(appCtx))
                val link = PairingLink(cleanCode, ownerId.ifBlank { "0".repeat(64) })
                val pairReq = client.buildRequest(link)

                // Post PairRequest to Cloud KV
                val reqEndpoint = cloudTopicUrl("req_$cleanCode")
                // The extra field is outside the signed request; an older host simply ignores it.
                val postRes = cloudPost(reqEndpoint, JSONObject(pairReq.toWire()).put("linkCapable", true).toString())
                if (!postRes.ok) {
                    mainHandler.post { onComplete(false, "Failed to send pairing request. Try again.") }
                    return@launch
                }

                mainHandler.post { onComplete(true, "Pairing request sent to Phone 1! Waiting for approval on Phone 1...") }

                // Poll status endpoint for approval from Phone 1
                val statusEndpoint = cloudTopicUrl("status_$cleanCode")
                val deadline = System.currentTimeMillis() + 120_000L
                while (System.currentTimeMillis() < deadline) {
                    delay(2000L)
                    runCatching {
                        val statusRes = cloudGet(statusEndpoint)
                        if (statusRes.ok && statusRes.body.orEmpty().startsWith("{")) {
                            val pairStatus = PairStatus.fromWire(statusRes.body!!)
                            if (pairStatus.state == "APPROVED") {
                                // Join the pairing's private link instead of replacing my own account, so phones
                                // I was already linked to keep syncing with me and never merge with the new one.
                                addLinkAccountId(appCtx, remoteLinkId)
                                // I entered the code: I am the RECEIVER of this link (I read the host's calls, I share none).
                                setLinkRole(appCtx, remoteLinkId, LinkRole.RECEIVER)
                                val sharedAccountId = remoteLinkId
                                val peerReg = AccountDeviceRegistration(
                                    accountId = sharedAccountId,
                                    deviceId = remoteDeviceId,
                                    deviceName = remoteDeviceName,
                                    verifiedNumbers = remoteNums,
                                    lastSyncTimestamp = System.currentTimeMillis()
                                )
                                registerPeerDevice(appCtx, peerReg)
                                syncAccountNow(appCtx, showToast = false)
                                mainHandler.post {
                                    toast(appCtx, "Pairing APPROVED by $remoteDeviceName!")
                                }
                                return@launch
                            } else if (pairStatus.state == "DENIED") {
                                mainHandler.post {
                                    toast(appCtx, "Pairing was DENIED on Phone 1.")
                                }
                                return@launch
                            }
                        }
                    }
                }
            }.onFailure { e ->
                Log.e(TAG, "Pairing code verification error", e)
                mainHandler.post { onComplete(false, "Pairing error: ${e.message}") }
            }
        }
    }

    fun approvePendingPairing(context: Context, pairingId: String) {
        val appCtx = context.applicationContext
        val host = activePairingHost ?: getPairingHost(appCtx)
        val code = activePairingCode
        val linkId = activePairingLinkId
        val pendingRec = host.getPendingRecord(pairingId)
        if (host.approve(pairingId)) {
            activePairingCode = null
            activePairingLinkId = null
            if (pendingRec != null) {
                if (linkId != null) {
                    // One pairing is one direction. I generated this code, so I am the SOURCE of this link: the joining
                    // phone is its RECEIVER and may read my calls, but it is not registered as a phone I read from and it
                    // is not listed (its trust-store entry is marked receiver-only, because the trust store would list it).
                    addLinkAccountId(appCtx, linkId)
                    setLinkRole(appCtx, linkId, LinkRole.SOURCE)
                    markReceiverOnly(
                        appCtx,
                        listOf(pendingRec.deviceId, pendingRec.modelDeviceId, "dev_" + pendingRec.fingerprint)
                    )
                } else {
                    // No link id is known (the app restarted while the code was offered), so there is no private link to
                    // make one-way: this keeps the old behaviour and lists the joining phone.
                    // The joining phone uploads, announces itself and syncs under its model id (dev_<MODEL>_<n>), which its
                    // pairing request carries. pendingRec.deviceId is only the key-derived trust-store id.
                    registerPeerDevice(
                        appCtx,
                        AccountDeviceRegistration(
                            accountId = getAccountId(appCtx),
                            deviceId = pendingRec.modelDeviceId.ifBlank { pendingRec.deviceId },
                            deviceName = pendingRec.deviceName,
                            verifiedNumbers = emptyList(),
                            lastSyncTimestamp = System.currentTimeMillis()
                        )
                    )
                }
            }
            if (code != null) {
                val status = host.status(pairingId)
                val statusEndpoint = cloudTopicUrl("status_$code")
                scope.launch {
                    runCatching {
                        cloudPost(statusEndpoint, status.toWire())
                    }
                }
            }
            syncAccountNow(appCtx, showToast = false)
            toast(appCtx, "Device pairing APPROVED!")
        }
        pendingPairingRequest = null
        notifyStateChanged()
    }

    fun denyPendingPairing(context: Context, pairingId: String) {
        val appCtx = context.applicationContext
        val host = activePairingHost ?: getPairingHost(appCtx)
        val code = activePairingCode
        host.deny(pairingId)
        activePairingCode = null
        activePairingLinkId = null
        if (code != null) {
            val status = host.status(pairingId)
            val statusEndpoint = cloudTopicUrl("status_$code")
            scope.launch {
                runCatching {
                    cloudPost(statusEndpoint, status.toWire())
                }
            }
        }
        pendingPairingRequest = null
        notifyStateChanged()
        toast(appCtx, "Device pairing DENIED.")
    }

    fun startSyncEngine(context: Context) {
        val appCtx = context.applicationContext
        if (!engineRunning.compareAndSet(false, true)) return

        cleanupInjectedPeerCallsFromNativeLog(appCtx)

        scope.launch {
            while (engineRunning.get()) {
                var server: ServerSocket? = null
                try {
                    server = ServerSocket()
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(TCP_SYNC_PORT))
                    val tsIp = getOwnTailscaleIp().ifBlank { "not detected" }
                    Log.i(TAG, "TCP sync listener bound on port $TCP_SYNC_PORT (own Tailscale IP: $tsIp)")
                    while (engineRunning.get()) {
                        val client = server.accept()
                        scope.launch { handleTcpAccountPeer(appCtx, client) }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "TCP sync listener on port $TCP_SYNC_PORT failed: ${e.javaClass.simpleName}: ${e.message}; retrying in 15s")
                } finally {
                    runCatching { server?.close() }
                }
                if (engineRunning.get()) delay(15_000L)
            }
        }

        scope.launch {
            while (engineRunning.get()) {
                var udpSocket: DatagramSocket? = null
                try {
                    udpSocket = DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                    }
                    Log.i(TAG, "UDP discovery listener bound on port $UDP_DISCOVERY_PORT")
                    val buffer = ByteArray(1024)
                    while (engineRunning.get()) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        udpSocket.receive(packet)
                        runCatching {
                            val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                            val senderIp = packet.address?.hostAddress.orEmpty()
                            handleUdpDiscoveryBeacon(appCtx, senderIp, msg)
                        }.onFailure { e -> Log.w(TAG, "Bad discovery beacon ignored: ${e.javaClass.simpleName}: ${e.message}") }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "UDP discovery listener on port $UDP_DISCOVERY_PORT failed: ${e.javaClass.simpleName}: ${e.message}; retrying in 15s")
                } finally {
                    runCatching { udpSocket?.close() }
                }
                if (engineRunning.get()) delay(15_000L)
            }
        }

        scope.launch {
            // Once when the engine starts (the app was opened), then only while it is worth it (shouldRunPeriodicSync).
            syncAccountNow(appCtx, showToast = false)
            while (engineRunning.get()) {
                delay(PERIODIC_SYNC_INTERVAL_MS)
                if (shouldRunPeriodicSync(hasLinkedDevice(appCtx), isDisplayOn(appCtx))) {
                    syncAccountNow(appCtx, showToast = false)
                }
            }
        }

        // Instant when the user looks: the display coming on syncs at once (with a linked device).
        registerDisplayOnSync(appCtx)
    }

    private var displayOnSyncReceiver: android.content.BroadcastReceiver? = null

    private fun registerDisplayOnSync(appCtx: Context) {
        if (displayOnSyncReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: android.content.Intent?) {
                syncOnEvent(appCtx, "display_on")
            }
        }
        runCatching {
            appCtx.registerReceiver(receiver, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON))
            displayOnSyncReceiver = receiver
        }.onFailure { Log.w(TAG, "display-on sync receiver not registered: ${it.message}") }
    }

    // elapsedRealtime of the last sync start (event syncs close together are merged).
    @Volatile private var lastSyncStartedAtElapsed = 0L

    /**
     * An event the user will look at the result of (display on, app opened): sync right away with the linked devices,
     * so their newest calls are there instantly. Does nothing without a linked device or right after another sync.
     */
    fun syncOnEvent(context: Context, reason: String) {
        val appCtx = context.applicationContext
        val sinceLast = android.os.SystemClock.elapsedRealtime() - lastSyncStartedAtElapsed
        if (!shouldSyncOnEvent(hasLinkedDevice(appCtx), sinceLast)) return
        Log.i(TAG, "Event sync: $reason")
        syncAccountNow(appCtx, showToast = false)
    }

    /** A phone is linked to this one (directly or through a shared account): there is something to sync with. */
    private fun hasLinkedDevice(context: Context): Boolean =
        runCatching { getPeerDevices(context).isNotEmpty() || getLinkAccountIds(context).isNotEmpty() }.getOrDefault(true)

    private fun isDisplayOn(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
    }.getOrDefault(true)

    private fun recordDirectSync(deviceId: String) {
        lastDirectSyncMs[deviceId.trim().ifBlank { UNKNOWN_PEER_KEY }] = System.currentTimeMillis()
    }

    /**
     * Number of linked devices a real sync reached since [runStart]: a completed direct TCP exchange, or a
     * fresh document the peer itself uploaded to the cloud. Registration and stored call counts are not evidence.
     */
    private fun countReachedPeers(context: Context, runStart: Long, cloudFreshIds: Set<String>): Int {
        val peerDevices = getPeerDevices(context)
        val peerIds = peerDevices.map { it.deviceId }.filter { it.isNotBlank() }.toSet()
        val peerNames = peerDevices.map { it.deviceName.lowercase() }.filter { it.isNotBlank() }.toSet()
        val directIds = lastDirectSyncMs.filterValues { it >= runStart }.keys
        val reached = (directIds + cloudFreshIds).filter { id ->
            id in peerIds || id.lowercase() in peerNames || UNKNOWN_PEER_KEY in directIds
        }.toSet()
        return if (reached.isEmpty() && UNKNOWN_PEER_KEY in directIds) 1 else reached.size
    }

    fun syncAccountNow(context: Context, showToast: Boolean = true) {
        val appCtx = context.applicationContext
        startSyncEngine(appCtx)

        if (!syncInProgress.compareAndSet(false, true)) {
            if (showToast) toast(appCtx, "Account sync in progress...")
            return
        }
        lastSyncStartedAtElapsed = android.os.SystemClock.elapsedRealtime()
        if (showToast) {
            toast(appCtx, "Syncing account ${formatPhoneNumberForDisplay(getAccountId(appCtx))}...")
        }

        scope.launch {
            try {
                val runStart = System.currentTimeMillis()
                val cloudFreshIds = mutableSetOf<String>()
                broadcastUdpAccountBeacon(appCtx)

                // Direct Tailscale sync first, using cached peer addresses: does not depend on the cloud result.
                runCatching { syncWithTailscalePeers(appCtx) }
                    .onFailure { e -> Log.w(TAG, "Tailscale sync pass error: ${e.message}") }
                val addressesBeforeCloud = getPeerDevices(appCtx).associate { it.deviceId to it.tailscaleIp }

                val cloudSuccess = performCloudAccountSync(appCtx, cloudFreshIds)

                // The cloud step may have just learned (or refreshed) a peer's Tailscale address: try those peers now.
                val newlyAddressed = getPeerDevices(appCtx)
                    .filter { it.tailscaleIp.isNotBlank() && addressesBeforeCloud[it.deviceId] != it.tailscaleIp }
                    .map { it.deviceId }
                    .toSet()
                if (newlyAddressed.isNotEmpty()) {
                    runCatching { syncWithTailscalePeers(appCtx, newlyAddressed) }
                        .onFailure { e -> Log.w(TAG, "Tailscale sync pass error: ${e.message}") }
                }

                getPrefs(appCtx).edit().putLong(KEY_LAST_ACCOUNT_SYNC_MS, System.currentTimeMillis()).apply()
                notifyStateChanged()

                val peerCount = getPeerDevices(appCtx).size
                var reachedCount = countReachedPeers(appCtx, runStart, cloudFreshIds)
                // LAN sync is completed by the peers answering our broadcast, so give a manual sync a moment
                // to finish before reporting that nobody was reached.
                if (showToast && peerCount > 0) {
                    var waitedMs = 0
                    while (reachedCount == 0 && waitedMs < 3000) {
                        delay(250L)
                        waitedMs += 250
                        reachedCount = countReachedPeers(appCtx, runStart, cloudFreshIds)
                    }
                }
                Log.i(TAG, "Sync run finished: reached $reachedCount of $peerCount linked device(s) (cloud ok=$cloudSuccess)")

                if (showToast) {
                    val callCount = getSyncedCallHistory(appCtx).size
                    when {
                        reachedCount > 0 ->
                            toast(appCtx, "Account synced! $reachedCount of $peerCount linked device(s) reached, $callCount synced calls.")
                        peerCount > 0 ->
                            toast(appCtx, "Sync unavailable \u2014 other device unreachable.")
                        else ->
                            toast(appCtx, "Account state updated. Link your other phone with a 6-digit code.")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Account sync error: ${e.message}")
            } finally {
                syncInProgress.set(false)
            }
        }
    }

    private class CloudResult(val code: Int, val body: String?, val error: String?, val bodies: List<String> = emptyList()) {
        val ok: Boolean get() = error == null && code in 200..299
    }

    private fun cloudGet(endpoint: String): CloudResult = try {
        val targetUrl = if (endpoint.contains("ntfy.sh") && !endpoint.contains("/json")) {
            "$endpoint/json?poll=1&since=all"
        } else {
            endpoint
        }
        val req = Request.Builder()
            .url(targetUrl)
            .header("Accept", "application/json")
            .header("User-Agent", "Caller-Account-Sync")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                return@use CloudResult(resp.code, null, "HTTP ${resp.code}")
            }
            val rawBody = resp.body?.string()?.trim().orEmpty()
            if (rawBody.isBlank()) {
                return@use CloudResult(404, null, null)
            }
            if (targetUrl.contains("ntfy.sh")) {
                val lines = rawBody.lines().filter { it.contains("\"message\"") }
                if (lines.isEmpty()) {
                    return@use CloudResult(404, null, null)
                }
                val messages = lines.mapNotNull { line ->
                    runCatching { JSONObject(line).optString("message").trim() }.getOrNull()
                        ?.takeIf { it.startsWith("{") || it.startsWith("[") }
                }
                if (messages.isEmpty()) return@use CloudResult(404, null, null)
                return@use CloudResult(200, messages.last(), null, messages)
            }
            CloudResult(resp.code, rawBody, null)
        }
    } catch (e: Exception) {
        CloudResult(-1, null, "${e.javaClass.simpleName}: ${e.message}")
    }

    private fun cloudPost(endpoint: String, json: String): CloudResult = try {
        val req = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "Caller-Account-Sync")
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            CloudResult(resp.code, resp.body?.string()?.trim()?.take(120), null)
        }
    } catch (e: Exception) {
        CloudResult(-1, null, "${e.javaClass.simpleName}: ${e.message}")
    }

    private fun describeCloud(label: String, r: CloudResult): String =
        if (r.error != null) "$label: ${r.error}" else "$label: HTTP ${r.code} ${r.body.orEmpty().take(80)}"

    private fun cloudDeviceKey(accountKey: String, deviceId: String): String =
        accountKey + "_" + deviceId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    fun getLastCloudStatus(context: Context): String =
        getPrefs(context).getString(KEY_LAST_CLOUD_STATUS, null) ?: "no cloud sync attempted yet"

    private fun recordCloudStatus(context: Context, ok: Boolean, text: String) {
        val stamp = SimpleDateFormat("dd MMM hh:mm:ss a", Locale.getDefault()).format(Date())
        val edit = getPrefs(context).edit()
            .putString(KEY_LAST_CLOUD_STATUS, "${if (ok) "OK" else "FAILED"} $stamp - $text")
        if (ok) edit.putLong(KEY_LAST_CLOUD_OK_MS, System.currentTimeMillis())
        edit.apply()
        Log.w(TAG, "cloud sync ${if (ok) "ok" else "FAILED"}: $text")
        notifyStateChanged()
    }

    private fun linkPeerOpensSealedDocs(context: Context, accountId: String): Boolean =
        accountId.startsWith(LINK_ACCOUNT_PREFIX) &&
            accountId in getPrefs(context).getStringSet(KEY_CLOUD_SEALED_LINKS, emptySet()).orEmpty()

    private fun sealForCloud(accountId: String, json: String): String {
        val (iv, ct) = sealCloudText(accountId, json)
        return JSONObject().put("enc", 1).put("iv", iv).put("ct", ct).toString()
    }

    /** A cloud document of [accountId], opened when sealed; null when it cannot be read. Plain documents still count. */
    private fun openCloudDoc(accountId: String, body: String): JSONObject? {
        val doc = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (doc.optInt("enc") != 1) return doc
        val plain = openCloudText(accountId, doc.optString("iv"), doc.optString("ct")) ?: return null
        return runCatching { JSONObject(plain) }.getOrNull()
    }

    /**
     * Posts this phone's sealed marker on a link (again every 12 h, as ntfy keeps it 12 h), and, until the other phone
     * is known to open sealed documents, looks for its marker every 10 minutes.
     */
    private fun syncSealMarker(context: Context, accountId: String, accountKey: String, myDeviceId: String, notes: MutableList<String>) {
        if (isRateLimitActive()) return
        val url = cloudTopicUrl(accountKey + "_seal")
        val sigKey = publishSigKey(KEY_LAST_PUBLISHED_SEAL_MARKER, accountKey, isPrimary = false)
        if (isPublishNeeded(context, sigKey, myDeviceId)) {
            val marker = sealForCloud(accountId, JSONObject().put("sealOk", 1).put("deviceId", myDeviceId).toString())
            val r = cloudPost(url, marker)
            if (r.ok) recordPublishedSignature(context, sigKey, myDeviceId) else if (r.code == 429) markRateLimited()
        }
        if (linkPeerOpensSealedDocs(context, accountId)) return
        val now = System.currentTimeMillis()
        if (now - (sealMarkerProbeAtMs[accountKey] ?: 0L) < ALT_TOPIC_PROBE_INTERVAL_MS) return
        sealMarkerProbeAtMs[accountKey] = now
        val r = cloudGet(url)
        if (r.code == 429) markRateLimited()
        val peerSeals = r.bodies.any { body ->
            val marker = openCloudDoc(accountId, body)
            marker?.optInt("sealOk") == 1 && marker.optString("deviceId").let { it.isNotBlank() && it != myDeviceId }
        }
        if (peerSeals) {
            val prefs = getPrefs(context)
            val sealed = prefs.getStringSet(KEY_CLOUD_SEALED_LINKS, emptySet()).orEmpty() + accountId
            prefs.edit().putStringSet(KEY_CLOUD_SEALED_LINKS, sealed).apply()
            notes += "the other phone opens sealed documents: sealing from now on"
        }
    }

    /**
     * Cloud sync v2.
     * - "<accountKey>"               : tiny shared roster (device list only, no calls).
     * - "<accountKey>_<deviceId>"    : this device's own recent calls. Only this device writes it,
     *                                  so two phones can never overwrite each other.
     * Every document stays far below kvdb's 16 KB value limit, and every HTTP failure is recorded.
     */
    private fun performCloudAccountSync(context: Context, freshPeerIds: MutableSet<String>): Boolean {
        var allOk = true
        val texts = mutableListOf<String>()
        val primaryId = getAccountId(context)
        for (accountId in getAllAccountIds(context)) {
            val isPrimary = accountId == primaryId
            val (ok, text) = performCloudSyncForAccount(context, accountId, isPrimary, freshPeerIds)
            if (!ok) allOk = false
            texts += if (isPrimary) text else "link ${accountId.takeLast(4)}: $text"
        }
        recordCloudStatus(context, allOk, texts.joinToString(" || "))
        return allOk
    }

    /** One account's cloud sync: roster, my own calls, and only the calls of the phones linked through this account. */
    private fun performCloudSyncForAccount(
        context: Context,
        accountId: String,
        isPrimary: Boolean,
        freshPeerIds: MutableSet<String>
    ): Pair<Boolean, String> {
        val accountKey = canonicalKeyFor(accountId)
        val myDeviceId = getCurrentDeviceId(context)
        // One-way links: the SOURCE only shares, the RECEIVER only reads (ingestAccountSnapshotJson enforces the reading side).
        val role = linkRole(context, accountId)
        val problems = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val isLink = accountId.startsWith(LINK_ACCOUNT_PREFIX)
        if (isLink) syncSealMarker(context, accountId, accountKey, myDeviceId, notes)
        val seal = linkPeerOpensSealedDocs(context, accountId)

        // 1) Roster
        val rosterUrl = cloudTopicUrl(accountKey)
        val rosterGet = cloudGet(rosterUrl)
        var remoteRoster: JSONObject? = null
        if (rosterGet.ok && rosterGet.body.orEmpty().startsWith("{")) {
            remoteRoster = openCloudDoc(accountId, rosterGet.body!!)
        } else if (rosterGet.code != 404) {
            problems += describeCloud("GET roster", rosterGet)
            if (rosterGet.code == 429) markRateLimited()
        }
        remoteRoster?.let { ingestAccountSnapshotJson(context, it, accountId) }

        // The topics are public and the shared account's name comes from this phone's number: upload nothing on an
        // account that no phone is paired on (audit F-PRIV-1).
        val hasReader = cloudAccountHasReader(accountId.startsWith(LINK_ACCOUNT_PREFIX), peersInAccount(context, accountId).isNotEmpty())
        if (!hasReader) notes += "nothing uploaded: no phone is linked on this account"

        // The source's roster names only itself: a receiver's entry in a roster it read would list the receiver as a peer.
        val rosterJson = buildRosterJson(context, if (role == LinkRole.SOURCE) null else remoteRoster, accountId)
        val rosterSig = computeRosterSignature(rosterJson) + if (seal) "|sealed" else ""
        val rosterSigKey = publishSigKey(KEY_LAST_PUBLISHED_ROSTER_SIG, accountKey, isPrimary)
        val shouldPostRoster = hasReader && mayPostRoster(role) && isPublishNeeded(context, rosterSigKey, rosterSig)

        if (shouldPostRoster) {
            if (isRateLimitActive()) {
                notes += "roster upload deferred (HTTP 429 backoff)"
            } else {
                val rosterPost = cloudPost(rosterUrl, if (seal) sealForCloud(accountId, rosterJson.toString()) else rosterJson.toString())
                if (rosterPost.ok) {
                    recordPublishedSignature(context, rosterSigKey, rosterSig)
                    notes += "roster updated"
                } else {
                    problems += describeCloud("POST roster", rosterPost)
                    if (rosterPost.code == 429) markRateLimited()
                }
            }
        } else if (hasReader) {
            notes += "roster unchanged"
        }

        // 2) My own calls
        val ownCalls = queryLocalDeviceCallLog(context, maxCount = CLOUD_MAX_OWN_CALLS)
        val ownCallsSig = computeOwnCallsSignature(ownCalls) + if (seal) "|sealed" else ""
        val callsSigKey = publishSigKey(KEY_LAST_PUBLISHED_CALLS_SIG, accountKey, isPrimary)
        val shouldPostCalls = hasReader && mayPublishOwnCalls(role) && isPublishNeeded(context, callsSigKey, ownCallsSig)

        val ownBody = buildOwnCallsJson(context, ownCalls, accountId, seal)
        if (shouldPostCalls) {
            if (isRateLimitActive()) {
                notes += "calls upload deferred (HTTP 429 backoff)"
            } else {
                val primaryTopicKey = cloudDeviceKey(accountKey, myDeviceId)
                val ownPost = cloudPost(cloudTopicUrl(primaryTopicKey), ownBody)

                val myIdentityFp = "dev_" + Crypto.publicKeyFingerprint(getDeviceIdentity(context).signingPublicKeyB64)
                if (myIdentityFp != myDeviceId) {
                    val fallbackTopicKey = cloudDeviceKey(accountKey, myIdentityFp)
                    cloudPost(cloudTopicUrl(fallbackTopicKey), ownBody)
                }

                val myDeviceName = getCurrentDeviceName(context)
                if (myDeviceName.isNotBlank() && myDeviceName != myDeviceId && myDeviceName != myIdentityFp) {
                    val nameTopicKey = cloudDeviceKey(accountKey, myDeviceName)
                    cloudPost(cloudTopicUrl(nameTopicKey), ownBody)
                }

                if (ownPost.ok) {
                    recordPublishedSignature(context, callsSigKey, ownCallsSig)
                    notes += "calls uploaded (${ownBody.length} B)"
                } else {
                    problems += describeCloud("POST own calls (${ownBody.length} bytes)", ownPost)
                    if (ownPost.code == 429) markRateLimited()
                }
            }
        } else if (hasReader) {
            notes += "own calls unchanged"
        }

        // 3) Pull every known peer's calls
        val peers = if (mayPullPeerCalls(role)) peersInAccount(context, accountId) else emptyList()
        if (peers.isEmpty()) notes += "no linked devices known yet"
        peers.forEach { peer ->
            if (isRateLimitActive()) {
                notes += "GET ${peer.deviceName} deferred (HTTP 429 backoff)"
                return@forEach
            }

            val topicKeysToTry = buildList {
                if (peer.deviceId.isNotBlank()) add(peer.deviceId)
                if (peer.deviceName.isNotBlank() && peer.deviceName !in this) add(peer.deviceName)
                val trustPeer = getTrustStore(context).getAllApprovedPeers().firstOrNull {
                    it.deviceId == peer.deviceId || it.modelDeviceId == peer.deviceId ||
                    ("dev_" + it.fingerprint == peer.deviceId) || it.deviceName.equals(peer.deviceName, ignoreCase = true)
                }
                if (trustPeer != null) {
                    if (trustPeer.deviceId.isNotBlank() && trustPeer.deviceId !in this) add(trustPeer.deviceId)
                    if (trustPeer.modelDeviceId.isNotBlank() && trustPeer.modelDeviceId !in this) add(trustPeer.modelDeviceId)
                    if (trustPeer.deviceName.isNotBlank() && trustPeer.deviceName !in this) add(trustPeer.deviceName)
                    if (trustPeer.fingerprint.isNotBlank()) {
                        val fpKey = "dev_" + trustPeer.fingerprint
                        if (fpKey !in this) add(fpKey)
                    }
                }
            }

            var peerFound = false
            // The peer's own id is its normal topic. The alternative names (older builds, trust-store ids) are only
            // worth probing now and then: trying all of them for every silent peer every cycle is what pushes a few
            // phones on one network into HTTP 429.
            val probeKey = "$accountKey|${peer.deviceId}"
            val probeAlternates = System.currentTimeMillis() - (altTopicProbeAtMs[probeKey] ?: 0L) >= ALT_TOPIC_PROBE_INTERVAL_MS
            var attempts = 0
            for (devKey in topicKeysToTry) {
                if (peerFound) break
                if (attempts > 0 && !probeAlternates) break
                attempts++
                val r = cloudGet(cloudTopicUrl(cloudDeviceKey(accountKey, devKey)))
                if (r.ok && r.body.orEmpty().startsWith("{")) {
                    runCatching {
                        val doc = openCloudDoc(accountId, r.body!!) ?: error("sealed document could not be opened")
                        updatePeerTailscaleIp(context, peer.deviceId, doc.optString("tailscaleIp"))
                        val arr = doc.optJSONArray("calls")
                        if (arr != null) {
                            val peerName = doc.optString("deviceName").ifBlank { peer.deviceName }
                            for (i in 0 until arr.length()) {
                                arr.optJSONObject(i)?.apply {
                                    put("sourceDeviceId", peer.deviceId)
                                    put("sourceDeviceName", peerName)
                                }
                            }
                            ingestAccountSnapshotJson(context, JSONObject().put("calls", arr), accountId)
                        }
                        val updatedAt = doc.optLong("updatedAt", 0L)
                        if (updatedAt > 0L && kotlin.math.abs(System.currentTimeMillis() - updatedAt) <= CLOUD_FRESH_WINDOW_MS) {
                            freshPeerIds += peer.deviceId
                        }
                        peerFound = true
                    }.onFailure { e -> problems += "parse ${peer.deviceName}: ${e.message}" }
                }
            }
            if (!peerFound) {
                if (probeAlternates) altTopicProbeAtMs[probeKey] = System.currentTimeMillis()
                notes += "${peer.deviceName} has not uploaded yet"
            }
        }

        val ok = problems.isEmpty()
        val text = (if (ok) "sync ok" else problems.joinToString(" | ")) +
                (if (notes.isNotEmpty()) " [" + notes.joinToString("; ") + "]" else "")
        return ok to text
    }

    private fun buildOwnCallsJson(
        context: Context,
        ownList: List<SyncedCallRecord>? = null,
        accountId: String = getAccountId(context),
        seal: Boolean = false
    ): String {
        val own = ownList ?: queryLocalDeviceCallLog(context, maxCount = CLOUD_MAX_OWN_CALLS)
        val myDeviceId = getCurrentDeviceId(context)
        val myDeviceName = getCurrentDeviceName(context)
        fun build(n: Int): String {
            val arr = JSONArray()
            own.take(n).forEach { c ->
                arr.put(JSONObject().apply {
                    put("remoteNumber", c.remoteNumber)
                    put("contactName", c.contactName.take(30))
                    put("callTypeInt", c.callTypeInt)
                    put("timestamp", c.timestamp)
                    put("durationSec", c.durationSec)
                })
            }
            return JSONObject().apply {
                put("accountId", accountId)
                put("deviceId", myDeviceId)
                put("deviceName", myDeviceName)
                put("updatedAt", System.currentTimeMillis())
                getOwnTailscaleIp().takeIf { it.isNotBlank() }?.let { put("tailscaleIp", it) }
                put("calls", arr)
            }.toString().let { if (seal) sealForCloud(accountId, it) else it }
        }
        var count = own.size
        var body = build(count)
        while (body.toByteArray(Charsets.UTF_8).size > CLOUD_MAX_BODY_BYTES && count > 5) {
            count -= 5
            body = build(count)
        }
        return body
    }

    private fun buildRosterJson(
        context: Context,
        previousRemote: JSONObject?,
        accountId: String = getAccountId(context)
    ): JSONObject {
        val myDeviceId = getCurrentDeviceId(context)
        val myAccountId = accountId
        val now = System.currentTimeMillis()
        val devicesMap = linkedMapOf<String, JSONObject>()
        previousRemote?.optJSONArray("devices")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("deviceId")
                if (id.isNotBlank()) devicesMap[id] = d
            }
        }
        peersInAccount(context, myAccountId).forEach { peer ->
            if (peer.deviceId.isNotBlank()) {
                devicesMap[peer.deviceId] = JSONObject().apply {
                    put("accountId", myAccountId)
                    put("deviceId", peer.deviceId)
                    put("deviceName", peer.deviceName)
                    put("verifiedNumbers", JSONArray(peer.verifiedNumbers))
                    put("lastSyncTimestamp", peer.lastSyncTimestamp)
                }
            }
        }
        devicesMap[myDeviceId] = JSONObject().apply {
            put("accountId", myAccountId)
            put("deviceId", myDeviceId)
            put("deviceName", getCurrentDeviceName(context))
            put("verifiedNumbers", JSONArray(getVerifiedNumbers(context)))
            put("lastSyncTimestamp", now)
        }
        return JSONObject().apply {
            put("accountId", myAccountId)
            put("updatedAt", now)
            put("devices", JSONArray(devicesMap.values.toList()))
        }
    }

    /**
     * Earlier versions inserted other phones' calls into Android's shared call log. Remove those
     * rows once (exact number + exact timestamp of a peer call) and switch the feature off.
     */
    private fun cleanupInjectedPeerCallsFromNativeLog(context: Context) {
        val prefs = getPrefs(context)
        if (prefs.getBoolean(KEY_NATIVE_LOG_CLEANED, false)) return
        prefs.edit().putBoolean(KEY_MERGE_TO_NATIVE_LOG, false).apply()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return
        scope.launch {
            runCatching {
                val myDeviceId = getCurrentDeviceId(context)
                var removed = 0
                getSyncedCallHistory(context)
                    .filter { it.sourceDeviceId.isNotBlank() && it.sourceDeviceId != myDeviceId }
                    .forEach { rec ->
                        removed += context.contentResolver.delete(
                            CallLog.Calls.CONTENT_URI,
                            "${CallLog.Calls.DATE} = ? AND ${CallLog.Calls.NUMBER} = ?",
                            arrayOf(rec.timestamp.toString(), rec.remoteNumber)
                        )
                    }
                Log.w(TAG, "Removed $removed peer calls that were injected into the native call log")
                prefs.edit().putBoolean(KEY_NATIVE_LOG_CLEANED, true).apply()
            }
        }
    }

    private fun buildFullAccountSnapshotJson(
        context: Context,
        previousRemote: JSONObject?,
        accountId: String = getAccountId(context),
        includeCalls: Boolean = true
    ): JSONObject {
        val myDeviceId = getCurrentDeviceId(context)
        val myDeviceName = getCurrentDeviceName(context)
        val myAccountId = accountId
        val myNumbers = getVerifiedNumbers(context)
        val now = System.currentTimeMillis()

        val devicesMap = linkedMapOf<String, JSONObject>()
        previousRemote?.optJSONArray("devices")?.let { arr ->
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("deviceId")
                if (id.isNotBlank()) devicesMap[id] = d
            }
        }
        peersInAccount(context, myAccountId).forEach { peer ->
            if (peer.deviceId.isNotBlank()) {
                devicesMap[peer.deviceId] = JSONObject().apply {
                    put("accountId", myAccountId)
                    put("deviceId", peer.deviceId)
                    put("deviceName", peer.deviceName)
                    put("verifiedNumbers", JSONArray(peer.verifiedNumbers))
                    put("lastSyncTimestamp", peer.lastSyncTimestamp)
                }
            }
        }
        devicesMap[myDeviceId] = JSONObject().apply {
            put("accountId", myAccountId)
            put("deviceId", myDeviceId)
            put("deviceName", myDeviceName)
            put("verifiedNumbers", JSONArray(myNumbers))
            put("lastSyncTimestamp", now)
        }

        // Own calls only. Forwarding the calls received from one phone to another would let every phone that is
        // linked to the same middle phone see the calls of all the others.
        val combinedCalls = mutableListOf<SyncedCallRecord>()
        if (includeCalls) combinedCalls.addAll(queryLocalDeviceCallLog(context, maxCount = 120))

        val deduplicatedCalls = mutableListOf<SyncedCallRecord>()
        for (call in combinedCalls.sortedByDescending { it.timestamp }) {
            val isEmergency = call.remoteNumber.trim() in setOf("100", "112", "101", "102", "108", "911")
            if (isEmergency) continue
            val exists = deduplicatedCalls.any {
                buildP2PNumberSnapshot(it.remoteNumber).last10 == buildP2PNumberSnapshot(call.remoteNumber).last10 &&
                        kotlin.math.abs(it.timestamp - call.timestamp) < 5000L
            }
            if (!exists) {
                deduplicatedCalls.add(call)
                if (deduplicatedCalls.size >= 200) break
            }
        }

        val callsJson = JSONArray()
        deduplicatedCalls.forEach { c ->
            callsJson.put(JSONObject().apply {
                put("remoteNumber", c.remoteNumber)
                put("contactName", c.contactName)
                put("callTypeInt", c.callTypeInt)
                put("timestamp", c.timestamp)
                put("durationSec", c.durationSec)
                put("sourceDeviceId", c.sourceDeviceId)
                put("sourceDeviceName", c.sourceDeviceName)
            })
        }

        return JSONObject().apply {
            put("accountId", myAccountId)
            put("updatedAt", now)
            put("devices", JSONArray(devicesMap.values.toList()))
            put("calls", callsJson)
        }
    }

    private fun ingestAccountSnapshotJson(
        context: Context,
        root: JSONObject,
        accountId: String = getAccountId(context)
    ) {
        val myDeviceId = getCurrentDeviceId(context)
        val myAccountId = accountId
        val prefs = getPrefs(context)

        // Direction: the SOURCE of a link takes nothing from it (no calls, no phone from its roster), and the RECEIVER
        // takes only from the phone it was paired with.
        val role = linkRole(context, accountId)
        val linkPeerIds = if (role == LinkRole.RECEIVER) peersInAccount(context, accountId).map { it.deviceId }.toSet() else emptySet()
        if (!mayIngestFrom(role, root.optString("senderDeviceId").trim(), linkPeerIds)) {
            Log.d(TAG, "Not ingesting on a one-way link: this phone is the $role of it")
            return
        }

        // Only a private link may add a phone from the device list it carries: both of its phones were paired by code.
        // The shared Account ID's list names every phone that ever used that ID, which were never paired with this one.
        val devicesArr = root.optJSONArray("devices")?.takeIf { accountId.startsWith(LINK_ACCOUNT_PREFIX) }
        if (devicesArr != null) {
            val currentPeers = getPeerDevices(context).toMutableList()
            for (i in 0 until devicesArr.length()) {
                val d = devicesArr.optJSONObject(i) ?: continue
                val devId = d.optString("deviceId").trim()
                if (devId.isBlank() || devId == myDeviceId) continue
                val devName = d.optString("deviceName").ifBlank { "Account Phone" }
                if (isPeerRemoved(context, devId, devName)) continue
                // A phone I paired with directly stays on its private link. A roster of another account that still names
                // it (the shared account, or an old roster the server keeps for hours) must not move it out of the link:
                // the link would be left without a phone and nothing would be pulled through it.
                val registered = currentPeers.firstOrNull {
                    it.deviceId == devId || it.deviceName.equals(devName, ignoreCase = true)
                }
                if (registered != null && registered.accountId.startsWith(LINK_ACCOUNT_PREFIX) && registered.accountId != myAccountId) continue
                val numsArr = d.optJSONArray("verifiedNumbers")
                val nums = buildList {
                    if (numsArr != null) {
                        for (j in 0 until numsArr.length()) {
                            val n = numsArr.optString(j).trim()
                            if (n.isNotEmpty()) add(n)
                        }
                    }
                }
                val peerReg = AccountDeviceRegistration(
                    accountId = myAccountId,
                    deviceId = devId,
                    deviceName = devName,
                    verifiedNumbers = nums,
                    lastSyncTimestamp = System.currentTimeMillis(),
                    tailscaleIp = currentPeers.firstOrNull { it.deviceId == devId }?.tailscaleIp.orEmpty()
                )
                currentPeers.removeAll { it.deviceId == devId || it.deviceName.equals(devName, ignoreCase = true) }
                currentPeers.add(0, peerReg)
            }
            savePeersList(prefs, currentPeers)
        }

        val callsArr = root.optJSONArray("calls")
        if (callsArr != null) {
            val existingCalls = getSyncedCallHistory(context).toMutableList()
            var newlyMergedCount = 0

            val rootDevId = root.optString("deviceId").ifBlank { root.optString("senderDeviceId") }.trim()
            val rootDevName = root.optString("deviceName").ifBlank { root.optString("senderDeviceName") }.ifBlank { "Linked Device" }.trim()
            // A direct sync carries only the sender's own calls. Anything claiming another phone as its source was
            // forwarded by an older build and must not reach a phone that is not linked to that phone.
            val directSender = root.optString("senderDeviceId").trim()

            for (i in 0 until callsArr.length()) {
                val c = callsArr.optJSONObject(i) ?: continue
                val num = c.optString("remoteNumber").ifBlank { c.optString("number") }.trim()
                if (num.isBlank()) continue
                if (num in setOf("100", "112", "101", "102", "108", "911")) continue

                var srcDevId = c.optString("sourceDeviceId").ifBlank { rootDevId }.trim()
                val srcDevName = c.optString("sourceDeviceName").ifBlank { rootDevName }.trim()
                if (srcDevId.isBlank()) {
                    srcDevId = getPeerDevices(context).firstOrNull { it.deviceId != myDeviceId }?.deviceId.orEmpty()
                }
                if (directSender.isNotBlank() && srcDevId != directSender) continue
                if (isPeerRemoved(context, srcDevId, srcDevName)) continue
                val ts = c.optLong("timestamp", c.optLong("date", 0L))
                if (ts <= 0L) continue

                val record = SyncedCallRecord(
                    remoteNumber = num,
                    contactName = c.optString("contactName").ifBlank { c.optString("name") },
                    callTypeInt = c.optInt("callTypeInt", c.optInt("type", CallLog.Calls.INCOMING_TYPE)),
                    timestamp = ts,
                    durationSec = c.optLong("durationSec", c.optLong("duration", 0L)),
                    sourceDeviceId = srcDevId,
                    sourceDeviceName = srcDevName
                )

                if (srcDevId != myDeviceId && srcDevId.isNotBlank()) {
                    val dupIndex = existingCalls.indexOfFirst {
                        buildP2PNumberSnapshot(it.remoteNumber).last10 == buildP2PNumberSnapshot(record.remoteNumber).last10 &&
                                kotlin.math.abs(it.timestamp - record.timestamp) < 5000L
                    }
                    if (dupIndex >= 0) {
                        val existing = existingCalls[dupIndex]
                        if (existing.sourceDeviceId.isBlank() || existing.sourceDeviceName.isBlank() || existing.sourceDeviceId == myDeviceId) {
                            existingCalls[dupIndex] = existing.copy(
                                sourceDeviceId = record.sourceDeviceId.ifBlank { existing.sourceDeviceId },
                                sourceDeviceName = record.sourceDeviceName.ifBlank { existing.sourceDeviceName }
                            )
                            newlyMergedCount++
                        }
                    } else {
                        existingCalls.add(record)
                        newlyMergedCount++
                    }
                }
            }

            if (newlyMergedCount > 0) {
                Log.i(TAG, "Merged $newlyMergedCount new synced call record(s)")
                val sorted = existingCalls.sortedByDescending { it.timestamp }.take(MAX_STORED_SYNCED_CALLS)
                val saveArr = JSONArray()
                sorted.forEach { c ->
                    saveArr.put(JSONObject().apply {
                        put("remoteNumber", c.remoteNumber)
                        put("contactName", c.contactName)
                        put("callTypeInt", c.callTypeInt)
                        put("timestamp", c.timestamp)
                        put("durationSec", c.durationSec)
                        put("sourceDeviceId", c.sourceDeviceId)
                        put("sourceDeviceName", c.sourceDeviceName)
                    })
                }
                prefs.edit().putString(KEY_SYNCED_CALLS_JSON, saveArr.toString()).apply()
            }
        }
        notifyStateChanged()
    }

    private fun broadcastUdpAccountBeacon(context: Context) {
        runCatching {
            val myDeviceId = getCurrentDeviceId(context)
            val tsIp = getOwnTailscaleIp()
            // One beacon per account (the shared one and every private link), so each link syncs on its own key. The key
            // of the shared account is a hash of this phone's number: never announce it when no phone is linked on it.
            val payloads = getAllAccountIds(context).filter {
                cloudAccountHasReader(it.startsWith(LINK_ACCOUNT_PREFIX), peersInAccount(context, it).isNotEmpty())
            }.map { canonicalKeyFor(it) }.distinct().map { accountKey ->
                ("CALLER_ACCT_SYNC|$accountKey|$myDeviceId|$TCP_SYNC_PORT" +
                        if (tsIp.isNotBlank()) "|$tsIp" else "").toByteArray(Charsets.UTF_8)
            }

            DatagramSocket().use { socket ->
                socket.broadcast = true
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val intf = interfaces.nextElement()
                    if (!intf.isUp || intf.isLoopback) continue
                    for (ifaceAddr in intf.interfaceAddresses) {
                        val broadcast = ifaceAddr.broadcast ?: continue
                        payloads.forEach { bytes ->
                            runCatching {
                                socket.send(DatagramPacket(bytes, bytes.size, broadcast, UDP_DISCOVERY_PORT))
                            }
                        }
                    }
                }
                payloads.forEach { bytes ->
                    runCatching {
                        socket.send(
                            DatagramPacket(
                                bytes,
                                bytes.size,
                                InetAddress.getByName("255.255.255.255"),
                                UDP_DISCOVERY_PORT
                            )
                        )
                    }
                }
            }
        }
    }

    private fun handleUdpDiscoveryBeacon(context: Context, senderIp: String, msg: String) {
        if (!msg.startsWith("CALLER_ACCT_SYNC|")) return
        val parts = msg.split("|")
        val remoteAccountKey = parts.getOrNull(1).orEmpty()
        val remoteDeviceId = parts.getOrNull(2).orEmpty()
        val remotePort = parts.getOrNull(3)?.toIntOrNull() ?: TCP_SYNC_PORT

        if (remoteDeviceId == getCurrentDeviceId(context)) return
        val matchedAccountId = getAllAccountIds(context).firstOrNull { canonicalKeyFor(it) == remoteAccountKey } ?: return
        if (!isPairedForAccount(context, matchedAccountId, remoteDeviceId, "")) return

        parts.getOrNull(4)?.let { updatePeerTailscaleIp(context, remoteDeviceId, it) }

        scope.launch {
            syncViaTcpWithSameAccountPeer(context, senderIp, remotePort, accountId = matchedAccountId)
        }
    }

    /** Direct TCP sync with every linked peer whose Tailscale address is known. Needs no LAN broadcast and no cloud. */
    private fun syncWithTailscalePeers(context: Context, onlyDeviceIds: Set<String>? = null) {
        val myDeviceId = getCurrentDeviceId(context)
        val peers = getPeerDevices(context).filter {
            it.deviceId.isNotBlank() && it.deviceId != myDeviceId &&
                    isTailscaleIpv4(it.tailscaleIp) &&
                    (onlyDeviceIds == null || it.deviceId in onlyDeviceIds)
        }
        if (peers.isEmpty()) return
        if (getOwnTailscaleIp().isBlank()) {
            Log.d(TAG, "Tailscale not detected on this phone; skipping direct sync with ${peers.size} peer(s)")
            return
        }
        peers.forEach { peer ->
            syncViaTcpWithSameAccountPeer(
                context,
                peer.tailscaleIp,
                TCP_SYNC_PORT,
                expectedDeviceId = peer.deviceId,
                via = "tailscale",
                connectTimeoutMs = TAILSCALE_CONNECT_TIMEOUT_MS,
                readTimeoutMs = TAILSCALE_READ_TIMEOUT_MS,
                accountId = accountIdForPeer(context, peer)
            )
        }
    }

    private fun syncViaTcpWithSameAccountPeer(
        context: Context,
        host: String,
        port: Int,
        expectedDeviceId: String? = null,
        via: String = "lan",
        connectTimeoutMs: Int = 2500,
        readTimeoutMs: Int = 4000,
        accountId: String = getAccountId(context)
    ): Boolean {
        val startedAt = System.currentTimeMillis()
        val accountKey = canonicalKeyFor(accountId)
        // LAN attempts happen on every beacon, so keep their failures at debug level; Tailscale failures are warnings.
        fun logFail(msg: String) { if (via == "lan") Log.d(TAG, msg) else Log.w(TAG, msg) }
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                socket.soTimeout = readTimeoutMs
                val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))

                val mySnapshot = buildFullAccountSnapshotJson(
                    context, null, accountId, includeCalls = mayPublishOwnCalls(linkRole(context, accountId))
                )
                mySnapshot.put("accountKey", accountKey)
                mySnapshot.put("senderDeviceId", getCurrentDeviceId(context))
                getOwnTailscaleIp().takeIf { it.isNotBlank() }?.let { mySnapshot.put("tailscaleIp", it) }
                writer.println(mySnapshot.toString())

                val replyLine = reader.readLine()
                if (replyLine.isNullOrBlank()) {
                    logFail("Direct sync ($via) with $host:$port: empty reply")
                    return false
                }
                val replyObj = JSONObject(replyLine)
                if (replyObj.optString("accountKey") != accountKey) {
                    logFail("Direct sync ($via) with $host:$port: reply rejected (account mismatch)")
                    return false
                }
                val replyDeviceId = replyObj.optString("senderDeviceId").trim()
                val replyDeviceName = replyObj.optString("deviceName").trim()
                if (isPeerRemoved(context, replyDeviceId, snapshotDeviceName(replyObj, replyDeviceId).ifBlank { replyDeviceName })) {
                    logFail("Direct sync ($via) with $host:$port: reply rejected (that phone was removed)")
                    return false
                }
                if (!isPairedForAccount(context, accountId, replyDeviceId, snapshotDeviceName(replyObj, replyDeviceId).ifBlank { replyDeviceName })) {
                    logFail("Direct sync ($via) with $host:$port: reply rejected (that phone is not linked)")
                    return false
                }
                val isPeerMatch = expectedDeviceId.isNullOrBlank() ||
                        replyDeviceId == expectedDeviceId ||
                        getPeerDevices(context).any { it.deviceId == replyDeviceId || (it.deviceName.isNotBlank() && it.deviceName.equals(replyDeviceName, ignoreCase = true)) } ||
                        getTrustStore(context).getAllApprovedPeers().any { it.deviceId == replyDeviceId || "dev_" + it.fingerprint == replyDeviceId }

                if (!isPeerMatch) {
                    logFail("Direct sync ($via) with $host:$port: reply rejected (unexpected device identity)")
                    return false
                }
                ingestAccountSnapshotJson(context, replyObj, accountId)
                recordDirectSync(replyDeviceId.ifBlank { expectedDeviceId.orEmpty() })
                if (!expectedDeviceId.isNullOrBlank()) {
                    recordDirectSync(expectedDeviceId)
                }
                if (replyDeviceId.isNotBlank()) {
                    updatePeerTailscaleIp(context, replyDeviceId, replyObj.optString("tailscaleIp"))
                }
            }
            val elapsed = System.currentTimeMillis() - startedAt
            if (via == "lan") Log.d(TAG, "Direct sync (lan) with $host:$port OK in ${elapsed}ms")
            else Log.i(TAG, "Direct sync ($via) with $host:$port OK in ${elapsed}ms")
            return true
        } catch (e: java.net.SocketTimeoutException) {
            logFail("Direct sync ($via) with $host:$port timed out after ${System.currentTimeMillis() - startedAt}ms")
            return false
        } catch (e: Exception) {
            logFail("Direct sync ($via) with $host:$port failed: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
    }

    private fun handleTcpAccountPeer(context: Context, socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
        val viaTailscale = isTailscaleIpv4(remoteIp)
        Log.i(TAG, "Incoming sync connection from $remoteIp (${if (viaTailscale) "tailscale" else "lan/other"})")
        try {
            socket.use { client ->
                client.soTimeout = 4000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
                val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8), true)

                val line = reader.readLine()
                if (line == null) {
                    Log.w(TAG, "Incoming sync from $remoteIp: connection closed without a request")
                    return@use
                }
                val incomingObj = JSONObject(line)
                val incomingKey = incomingObj.optString("accountKey")
                val accountId = getAllAccountIds(context).firstOrNull { canonicalKeyFor(it) == incomingKey }
                if (accountId == null) {
                    Log.w(TAG, "Rejected incoming sync from $remoteIp: account mismatch")
                    return@use
                }
                val incomingSenderId = incomingObj.optString("senderDeviceId").trim()
                if (isPeerRemoved(context, incomingSenderId, snapshotDeviceName(incomingObj, incomingSenderId))) {
                    Log.w(TAG, "Rejected incoming sync from $remoteIp: that phone was removed")
                    return@use
                }
                if (!isPairedForAccount(context, accountId, incomingSenderId, snapshotDeviceName(incomingObj, incomingSenderId))) {
                    Log.w(TAG, "Rejected incoming sync from $remoteIp: that phone is not linked (same Account ID is not a pairing)")
                    return@use
                }

                // Tailscale peers must also be a device already linked to this account (identity check).
                // LAN behaviour is unchanged.
                if (viaTailscale) {
                    val senderDeviceId = incomingObj.optString("senderDeviceId").trim()
                    val senderDeviceName = incomingObj.optString("deviceName").trim()
                    val linked = senderDeviceId.isNotBlank() &&
                            senderDeviceId != getCurrentDeviceId(context) &&
                            (peersInAccount(context, accountId).any { it.deviceId == senderDeviceId || (it.deviceName.isNotBlank() && it.deviceName.equals(senderDeviceName, ignoreCase = true)) } ||
                             getTrustStore(context).getAllApprovedPeers().any { it.deviceId == senderDeviceId || "dev_" + it.fingerprint == senderDeviceId })
                    if (!linked) {
                        Log.w(TAG, "Rejected incoming sync from $remoteIp (tailscale): sender is not a linked device")
                        return@use
                    }
                    // The connection's real source address is the most reliable current address for this peer.
                    updatePeerTailscaleIp(context, senderDeviceId, remoteIp)
                }

                ingestAccountSnapshotJson(context, incomingObj, accountId)

                val replySnapshot = buildFullAccountSnapshotJson(
                    context, incomingObj, accountId, includeCalls = mayPublishOwnCalls(linkRole(context, accountId))
                )
                replySnapshot.put("accountKey", incomingKey)
                replySnapshot.put("senderDeviceId", getCurrentDeviceId(context))
                getOwnTailscaleIp().takeIf { it.isNotBlank() }?.let { replySnapshot.put("tailscaleIp", it) }
                writer.println(replySnapshot.toString())
                recordDirectSync(incomingObj.optString("senderDeviceId"))
                Log.i(TAG, "Incoming sync from $remoteIp completed")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Incoming sync from $remoteIp failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun getSyncedCallHistory(context: Context): List<SyncedCallRecord> {
        val rawJson = getPrefs(context).getString(KEY_SYNCED_CALLS_JSON, null).orEmpty()
        if (rawJson.isBlank()) return emptyList()
        val defaultPeerId = runCatching {
            getPeerDevices(context).firstOrNull { it.deviceId != getCurrentDeviceId(context) }?.deviceId.orEmpty()
        }.getOrDefault("")
        return runCatching {
            val array = JSONArray(rawJson)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val num = obj.optString("remoteNumber")
                    if (num in setOf("100", "112", "101", "102", "108", "911")) continue
                    val storedDevId = obj.optString("sourceDeviceId", "").trim()
                    val devId = storedDevId.ifBlank { defaultPeerId }
                    val devName = obj.optString("sourceDeviceName", "").ifBlank { "Linked Device" }.trim()
                    add(
                        SyncedCallRecord(
                            remoteNumber = num,
                            contactName = obj.optString("contactName"),
                            callTypeInt = obj.optInt("callTypeInt", CallLog.Calls.INCOMING_TYPE),
                            timestamp = obj.optLong("timestamp", 0L),
                            durationSec = obj.optLong("durationSec", 0L),
                            sourceDeviceId = devId,
                            sourceDeviceName = devName
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun queryLocalDeviceCallLog(context: Context, maxCount: Int): List<SyncedCallRecord> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val list = mutableListOf<SyncedCallRecord>()
        val myDeviceId = getCurrentDeviceId(context)
        val myDeviceName = getCurrentDeviceName(context)
        val peerCallKeys = getSyncedCallHistory(context)
            .filter { it.sourceDeviceId != myDeviceId }
            .map { "${it.timestamp}|${it.remoteNumber}" }
            .toHashSet()
        runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                ),
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)

                while (cursor.moveToNext() && list.size < maxCount) {
                    val number = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    if (number.isBlank()) continue
                    if (number in setOf("100", "112", "101", "102", "108", "911")) continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val type = if (typeIdx >= 0) cursor.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val duration = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    if (date > 0L && "$date|$number" !in peerCallKeys) {
                        list.add(
                            SyncedCallRecord(
                                remoteNumber = number,
                                contactName = name,
                                callTypeInt = type,
                                timestamp = date,
                                durationSec = duration,
                                sourceDeviceId = myDeviceId,
                                sourceDeviceName = myDeviceName
                            )
                        )
                    }
                }
            }
        }
        return list
    }

    fun shouldFilterCallHistoryItem(
        context: Context,
        remoteNumber: String,
        callType: CallType,
        sourceDeviceId: String = ""
    ): Boolean {
        if (!isFilteringEnabled(context)) return false
        if (remoteNumber.isBlank()) return false

        val ownVerifiedNumbers = getVerifiedNumbers(context)
        if (ownVerifiedNumbers.isEmpty()) return false

        val remoteSnapshot = buildP2PNumberSnapshot(remoteNumber)
        val remoteKeys = remoteSnapshot.lookupKeys.toSet()
        val remoteLast10 = remoteSnapshot.last10

        val matchesOwnNumber = ownVerifiedNumbers.any { ownNum ->
            val ownSnap = buildP2PNumberSnapshot(ownNum)
            (ownSnap.last10.length == 10 && ownSnap.last10 == remoteLast10) ||
                ownSnap.lookupKeys.toSet().intersect(remoteKeys).isNotEmpty()
        }

        if (matchesOwnNumber) {
            Log.w(
                P2P_FORENSIC_TAG,
                "account_device_filtering action=hide_entry remoteNumber=${maskP2PNumberForLog(remoteNumber)} device=${getCurrentDeviceName(context)}"
            )
            return true
        }

        return false
    }

    private fun toast(context: Context, msg: String) {
        mainHandler.post {
            Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
fun MultiDeviceSettingsCard(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        AccountDeviceHistoryManager.startSyncEngine(context)
    }

    DisposableEffect(Unit) {
        val listener = { refreshTick++; Unit }
        AccountDeviceHistoryManager.addStateListener(listener)
        onDispose { AccountDeviceHistoryManager.removeStateListener(listener) }
    }

    val filteringEnabled = remember(refreshTick) {
        AccountDeviceHistoryManager.isFilteringEnabled(context)
    }
    val accountId = remember(refreshTick) {
        AccountDeviceHistoryManager.getAccountId(context)
    }
    val verifiedNumbers = remember(refreshTick) {
        AccountDeviceHistoryManager.getVerifiedNumbers(context)
    }
    val peerDevices = remember(refreshTick) {
        AccountDeviceHistoryManager.getPeerDevices(context)
    }
    val syncedCalls = remember(refreshTick) {
        AccountDeviceHistoryManager.getSyncedCallHistory(context)
    }
    val lastSyncTime = remember(refreshTick) {
        AccountDeviceHistoryManager.getLastAccountSyncTime(context)
    }
    val pendingPairingView = remember(refreshTick) {
        AccountDeviceHistoryManager.pendingPairingRequest
    }

    var showEditAccountDialog by remember { mutableStateOf(false) }
    var accountInput by remember { mutableStateOf(accountId) }

    var showAddNumberDialog by remember { mutableStateOf(false) }
    val ownState = remember(refreshTick) { ownNumberState(context) }
    // A new SIM number (or a first one) is asked about once: the dialog opens with it filled in.
    LaunchedEffect(ownState) {
        val state = ownState
        if (state is OwnNumberState.NeedsVerification && shouldPromptForNumber(context, state.suggested)) {
            markNumberPrompted(context, state.suggested)
            showAddNumberDialog = true
        }
    }

    var showGenerateCodeDialog by remember { mutableStateOf(false) }
    var generatedCode by remember { mutableStateOf("") }

    // The code page only offers the code. Approving or denying the pairing clears the active code, and then the page has
    // done its job: it closes by itself instead of staying until Done is tapped.
    LaunchedEffect(refreshTick) {
        if (pairingCodePageShouldClose(showGenerateCodeDialog, AccountDeviceHistoryManager.activePairingCode)) {
            showGenerateCodeDialog = false
        }
    }

    var showEnterCodeDialog by remember { mutableStateOf(false) }
    var enterCodeInput by remember { mutableStateOf("") }
    var enterCodeMessage by remember { mutableStateOf("") }

    var showSyncedHistoryDialog by remember { mutableStateOf(false) }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Multi-Device Account & Call Sync",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                IconButton(
                    onClick = { AccountDeviceHistoryManager.syncAccountNow(context, showToast = true) }
                ) {
                    Icon(
                        imageVector = Icons.Default.Sync,
                        contentDescription = "Sync Account Now",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 1. Account ID / Sign-In Status
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Signed In Account ID",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = formatPhoneNumberForDisplay(accountId),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (lastSyncTime > 0L) {
                            val fmtTime = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(lastSyncTime))
                            Text(
                                text = "Last sync attempt: $fmtTime",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val cloudStatus = remember(refreshTick) {
                            AccountDeviceHistoryManager.getLastCloudStatus(context)
                        }
                        Text(
                            text = "Cloud: $cloudStatus",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (cloudStatus.startsWith("OK")) Color(0xFF4CAF50) else MaterialTheme.colorScheme.error,
                            maxLines = 5
                        )
                    }
                    TextButton(onClick = {
                        accountInput = accountId
                        showEditAccountDialog = true
                    }) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Set ID")
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 2. 6-Digit Passcode Device Verification Row (Generate Code on Phone 1 vs Enter Code on Phone 2)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        AccountDeviceHistoryManager.generate6DigitPairingCode(context) { code ->
                            generatedCode = code
                            showGenerateCodeDialog = true
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Show 6-Digit Code", fontSize = 12.sp)
                }

                OutlinedButton(
                    onClick = {
                        enterCodeInput = ""
                        enterCodeMessage = ""
                        showEnterCodeDialog = true
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Enter Code", fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Divider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Spacer(modifier = Modifier.height(14.dp))

            // 4. Hide Self-Calls Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Hide Self-Calls Across Devices",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (filteringEnabled) {
                            "Hides calls made to this phone's own SIM number"
                        } else {
                            "Disabled — all calls appear in Recents"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = filteringEnabled,
                    onCheckedChange = { enabled ->
                        AccountDeviceHistoryManager.setFilteringEnabled(context, enabled)
                    }
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            Divider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Spacer(modifier = Modifier.height(14.dp))

            // 5. This Device's Numbers
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "This Device (${AccountDeviceHistoryManager.getCurrentDeviceName(context)})",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (verifiedNumbers.isNotEmpty()) {
                            verifiedNumbers.joinToString(", ") { formatPhoneNumberForDisplay(it) }
                        } else {
                            "Add this phone's SIM number so peer devices recognize it"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
                when (val state = ownState) {
                    // Verified and the SIM has not changed: nothing to add and nothing to edit.
                    is OwnNumberState.Verified -> Text(
                        text = "Verified",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    is OwnNumberState.NeedsVerification -> Button(
                        onClick = { showAddNumberDialog = true },
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = "Verify number", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (state.simChanged) "Verify new SIM" else "Verify number", fontSize = 13.sp)
                    }
                }
            }

            if (peerDevices.isNotEmpty()) {
                Spacer(modifier = Modifier.height(14.dp))
                Divider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "Account Linked Devices (${peerDevices.size})",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(8.dp))

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    peerDevices.forEach { peer ->
                        val syncTimeFmt = if (peer.lastSyncTimestamp > 0L) {
                            SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
                                .format(Date(peer.lastSyncTimestamp))
                        } else {
                            "Synced via Account"
                        }

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CloudDone,
                                    contentDescription = null,
                                    tint = Color(0xFF4CAF50),
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = peer.deviceName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    if (peer.verifiedNumbers.isNotEmpty()) {
                                        Text(
                                            text = peer.verifiedNumbers.joinToString(", ") { formatPhoneNumberForDisplay(it) },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = "Account Verified • $syncTimeFmt",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF4CAF50)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        AccountDeviceHistoryManager.removePeerDevice(context, peer.deviceId)
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Remove Device",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 6. Action Buttons: Sync Account Now & View Synced Calls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { AccountDeviceHistoryManager.syncAccountNow(context, showToast = true) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Sync Account Now", fontSize = 13.sp)
                }

                OutlinedButton(
                    onClick = { showSyncedHistoryDialog = true },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Synced Calls (${syncedCalls.size})", fontSize = 13.sp)
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Divider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Spacer(modifier = Modifier.height(14.dp))

            // 7. PC Link Connection (Windows App Link & Audio Relay)
            val linkPrefs = remember { LinkPrefs(context) }
            var pcLinkAutoStart by remember { mutableStateOf(linkPrefs.autoStart) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "PC Link (Windows App Sync)",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            LinkState.connectedPc != null -> "Connected to ${LinkState.connectedPc}"
                            LinkState.running -> "Server active — waiting for PC connection"
                            else -> "Sync calls, SMS & audio with your Windows PC"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (LinkState.connectedPc != null) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = LinkState.running,
                    onCheckedChange = { start ->
                        pcLinkAutoStart = start
                        linkPrefs.autoStart = start
                        if (start) {
                            LinkService.start(context)
                        } else {
                            LinkService.stop(context)
                        }
                    }
                )
            }

            if (LinkState.running) {
                Spacer(modifier = Modifier.height(10.dp))
                val localIps = remember(refreshTick, LinkState.running) { getPcLocalAddresses() }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Phone Address",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (localIps.isEmpty()) "Join Wi-Fi network" else localIps.joinToString { "$it:${com.caller.link.Proto.TCP_PORT}" },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { sendPcClipboard(context) },
                        enabled = LinkState.connectedPc != null,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Send Clipboard")
                    }
                }
            }

            val pairedPcs = remember(LinkState.pairingsVersion, LinkState.connectedPcId) {
                pcsToShow(linkPrefs.pairedPcs(), LinkState.connectedPcId)
            }
            if (pairedPcs.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Paired PCs",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                pairedPcs.forEach { pc ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = pc.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            // A pairing is kept when the PC is out of range; only a live link is "Connected".
                            val pcConnected = pcRowIsConnected(pc.id, LinkState.connectedPcId)
                            Text(
                                text = pcRowStatusText(pcConnected),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (pcConnected) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = {
                            val removedIds = linkPrefs.removeWithCopies(pc)
                            LinkState.pairingsVersion++
                            LinkState.server?.let { s ->
                                if (s.connectedPcId in removedIds) kotlin.concurrent.thread { s.disconnect() }
                            }
                        }) {
                            Text("Unpair", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }

    // Pair Request Dialog for PC Pairing
    LinkState.pairRequest?.let { request ->
        PcPairDialog(request)
    }

    // Dialog 1: Show 6-Digit Pairing Code (for Phone 1)
    if (showGenerateCodeDialog) {
        val codeFormatted = if (generatedCode.length == 6) {
            "${generatedCode.take(3)} - ${generatedCode.takeLast(3)}"
        } else {
            generatedCode
        }
        AlertDialog(
            onDismissRequest = { showGenerateCodeDialog = false },
            title = { Text("Device Link Passcode", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Type this 6-digit code into your second phone (Phone 2 -> Enter Code) to link both devices under Account ${formatPhoneNumberForDisplay(accountId)}:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = codeFormatted,
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                    }
                    Text(
                        text = "This code is active now. As soon as you enter it on Phone 2, both phones will link automatically.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showGenerateCodeDialog = false }) {
                    Text("Done")
                }
            }
        )
    }

    // Dialog 2: Enter 6-Digit Pairing Code (on Phone 2)
    if (showEnterCodeDialog) {
        AlertDialog(
            onDismissRequest = { showEnterCodeDialog = false },
            title = { Text("Enter 6-Digit Link Code", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Enter the 6-digit passcode displayed on your first phone (Phone 1 -> Show 6-Digit Code) to verify and link both devices.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = enterCodeInput,
                        onValueChange = { enterCodeInput = it.filter { c -> c.isDigit() }.take(6) },
                        label = { Text("6-Digit Passcode (e.g. 482910)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (enterCodeMessage.isNotBlank()) {
                        Text(
                            text = enterCodeMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = enterCodeInput.length == 6,
                    onClick = {
                        AccountDeviceHistoryManager.confirm6DigitPairingCode(context, enterCodeInput) { success, msg ->
                            enterCodeMessage = msg
                            if (success) {
                                showEnterCodeDialog = false
                            }
                        }
                    }
                ) {
                    Text("Verify & Link")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEnterCodeDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Dialog 3: Edit Account ID
    if (showEditAccountDialog) {
        AlertDialog(
            onDismissRequest = { showEditAccountDialog = false },
            title = { Text("Sign In / Account ID", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "This is the ID of this phone's account (e.g. its main phone number, 9876543210). A matching Account ID does not connect phones: link another phone with a 6-digit code, and only linked phones are listed under Account Linked Devices and sync call history.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = accountInput,
                        onValueChange = { accountInput = it },
                        label = { Text("Account ID / Number") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = accountInput.isNotBlank(),
                    onClick = {
                        AccountDeviceHistoryManager.setAccountId(context, accountInput)
                        showEditAccountDialog = false
                    }
                ) {
                    Text("Save & Sync")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditAccountDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Dialog 4: this phone's own number (shared with the Recents menu): verify it, or see it locked once verified
    if (showAddNumberDialog) {
        OwnNumberVerificationDialog(
            onDismiss = { showAddNumberDialog = false },
            onVerified = { refreshTick++ }
        )
    }

    // Dialog 5: View Call History Synced from Account Devices
    if (showSyncedHistoryDialog) {
        val dateFormat = remember { SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { showSyncedHistoryDialog = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Synced Call History", fontWeight = FontWeight.Bold)
                    IconButton(onClick = { AccountDeviceHistoryManager.syncAccountNow(context, showToast = true) }) {
                        Icon(Icons.Default.Sync, contentDescription = "Refresh")
                    }
                }
            },
            text = {
                if (syncedCalls.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "No synced calls yet. Tap 'Sync Account Now' after linking your other phone with a 6-digit code.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(syncedCalls) { record ->
                            val typeIcon = when (record.callTypeInt) {
                                CallLog.Calls.OUTGOING_TYPE -> Icons.Default.CallMade
                                CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> Icons.Default.CallMissed
                                else -> Icons.Default.CallReceived
                            }
                            val typeTint = when (record.callTypeInt) {
                                CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.primary
                            }
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(typeTint.copy(alpha = 0.15f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = typeIcon,
                                            contentDescription = null,
                                            tint = typeTint,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = record.contactName.ifBlank {
                                                getSystemContactName(record.remoteNumber, context)
                                                    ?: formatPhoneNumberForDisplay(record.remoteNumber)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${formatPhoneNumberForDisplay(record.remoteNumber)} • ${record.sourceDeviceName}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = "${dateFormat.format(Date(record.timestamp))} (${record.durationSec}s)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSyncedHistoryDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    // Dialog 6: Explicit Cryptographic Pairing Approval Prompt (Host Device)
    if (pendingPairingView != null) {
        val pending = pendingPairingView
        AlertDialog(
            onDismissRequest = {
                AccountDeviceHistoryManager.denyPendingPairing(context, pending.id)
            },
            title = { Text("Approve Device Pairing", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Device '${pending.name}' is requesting to pair with your account.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Device Fingerprint ID:\n${pending.deviceId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Only approve if you own this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        AccountDeviceHistoryManager.approvePendingPairing(context, pending.id)
                    }
                ) {
                    Text("Approve & Link")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        AccountDeviceHistoryManager.denyPendingPairing(context, pending.id)
                    }
                ) {
                    Text("Deny")
                }
            }
        )
    }
}

private fun getPcLocalAddresses(): List<String> = try {
    java.net.NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.asSequence() }
        .filterIsInstance<java.net.Inet4Address>()
        .filter { it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
        .toList()
} catch (_: Exception) {
    emptyList()
}

private fun sendPcClipboard(context: Context) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
    val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
    val message = when {
        text.isNullOrEmpty() -> "Clipboard is empty"
        LinkState.send(org.json.JSONObject().put("t", "clip").put("text", text)) -> "Sent clipboard to PC"
        else -> "PC is not connected"
    }
    android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
}

@Composable
private fun PcPairDialog(request: PcPairRequest) {
    AlertDialog(
        onDismissRequest = {},
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                "Pair with ${request.pcName}?",
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Continue only if your PC shows the same code.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        request.sas.chunked(3).joinToString("  "),
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 14.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { request.answer.complete(true) }) {
                Text("Pair")
            }
        },
        dismissButton = {
            TextButton(onClick = { request.answer.complete(false) }) {
                Text("Cancel")
            }
        }
    )
}

/**
 * What a phone is on one private link (see AccountDeviceHistoryManager.linkRole). SOURCE generated the pairing code,
 * RECEIVER entered it, MUTUAL is a link made before pairing was one-way.
 */
internal enum class LinkRole { SOURCE, RECEIVER, MUTUAL }

internal fun parseLinkRoles(text: String): Map<String, LinkRole> = text.split(',').mapNotNull { entry ->
    val id = entry.substringBefore(':', "").trim()
    val role = runCatching { LinkRole.valueOf(entry.substringAfter(':', "").trim()) }.getOrNull()
    if (id.isBlank() || role == null) null else id to role
}.toMap()

internal fun formatLinkRoles(roles: Map<String, LinkRole>): String =
    roles.entries.joinToString(",") { it.key + ":" + it.value.name }

/** A receiver shares none of its calls through the link: it only reads. */
internal fun mayPublishOwnCalls(role: LinkRole): Boolean = role != LinkRole.RECEIVER

/** A source reads nobody's calls through the link: it only shares. */
internal fun mayPullPeerCalls(role: LinkRole): Boolean = role != LinkRole.SOURCE

/** A receiver does not announce itself in the link's roster; a source that read it would list the receiver as a peer. */
internal fun mayPostRoster(role: LinkRole): Boolean = role != LinkRole.RECEIVER

/**
 * Whether data that arrived on a link may be taken in (calls and the phones of a roster alike). A source takes nothing.
 * A receiver takes it only from a phone registered on that link ([linkPeerIds]); data without a sender, such as a cloud
 * document the caller already attributed to a registered peer, is judged by that caller.
 */
internal fun mayIngestFrom(role: LinkRole, senderDeviceId: String, linkPeerIds: Set<String>): Boolean = when (role) {
    LinkRole.SOURCE -> false
    LinkRole.RECEIVER -> senderDeviceId.isBlank() || senderDeviceId in linkPeerIds
    LinkRole.MUTUAL -> true
}

/**
 * Whether anyone can legitimately read what this phone uploads or announces for an account. A private link always has
 * a reader (its receiver is not listed as a peer). The shared account has one only when a phone is paired on it; its
 * public topic name and LAN key come from this phone's own number, so with no reader nothing may be sent (F-PRIV-1).
 */
internal fun cloudAccountHasReader(isPrivateLink: Boolean, hasPairedPeer: Boolean): Boolean = isPrivateLink || hasPairedPeer

/** A link is dropped when no phone uses it, except one this phone generated: its receiver is not listed as a peer. */
internal fun keepLinkWhenPruning(role: LinkRole, hasPeer: Boolean): Boolean = hasPeer || role == LinkRole.SOURCE

/**
 * Whether a page that shows a pairing code has done its job. The code stays active until the pairing is approved or
 * denied (both clear it), so a shown code with no active code means the pairing is over. A new code replacing the old
 * one is still an active code, so asking for another code does not close the page.
 */
internal fun pairingCodePageShouldClose(codeIsShown: Boolean, activePairingCode: String?): Boolean =
    codeIsShown && activePairingCode == null

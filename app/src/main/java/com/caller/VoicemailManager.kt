package com.caller

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.VoicemailContract
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.annotation.SuppressLint
import android.content.Intent
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.io.File
import java.net.URLEncoder

data class VoicemailItem(
    val id: Long,
    val number: String,
    val date: Long,
    val durationSec: Long,
    val isRead: Boolean,
    val audioUri: Uri,
    /** true = message recorded by our own call screening, false = carrier Visual Voicemail. */
    val isLocal: Boolean = false,
    /** Set for Twilio voicemails from the voicemail server (audio is downloaded on play). */
    val remoteId: String? = null,
    val transcript: String? = null
)

/**
 * Reads carrier Visual Voicemail from the system VoicemailContract provider.
 * READ/WRITE_VOICEMAIL are granted automatically by the Dialer role, so there is no runtime prompt.
 * Carriers without Visual Voicemail (most Indian carriers) leave this table empty; the UI then
 * offers "Call voicemail" instead.
 */
object VoicemailManager {
    private const val TAG = "VoicemailManager"
    private const val READ_VOICEMAIL = "com.android.voicemail.permission.READ_VOICEMAIL"
    private const val WRITE_VOICEMAIL = "com.android.voicemail.permission.WRITE_VOICEMAIL"

    fun canRead(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, READ_VOICEMAIL) == PackageManager.PERMISSION_GRANTED

    suspend fun getVoicemails(context: Context): List<VoicemailItem> = withContext(Dispatchers.IO) {
        if (!canRead(context)) return@withContext emptyList()
        val result = mutableListOf<VoicemailItem>()
        val projection = arrayOf(
            VoicemailContract.Voicemails._ID,
            VoicemailContract.Voicemails.NUMBER,
            VoicemailContract.Voicemails.DATE,
            VoicemailContract.Voicemails.DURATION,
            VoicemailContract.Voicemails.IS_READ,
            VoicemailContract.Voicemails.HAS_CONTENT
        )
        try {
            context.contentResolver.query(
                VoicemailContract.Voicemails.CONTENT_URI,
                projection,
                "${VoicemailContract.Voicemails.DELETED} = 0",
                null,
                "${VoicemailContract.Voicemails.DATE} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails._ID)
                val numberCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails.NUMBER)
                val dateCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails.DATE)
                val durationCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails.DURATION)
                val readCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails.IS_READ)
                val contentCol = c.getColumnIndexOrThrow(VoicemailContract.Voicemails.HAS_CONTENT)
                while (c.moveToNext()) {
                    if (c.getInt(contentCol) != 1) continue
                    val id = c.getLong(idCol)
                    result += VoicemailItem(
                        id = id,
                        number = c.getString(numberCol).orEmpty().ifBlank { "Unknown" },
                        date = c.getLong(dateCol),
                        durationSec = c.getLong(durationCol),
                        isRead = c.getInt(readCol) == 1,
                        audioUri = ContentUris.withAppendedId(VoicemailContract.Voicemails.CONTENT_URI, id)
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "query failed: ${e.message}")
        }
        result
    }

    private const val LOCAL_PREFS = "local_voicemail"
    private const val LOCAL_READ_KEY = "read_ids"

    /** Messages recorded by call screening ("Voicemail_<number>_<time>.m4a" files this app saved). */
    suspend fun getLocalVoicemails(context: Context): List<VoicemailItem> = withContext(Dispatchers.IO) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return@withContext emptyList()
        val readIds = context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .getStringSet(LOCAL_READ_KEY, emptySet()).orEmpty()
        val result = mutableListOf<VoicemailItem>()
        val collection = android.provider.MediaStore.Audio.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val projection = arrayOf(
            android.provider.MediaStore.Audio.Media._ID,
            android.provider.MediaStore.Audio.Media.DISPLAY_NAME,
            android.provider.MediaStore.Audio.Media.DATE_ADDED,
            android.provider.MediaStore.Audio.Media.DURATION
        )
        try {
            context.contentResolver.query(
                collection,
                projection,
                "${android.provider.MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?",
                arrayOf("${MyInCallService.VOICEMAIL_FILE_PREFIX}%"),
                "${android.provider.MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATE_ADDED)
                val durCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DURATION)
                val seenNames = HashSet<String>()
                while (c.moveToNext()) {
                    val name = c.getString(nameCol).orEmpty()
                    // The recorder exports each file to two folders; show it once.
                    if (!name.startsWith("${MyInCallService.VOICEMAIL_FILE_PREFIX}_") || !seenNames.add(name)) continue
                    val id = c.getLong(idCol)
                    val number = name.split('_').getOrNull(1).orEmpty().takeIf { it != "unknown" } ?: "Unknown"
                    result += VoicemailItem(
                        id = id,
                        number = number,
                        date = c.getLong(dateCol) * 1000L,
                        durationSec = c.getLong(durCol) / 1000L,
                        isRead = readIds.contains(id.toString()),
                        audioUri = ContentUris.withAppendedId(collection, id),
                        isLocal = true
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "local voicemail query failed: ${e.message}")
        }
        result
    }

    suspend fun markLocalAsRead(context: Context, id: Long) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
        val ids = prefs.getStringSet(LOCAL_READ_KEY, emptySet()).orEmpty() + id.toString()
        prefs.edit().putStringSet(LOCAL_READ_KEY, ids).apply()
    }

    suspend fun markAsRead(context: Context, id: Long) = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(context, WRITE_VOICEMAIL) != PackageManager.PERMISSION_GRANTED) return@withContext
        try {
            val values = ContentValues().apply { put(VoicemailContract.Voicemails.IS_READ, 1) }
            context.contentResolver.update(
                ContentUris.withAppendedId(VoicemailContract.Voicemails.CONTENT_URI, id), values, null, null
            )
        } catch (e: Exception) {
            Log.e(TAG, "markAsRead failed: ${e.message}")
        }
    }

    /** Dials the carrier voicemail box of the default SIM through Telecom (voicemail: scheme). */
    fun callCarrierVoicemail(context: Context): Boolean {
        // Same outgoing-dial guard as the keypad: nothing is dialled while another dial is still being set up.
        val attemptId = DialAttempts.tryAcquire(context, source = "voicemail") ?: return false
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            DialAttempts.guard.dispatch(attemptId, "voicemail") {
                telecom.placeCall(Uri.fromParts("voicemail", "", null), null)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "voicemail call not permitted: ${e.message}")
            false
        } catch (e: Exception) {
            Log.e(TAG, "voicemail call failed: ${e.message}")
            false
        }
    }
}

// Voicemail server (Cloudflare Worker, see /voicemail-server). Blank = Twilio voicemail off.
const val VOICEMAIL_SERVER_URL = "https://caller-voicemail.vishwacaller.workers.dev"

/** Twilio number that answers forwarded calls, in full international format. */
const val TWILIO_VOICEMAIL_NUMBER = "+15104910090"

private const val VOICEMAIL_PREFS = "voicemail_prefs"
private const val KEY_FORWARDING_ENABLED = "forwarding_enabled"
private const val KEY_VOICEMAIL_KEY = "voicemail_key"

/**
 * Carrier call forwarding to the Twilio number (standard GSM codes):
 *   **004*NUMBER#          no answer + busy + unreachable together (try this first)
 *   **61*NUMBER**SECONDS#  no answer (after SECONDS: 5..30)
 *   **67*NUMBER#           busy
 *   **62*NUMBER#           unreachable / switched off
 *   ##004#                 cancel all conditional forwarding
 */
object VoicemailForwarding {
    fun enableAllCode() = "**004*$TWILIO_VOICEMAIL_NUMBER#"
    fun noAnswerCode(ringSeconds: Int = 20) = "**61*$TWILIO_VOICEMAIL_NUMBER**${ringSeconds.coerceIn(5, 30) / 5 * 5}#"
    fun busyCode() = "**67*$TWILIO_VOICEMAIL_NUMBER#"
    fun unreachableCode() = "**62*$TWILIO_VOICEMAIL_NUMBER#"
    const val DISABLE_CODE = "##004#"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_FORWARDING_ENABLED, false)

    fun setEnabledFlag(context: Context, enabled: Boolean) {
        context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FORWARDING_ENABLED, enabled).apply()
    }

    /**
     * Sends one MMI code to the carrier; the phone shows the carrier's reply in a system dialog.
     * As the default dialer the app can hand it to Telecom; otherwise it dials the code.
     */
    @SuppressLint("MissingPermission")
    fun sendCode(context: Context, code: String) {
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (telecom?.defaultDialerPackage == context.packageName) {
            try {
                if (telecom.handleMmi(code)) return
            } catch (_: SecurityException) {
                // fall through to ACTION_CALL
            }
        }
        context.startActivity(
            Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(code))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/** The voicemail key the owner chose (the voicemail server's VOICEMAIL_KEY secret). Kept on this phone only. */
internal object VoicemailKeyStore {
    fun get(context: Context): String? =
        context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_VOICEMAIL_KEY, null)?.takeIf { voicemailKeyProblem(it) == null }

    fun isSet(context: Context): Boolean = get(context) != null

    fun save(context: Context, key: String) {
        context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_VOICEMAIL_KEY, key.trim()).apply()
    }
}

/** Twilio voicemails from the server. Signs in with the voicemail key (the server's VOICEMAIL_KEY secret). */
object VoicemailServerClient {
    fun isAvailable(context: Context): Boolean =
        VOICEMAIL_SERVER_URL.isNotBlank() && VoicemailKeyStore.isSet(context)

    suspend fun list(context: Context): List<VoicemailItem> = withContext(Dispatchers.IO) {
        if (!isAvailable(context)) return@withContext emptyList()
        val body = request(context, "GET", "/voicemails") ?: return@withContext emptyList()
        val arr = JSONArray(body)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val remoteId = o.getString("id")
            VoicemailItem(
                id = remoteId.hashCode().toLong(),
                number = o.optString("callerName").takeIf { it.isNotBlank() && it != "null" }
                    ?: o.optString("from", "Unknown"),
                date = o.optLong("createdAt"),
                durationSec = o.optLong("durationSec"),
                isRead = o.optBoolean("heard"),
                audioUri = Uri.EMPTY,
                remoteId = remoteId,
                transcript = o.optString("transcript").takeIf { it.isNotBlank() && it != "null" }
            )
        }
    }

    suspend fun markHeard(context: Context, remoteId: String) = withContext(Dispatchers.IO) {
        if (!isAvailable(context)) return@withContext
        runCatching { request(context, "POST", "/voicemails/${enc(remoteId)}/heard") }
    }

    suspend fun delete(context: Context, remoteId: String): Boolean = withContext(Dispatchers.IO) {
        if (!isAvailable(context)) return@withContext false
        runCatching { request(context, "DELETE", "/voicemails/${enc(remoteId)}") != null }.getOrDefault(false)
    }

    /**
     * Downloads the audio into the cache and returns a local file Uri for the shared player.
     * (The system media player can't reach the server on Jio, which blocks *.workers.dev DNS.)
     */
    suspend fun downloadAudio(context: Context, remoteId: String): Uri? = withContext(Dispatchers.IO) {
        if (!isAvailable(context)) return@withContext null
        val file = File(context.cacheDir, "voicemail_${remoteId.filter { it.isLetterOrDigit() }}.mp3")
        if (file.length() > 0L) return@withContext Uri.fromFile(file)
        runCatching {
            val req = Request.Builder()
                .url(VOICEMAIL_SERVER_URL.trimEnd('/') + "/voicemails/${enc(remoteId)}/audio")
                .withLogin(context)
                .build()
            serverHttpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                response.body?.byteStream()?.use { input -> file.outputStream().use { input.copyTo(it) } }
                Uri.fromFile(file)
            }
        }.getOrNull()
    }

    /** Body text on 2xx (empty for 204), null otherwise. */
    private fun request(context: Context, method: String, path: String): String? {
        val req = Request.Builder()
            .url(VOICEMAIL_SERVER_URL.trimEnd('/') + path)
            .method(method, if (method == "POST") ByteArray(0).toRequestBody(null) else null)
            .withLogin(context)
            .build()
        serverHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return null
            return response.body?.string().orEmpty()
        }
    }

    private fun Request.Builder.withLogin(context: Context): Request.Builder {
        VoicemailKeyStore.get(context)?.let { header("X-Voicemail-Key", it) }
        // A server from before the secret key still reads the P2P login key, so it is sent as well until that server is replaced.
        p2pServerToken(context)?.let { header("Authorization", "Bearer $it") }
        return this
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

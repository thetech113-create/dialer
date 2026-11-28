package com.caller

import com.caller.security.Crypto

/*
 * Documents of a private phone link travel over public ntfy.sh topics. They are sealed with AES-256-GCM under a key
 * derived from the link id, which only the two linked phones hold (the topic names are hashes of it, so reading a
 * topic does not give the key).
 */
private val SEAL_SALT = "caller_cloud_doc_v1".toByteArray(Charsets.UTF_8)
private val SEAL_INFO = "aes-gcm".toByteArray(Charsets.UTF_8)
private val SEAL_AAD = "caller_cloud_doc_v1".toByteArray(Charsets.UTF_8)

internal fun cloudSealKey(linkAccountId: String): ByteArray =
    Crypto.hkdfSha256(linkAccountId.trim().lowercase().toByteArray(Charsets.UTF_8), SEAL_SALT, SEAL_INFO)

/** Returns (iv, ciphertext+tag), both Base64. */
internal fun sealCloudText(linkAccountId: String, plain: String): Pair<String, String> {
    val sealed = Crypto.encryptAesGcm(cloudSealKey(linkAccountId), plain.toByteArray(Charsets.UTF_8), SEAL_AAD)
    return sealed.ivB64 to sealed.ciphertextAndTagB64
}

/** The plain text, or null when it was not sealed with this link's key or was changed. */
internal fun openCloudText(linkAccountId: String, ivB64: String, ciphertextB64: String): String? = runCatching {
    String(Crypto.decryptAesGcm(cloudSealKey(linkAccountId), ivB64, ciphertextB64, SEAL_AAD), Charsets.UTF_8)
}.getOrNull()

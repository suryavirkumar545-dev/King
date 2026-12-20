package com.lagradost.cloudstream3.ui.account

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

object AccessGateManager {

    private const val PREFS_NAME = "app_gate_vault"
    private const val KEY_ISSUED_AT = "v_i"
    private const val KEY_EXPIRES_AT = "v_e"
    private const val KEY_TOKEN = "v_t"
    private const val KEY_HIGH_WATER = "v_hw"
    private const val KEY_HIGH_WATER_SIG = "v_hws"
    private const val KEY_FAIL_COUNT = "v_fc"
    private const val KEY_LOCK_UNTIL = "v_lu"

    private const val PBKDF2_ITERATIONS = 12_000
    private const val PBKDF2_KEY_BITS = 256
    private const val MAX_ATTEMPTS_BEFORE_COOLDOWN = 5
    private const val COOLDOWN_MS = 15_000L

    private const val MASK_A = 6861051372073860173L
    private const val MASK_B = 3206028247985778225L
    private const val ENC_DEADLINE = 8307243316019492452L

    private val ENC_SALT = intArrayOf(
        0xC7, 0xBA, 0xD4, 0x2F, 0xE4, 0xC6, 0x71, 0x31,
        0x22, 0xF6, 0xE9, 0x7B, 0xE4, 0x2B, 0x03, 0x4B
    )

    private val ENC_DIGEST_A = intArrayOf(
        0x5A, 0xDA, 0x75, 0x54, 0x75, 0xC1, 0x05, 0x90,
        0x32, 0xDF, 0x65, 0x4E, 0x0B, 0xFE, 0xA5, 0xD5
    )

    private val ENC_DIGEST_B = intArrayOf(
        0xA4, 0x0A, 0x69, 0xA9, 0x03, 0x35, 0x44, 0x37,
        0x9F, 0x05, 0xE1, 0x4B, 0x56, 0x74, 0xA9, 0x9D
    )

    private val ENC_PEPPER = intArrayOf(
        0x7D, 0xE7, 0x7F, 0x02, 0x7E, 0xF1, 0x8B, 0x0E,
        0x3A, 0x44, 0xC6, 0x26, 0x24, 0xAA, 0x21, 0xDB
    )

    sealed class UnlockResult {
        data object Success : UnlockResult()
        data object Empty : UnlockResult()
        data object Invalid : UnlockResult()
        data object Expired : UnlockResult()
        data class Cooldown(val remainingSeconds: Int) : UnlockResult()
    }

    internal fun deadlineEpochMs(): Long = ENC_DEADLINE xor MASK_A xor MASK_B

    private fun decodeMasked(encoded: IntArray, step: Int, offset: Int): ByteArray {
        val out = ByteArray(encoded.size)
        for (i in encoded.indices) {
            val mask = (i * step + offset) and 0xFF
            out[i] = ((encoded[i] xor mask) and 0xFF).toByte()
        }
        return out
    }

    private fun expectedDigest(): ByteArray {
        val combined = IntArray(ENC_DIGEST_A.size + ENC_DIGEST_B.size)
        ENC_DIGEST_A.copyInto(combined, 0)
        ENC_DIGEST_B.copyInto(combined, ENC_DIGEST_A.size)
        return decodeMasked(combined, step = 53, offset = 0xA7)
    }

    private fun saltBytes(): ByteArray = decodeMasked(ENC_SALT, step = 37, offset = 0x5B)

    private fun pepperBytes(): ByteArray = decodeMasked(ENC_PEPPER, step = 29, offset = 0x33)

    internal fun normalizeInput(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

    private fun deriveDigest(normalized: String): ByteArray {
        val spec = PBEKeySpec(
            normalized.toCharArray(),
            saltBytes(),
            PBKDF2_ITERATIONS,
            PBKDF2_KEY_BITS
        )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun sha256Hex(vararg parts: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            md.update(part)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @SuppressLint("HardwareIds")
    private fun deviceBinding(context: Context): String {
        return try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                ?.takeIf { it.isNotBlank() } ?: context.packageName
        } catch (_: Throwable) {
            context.packageName
        }
    }

    private fun sessionSignature(
        deviceId: String,
        issuedAt: Long,
        expiresAt: Long
    ): String = sha256Hex(
        deviceId.toByteArray(Charsets.UTF_8),
        issuedAt.toString().toByteArray(Charsets.UTF_8),
        expiresAt.toString().toByteArray(Charsets.UTF_8),
        expectedDigest(),
        pepperBytes()
    )

    private fun highWaterSignature(deviceId: String, hw: Long): String = sha256Hex(
        "hw".toByteArray(Charsets.UTF_8),
        deviceId.toByteArray(Charsets.UTF_8),
        hw.toString().toByteArray(Charsets.UTF_8),
        pepperBytes()
    )

    private fun readVerifiedHighWater(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hw = prefs.getLong(KEY_HIGH_WATER, 0L)
        val sig = prefs.getString(KEY_HIGH_WATER_SIG, null) ?: return 0L
        if (hw <= 0L) return 0L
        val expected = highWaterSignature(deviceBinding(context), hw)
        return if (MessageDigest.isEqual(
                sig.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
        ) hw else 0L
    }

    private fun updateHighWater(context: Context, candidateMs: Long) {
        val current = readVerifiedHighWater(context)
        if (candidateMs > current) {
            val sig = highWaterSignature(deviceBinding(context), candidateMs)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_HIGH_WATER, candidateMs)
                .putString(KEY_HIGH_WATER_SIG, sig)
                .apply()
        }
    }

    internal fun effectiveTimeMs(localNow: Long, lastSeen: Long, networkNow: Long?): Long {
        var best = maxOf(localNow, lastSeen)
        if (networkNow != null && networkNow > best) {
            best = networkNow
        }
        return best
    }

    internal fun verifyKeyMaterial(rawInput: String): Boolean {
        val normalized = normalizeInput(rawInput)
        if (normalized.isEmpty()) return false
        val derived = deriveDigest(normalized)
        return MessageDigest.isEqual(derived, expectedDigest())
    }

    fun isExpired(context: Context, networkTimeMs: Long? = null): Boolean {
        val localNow = System.currentTimeMillis()
        val lastSeen = readVerifiedHighWater(context)
        val effective = effectiveTimeMs(localNow, lastSeen, networkTimeMs)
        updateHighWater(context, effective)
        return effective > deadlineEpochMs()
    }

    fun isUnlocked(context: Context, networkTimeMs: Long? = null): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val issuedAt = prefs.getLong(KEY_ISSUED_AT, 0L)
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        val storedToken = prefs.getString(KEY_TOKEN, null) ?: return false

        val deadline = deadlineEpochMs()
        if (issuedAt <= 0L || expiresAt <= 0L || expiresAt > deadline) {
            clearSession(context)
            return false
        }

        val effectiveNow = effectiveTimeMs(
            localNow = System.currentTimeMillis(),
            lastSeen = readVerifiedHighWater(context),
            networkNow = networkTimeMs
        )
        updateHighWater(context, effectiveNow)

        if (effectiveNow > deadline || effectiveNow > expiresAt) {
            clearSession(context)
            return false
        }

        val expectedToken = sessionSignature(deviceBinding(context), issuedAt, expiresAt)
        val valid = MessageDigest.isEqual(
            storedToken.toByteArray(Charsets.UTF_8),
            expectedToken.toByteArray(Charsets.UTF_8)
        )
        if (!valid) {
            clearSession(context)
        }
        return valid
    }

    fun remainingCooldownSeconds(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lockUntil = prefs.getLong(KEY_LOCK_UNTIL, 0L)
        val now = System.currentTimeMillis()
        if (lockUntil <= now) return 0
        return (((lockUntil - now) + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    fun verifyAndUnlock(
        context: Context,
        rawInput: String,
        networkTimeMs: Long? = null
    ): UnlockResult {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val localNow = System.currentTimeMillis()
        val effectiveNow = effectiveTimeMs(
            localNow = localNow,
            lastSeen = readVerifiedHighWater(context),
            networkNow = networkTimeMs
        )
        updateHighWater(context, effectiveNow)

        val deadline = deadlineEpochMs()
        if (effectiveNow > deadline) {
            clearSession(context)
            return UnlockResult.Expired
        }

        val cooldown = remainingCooldownSeconds(context)
        if (cooldown > 0) {
            return UnlockResult.Cooldown(cooldown)
        }

        val normalized = normalizeInput(rawInput)
        if (normalized.isEmpty()) {
            return UnlockResult.Empty
        }

        if (!verifyKeyMaterial(normalized)) {
            val fails = prefs.getInt(KEY_FAIL_COUNT, 0) + 1
            val editor = prefs.edit().putInt(KEY_FAIL_COUNT, fails)
            return if (fails >= MAX_ATTEMPTS_BEFORE_COOLDOWN) {
                editor.putInt(KEY_FAIL_COUNT, 0)
                    .putLong(KEY_LOCK_UNTIL, localNow + COOLDOWN_MS)
                    .apply()
                UnlockResult.Cooldown((COOLDOWN_MS / 1000L).toInt())
            } else {
                editor.apply()
                UnlockResult.Invalid
            }
        }

        val token = sessionSignature(deviceBinding(context), effectiveNow, deadline)
        prefs.edit()
            .putLong(KEY_ISSUED_AT, effectiveNow)
            .putLong(KEY_EXPIRES_AT, deadline)
            .putString(KEY_TOKEN, token)
            .putInt(KEY_FAIL_COUNT, 0)
            .putLong(KEY_LOCK_UNTIL, 0L)
            .apply()
        return UnlockResult.Success
    }

    fun clearSession(context: Context) {
        AccountSelectActivity.hasLoggedIn = false
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ISSUED_AT)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_TOKEN)
            .apply()
    }

    /**
     * Best-effort UTC timestamp check via HTTPS response Date header to catch
     * devices whose local clock has been rolled backwards. Returns null if offline.
     */
    fun fetchNetworkTimeMs(): Long? {
        val endpoints = listOf(
            "https://www.google.com/generate_204",
            "https://1.1.1.1/cdn-cgi/trace"
        )
        for (endpoint in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 2500
                    readTimeout = 2500
                    instanceFollowRedirects = false
                    useCaches = false
                }
                val serverDate = conn.date
                if (serverDate > 0L) {
                    return serverDate
                }
            } catch (_: Throwable) {
                // Offline or blocked; fall back to next endpoint or local monotonic clock.
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    /**
     * Ensures the caller cannot proceed unless unlocked with a non-expired session.
     * Returns true if redirected to [AccessGateActivity] and the caller should return early.
     */
    fun redirectIfLocked(activity: Activity, forwardIntent: Intent? = null): Boolean {
        if (isUnlocked(activity)) return false
        val gateIntent = Intent(activity, AccessGateActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            val src = forwardIntent ?: activity.intent
            if (src != null) {
                if (src.data != null) putExtra(AccessGateActivity.EXTRA_FORWARD_DATA, src.data)
                if (src.action != null) putExtra(AccessGateActivity.EXTRA_FORWARD_ACTION, src.action)
                if (src.type != null) putExtra(AccessGateActivity.EXTRA_FORWARD_TYPE, src.type)
                if (src.extras != null) putExtra(AccessGateActivity.EXTRA_FORWARD_EXTRAS, src.extras)
            }
        }
        activity.startActivity(gateIntent)
        activity.finish()
        return true
    }
}

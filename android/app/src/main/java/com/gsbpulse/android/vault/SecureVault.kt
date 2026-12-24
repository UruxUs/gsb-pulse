package com.gsbpulse.android.vault

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.gsbpulse.android.data.AccountSafe
import com.gsbpulse.android.data.AppSettings
import com.gsbpulse.android.data.StoredAccount
import com.gsbpulse.android.data.maskTc
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Hardware-backed encrypted credential & settings store using Android Keystore (AES256-GCM).
 * Credentials never leave the device and are never printed to logs.
 */
class SecureVault(context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val isHardwareEncrypted: Boolean

    private val prefs: SharedPreferences

    init {
        var enc = false
        prefs = try {
            val masterKey = MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val p = EncryptedSharedPreferences.create(
                context.applicationContext,
                "gsb_pulse_vault_v1",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            enc = true
            p
        } catch (_: Throwable) {
            // Fallback for rare OEM ROMs with broken Keystore/Tink implementations
            context.applicationContext.getSharedPreferences("gsb_pulse_vault_fallback", Context.MODE_PRIVATE)
        }
        isHardwareEncrypted = enc
    }

    companion object {
        private const val KEY_ACCOUNTS = "accounts_json"
        private const val KEY_ACTIVE_ID = "active_account_id"
        private const val KEY_SETTINGS = "settings_json"
    }

    @Synchronized
    private fun readAccounts(): MutableList<StoredAccount> {
        val raw = runCatching { prefs.getString(KEY_ACCOUNTS, null) }.getOrNull() ?: return mutableListOf()
        return runCatching {
            json.decodeFromString<List<StoredAccount>>(raw).toMutableList()
        }.getOrElse { mutableListOf() }
    }

    @Synchronized
    private fun writeAccounts(list: List<StoredAccount>) {
        prefs.edit().putString(KEY_ACCOUNTS, json.encodeToString(list)).apply()
    }

    @Synchronized
    fun getSettings(): AppSettings {
        val raw = runCatching { prefs.getString(KEY_SETTINGS, null) }.getOrNull() ?: return AppSettings()
        return runCatching { json.decodeFromString<AppSettings>(raw) }.getOrElse { AppSettings() }
    }

    @Synchronized
    fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings {
        val next = transform(getSettings())
        prefs.edit().putString(KEY_SETTINGS, json.encodeToString(next)).apply()
        return next
    }

    @Synchronized
    fun getActiveAccountId(): String? {
        val accounts = readAccounts()
        val cur = runCatching { prefs.getString(KEY_ACTIVE_ID, null) }.getOrNull()
        if (cur != null && accounts.any { it.id == cur }) return cur
        val first = accounts.firstOrNull()?.id
        if (first != null) {
            prefs.edit().putString(KEY_ACTIVE_ID, first).apply()
        }
        return first
    }

    @Synchronized
    fun setActiveAccount(accountId: String): Boolean {
        val accounts = readAccounts()
        if (accounts.none { it.id == accountId }) return false
        prefs.edit().putString(KEY_ACTIVE_ID, accountId).apply()
        return true
    }

    @Synchronized
    fun listAccountsSafe(): List<AccountSafe> {
        val activeId = getActiveAccountId()
        return readAccounts().map { acc ->
            AccountSafe(
                id = acc.id,
                label = acc.label.ifBlank { "GSB Hesabı" },
                tcMasked = maskTc(acc.tc),
                isActive = acc.id == activeId,
                lastOwnerName = acc.lastOwnerName,
                lastRemainingMb = acc.lastRemainingMb,
                lastTotalMb = acc.lastTotalMb,
                lastSyncMs = acc.lastSyncMs,
            )
        }
    }

    @Synchronized
    fun getActiveCredentials(): Triple<String, String, String>? {
        val activeId = getActiveAccountId() ?: return null
        val acc = readAccounts().firstOrNull { it.id == activeId } ?: return null
        if (acc.tc.isBlank() || acc.password.isBlank()) return null
        return Triple(acc.id, acc.tc, acc.password)
    }

    @Synchronized
    fun addAccount(label: String, tc: String, password: String, makeActive: Boolean = true): AccountSafe {
        val cleanTc = tc.trim()
        val cleanPw = password.trim()
        require(cleanTc.length == 11 && cleanTc.all { it.isDigit() }) {
            "T.C. Kimlik Numarası 11 rakamdan oluşmalıdır."
        }
        require(cleanPw.isNotEmpty()) { "Şifre boş bırakılamaz." }

        val accounts = readAccounts()
        val existingIdx = accounts.indexOfFirst { it.tc == cleanTc }
        val finalLabel = label.trim().ifBlank { "Hesap ${accounts.size + 1}" }

        val stored = if (existingIdx >= 0) {
            val prev = accounts[existingIdx]
            prev.copy(label = finalLabel, password = cleanPw).also { accounts[existingIdx] = it }
        } else {
            StoredAccount(
                id = UUID.randomUUID().toString(),
                label = finalLabel,
                tc = cleanTc,
                password = cleanPw,
            ).also { accounts.add(it) }
        }
        writeAccounts(accounts)
        if (makeActive || getActiveAccountId() == null) {
            prefs.edit().putString(KEY_ACTIVE_ID, stored.id).apply()
        }
        return AccountSafe(
            id = stored.id,
            label = stored.label,
            tcMasked = maskTc(stored.tc),
            isActive = stored.id == getActiveAccountId(),
            lastOwnerName = stored.lastOwnerName,
            lastRemainingMb = stored.lastRemainingMb,
            lastTotalMb = stored.lastTotalMb,
            lastSyncMs = stored.lastSyncMs,
        )
    }

    @Synchronized
    fun updateAccount(accountId: String, label: String, tc: String, password: String): Boolean {
        val accounts = readAccounts()
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx < 0) return false
        val prev = accounts[idx]
        val cleanTc = tc.trim()
        val cleanPw = password.trim()
        if (cleanTc.isNotEmpty()) {
            require(cleanTc.length == 11 && cleanTc.all { it.isDigit() }) {
                "T.C. Kimlik Numarası 11 rakamdan oluşmalıdır."
            }
        }
        accounts[idx] = prev.copy(
            label = label.trim().ifBlank { prev.label },
            tc = cleanTc.ifEmpty { prev.tc },
            password = cleanPw.ifEmpty { prev.password },
        )
        writeAccounts(accounts)
        return true
    }

    @Synchronized
    fun deleteAccount(accountId: String) {
        val accounts = readAccounts().filterNot { it.id == accountId }
        writeAccounts(accounts)
        if (prefs.getString(KEY_ACTIVE_ID, null) == accountId) {
            prefs.edit().putString(KEY_ACTIVE_ID, accounts.firstOrNull()?.id).apply()
        }
    }

    @Synchronized
    fun updateAccountQuotaSnapshot(
        accountId: String,
        ownerName: String,
        remainingMb: Double?,
        totalMb: Double?,
    ) {
        val accounts = readAccounts()
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx < 0) return
        val cur = accounts[idx]
        accounts[idx] = cur.copy(
            lastOwnerName = ownerName.ifBlank { cur.lastOwnerName },
            lastRemainingMb = remainingMb ?: cur.lastRemainingMb,
            lastTotalMb = totalMb ?: cur.lastTotalMb,
            lastSyncMs = System.currentTimeMillis(),
        )
        writeAccounts(accounts)
    }
}

package com.indodevstudio.lensdrop.services

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object TransferSessionManager {
    private const val PREFS_NAME = "lensdrop_transfer_session"
    private const val KEY_SESSION_SIG = "active_session_signature"
    private const val KEY_COMPLETED_IDS = "completed_item_ids"

    /**
     * Membuat signature unik berdasarkan daftar ID item yang dipilih pada sesi ini.
     */
    fun buildSessionSignature(itemIds: List<String>): String {
        return itemIds.sorted().joinToString("|").hashCode().toString()
    }

    /**
     * Mengembalikan Set ID file yang sudah berhasil diekspor/upload jika sesi sebelumnya terputus.
     */
    fun getCompletedIdsForSession(context: Context, sessionSignature: String): MutableSet<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSig = prefs.getString(KEY_SESSION_SIG, null)
        if (savedSig != sessionSignature) {
            // Sesi baru -> reset riwayat sesi lama
            prefs.edit()
                .putString(KEY_SESSION_SIG, sessionSignature)
                .putString(KEY_COMPLETED_IDS, "[]")
                .apply()
            return mutableSetOf()
        }

        val raw = prefs.getString(KEY_COMPLETED_IDS, "[]") ?: "[]"
        val arr = JSONArray(raw)
        val set = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            set.add(arr.getString(i))
        }
        return set
    }

    fun markItemCompleted(context: Context, sessionSignature: String, itemId: String) {
        val set = getCompletedIdsForSession(context, sessionSignature)
        set.add(itemId)
        val arr = JSONArray().apply { set.forEach { put(it) } }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SESSION_SIG, sessionSignature)
            .putString(KEY_COMPLETED_IDS, arr.toString())
            .apply()
    }

    fun clearSession(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SESSION_SIG)
            .remove(KEY_COMPLETED_IDS)
            .apply()
    }
}
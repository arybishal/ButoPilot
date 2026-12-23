package com.autopilot.android.feature.proxy

import android.content.Context

enum class FreeProxySelectionMode(val label: String, val description: String) {
    RANDOM(
        "Random Proxy",
        "Selects a random healthy proxy from your verified proxy pool."
    ),
    TOP_TIER_ONLY(
        "Top Tier Country Only",
        "Selects only healthy proxies from Tier-1 countries (US, GB, CA, AU, DE, FR, NL, JP, SG, etc.)."
    ),
    SELECT_COUNTRY(
        "Select Country",
        "Selects only healthy proxies from the country you choose below."
    )
}

object AutomationProxyPreferences {
    private const val PREFS_NAME = "automation_proxy_prefs"
    private const val KEY_PREFIX = "free_proxy_mode_"

    fun getMode(context: Context, profileId: String?): FreeProxySelectionMode {
        if (profileId.isNullOrBlank()) return FreeProxySelectionMode.RANDOM
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("$KEY_PREFIX$profileId", null) ?: return FreeProxySelectionMode.RANDOM
        return FreeProxySelectionMode.entries.firstOrNull { it.name == raw } ?: FreeProxySelectionMode.RANDOM
    }

    fun setMode(context: Context, profileId: String, mode: FreeProxySelectionMode) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("$KEY_PREFIX$profileId", mode.name).apply()
    }

    fun getCountry(context: Context, profileId: String?): String {
        if (profileId.isNullOrBlank()) return "US"
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("${KEY_PREFIX}country_$profileId", null) ?: "US"
    }

    fun setCountry(context: Context, profileId: String, countryCode: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("${KEY_PREFIX}country_$profileId", countryCode.uppercase()).apply()
    }

    fun getRotateOnBlock(context: Context, profileId: String?): Boolean {
        if (profileId.isNullOrBlank()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean("${KEY_PREFIX}rotate_on_block_$profileId", false)
    }

    fun setRotateOnBlock(context: Context, profileId: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("${KEY_PREFIX}rotate_on_block_$profileId", enabled).apply()
    }

    fun getDeepClean(context: Context, profileId: String?): Boolean {
        if (profileId.isNullOrBlank()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean("${KEY_PREFIX}deep_clean_$profileId", false)
    }

    fun setDeepClean(context: Context, profileId: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean("${KEY_PREFIX}deep_clean_$profileId", enabled).apply()
    }
}

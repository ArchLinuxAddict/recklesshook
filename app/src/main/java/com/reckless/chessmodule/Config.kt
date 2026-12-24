package com.reckless.chessmodule

import android.content.Context
import android.content.SharedPreferences
import com.highcapable.yukihookapi.hook.factory.preferences
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.xposed.preference.YukiHookPreferences

object Config {
    const val PREFS_NAME = "reckless_config"

    const val KEY_ENGINE_ENABLED = "engine_enabled"
    const val KEY_MOVE_TIME_MS = "move_time_ms"
    const val KEY_DEPTH = "depth"
    const val KEY_MULTI_PV = "multi_pv"
    const val KEY_SHOW_ARROW = "show_arrow"
    const val KEY_SHOW_EVAL = "show_eval"
    const val KEY_THREADS = "threads"
    const val KEY_SHOW_DETAIL = "show_detail"
    const val KEY_SHOW_EVAL_BAR = "show_eval_bar"

    const val DEFAULT_MOVE_TIME_MS = 1000
    const val DEFAULT_DEPTH = 0
    const val DEFAULT_MULTI_PV = 2
    const val DEFAULT_THREADS = 1
    const val DEFAULT_SHOW_DETAIL = true
    const val DEFAULT_SHOW_EVAL_BAR = true
    const val MIN_MOVE_TIME_MS = 100
    const val MAX_MOVE_TIME_MS = 10_000
    const val MIN_DEPTH = 0
    const val MAX_DEPTH = 40
    const val MIN_MULTI_PV = 1
    const val MAX_MULTI_PV = 3
    const val MIN_THREADS = 1
    const val MAX_THREADS = 2

    enum class SyncState { SYNCED, UNAVAILABLE, FAILED }

    data class SaveResult(
        val settings: Settings,
        val sync: SyncState
    )

    data class Settings(
        val engineEnabled: Boolean = true,
        val moveTimeMs: Int = DEFAULT_MOVE_TIME_MS,
        val depth: Int = DEFAULT_DEPTH,
        val multiPv: Int = DEFAULT_MULTI_PV,
        val showArrow: Boolean = true,
        val showEval: Boolean = true,
        val threads: Int = DEFAULT_THREADS,
        val showDetail: Boolean = DEFAULT_SHOW_DETAIL,
        val showEvalBar: Boolean = DEFAULT_SHOW_EVAL_BAR
    )

    fun sanitize(settings: Settings): Settings = settings.copy(
        moveTimeMs = settings.moveTimeMs.coerceIn(MIN_MOVE_TIME_MS, MAX_MOVE_TIME_MS),
        depth = settings.depth.coerceIn(MIN_DEPTH, MAX_DEPTH),
        multiPv = settings.multiPv.coerceIn(MIN_MULTI_PV, MAX_MULTI_PV),
        threads = settings.threads.coerceIn(MIN_THREADS, MAX_THREADS)
    )

    private fun local(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(context: Context): Settings {
        val p = runCatching { local(context) }.getOrNull() ?: return Settings()
        return readShared(p)
    }

    fun write(context: Context, settings: Settings): SaveResult {
        val normalized = sanitize(settings)
        local(context).edit()
            .putBoolean(KEY_ENGINE_ENABLED, normalized.engineEnabled)
            .putInt(KEY_MOVE_TIME_MS, normalized.moveTimeMs)
            .putInt(KEY_DEPTH, normalized.depth)
            .putInt(KEY_MULTI_PV, normalized.multiPv)
            .putBoolean(KEY_SHOW_ARROW, normalized.showArrow)
            .putBoolean(KEY_SHOW_EVAL, normalized.showEval)
            .putInt(KEY_THREADS, normalized.threads)
            .putBoolean(KEY_SHOW_DETAIL, normalized.showDetail)
            .putBoolean(KEY_SHOW_EVAL_BAR, normalized.showEvalBar)
            .apply()
        val sync = pushToShared(context, normalized)
        return SaveResult(normalized, sync)
    }

    /**
     * Pushes the settings to the framework remote preferences store read by hooks via
     * `preferences(Config.PREFS_NAME)`. On YukiHook 1.5.2 this goes through
     * `LibXposedService.preferences(group)` -> `XposedService.getRemotePreferences(group)` and
     * `RemotePreferences.Editor.commit()` -> `IXposedService.updateRemotePreferences`. The local
     * SharedPreferences file written above is a separate store and is not visible to hosts.
     */
    fun pushToShared(context: Context, settings: Settings = read(context)): SyncState {
        val normalized = sanitize(settings)
        val prefs = runCatching { context.preferences(PREFS_NAME) }.getOrNull()
            ?: return SyncState.UNAVAILABLE
        val writable = runCatching { prefs.isAvailable && prefs.isWritable }.getOrDefault(false)
        if (!writable) return SyncState.UNAVAILABLE
        return runCatching {
            val editor = prefs.edit()
            editor.putBoolean(KEY_ENGINE_ENABLED, normalized.engineEnabled)
            editor.putInt(KEY_MOVE_TIME_MS, normalized.moveTimeMs)
            editor.putInt(KEY_DEPTH, normalized.depth)
            editor.putInt(KEY_MULTI_PV, normalized.multiPv)
            editor.putBoolean(KEY_SHOW_ARROW, normalized.showArrow)
            editor.putBoolean(KEY_SHOW_EVAL, normalized.showEval)
            editor.putInt(KEY_THREADS, normalized.threads)
            editor.putBoolean(KEY_SHOW_DETAIL, normalized.showDetail)
            editor.putBoolean(KEY_SHOW_EVAL_BAR, normalized.showEvalBar)
            if (editor.commit()) SyncState.SYNCED else SyncState.FAILED
        }.onFailure {
            YLog.warn("Config: failed to push settings to remote preferences: ${it.message}")
        }.getOrDefault(SyncState.FAILED)
    }

    private fun readShared(p: SharedPreferences): Settings = sanitize(
        Settings(
            engineEnabled = runCatching { p.getBoolean(KEY_ENGINE_ENABLED, true) }.getOrDefault(true),
            moveTimeMs = runCatching { p.getInt(KEY_MOVE_TIME_MS, DEFAULT_MOVE_TIME_MS) }
                .getOrDefault(DEFAULT_MOVE_TIME_MS),
            depth = runCatching { p.getInt(KEY_DEPTH, DEFAULT_DEPTH) }.getOrDefault(DEFAULT_DEPTH),
            multiPv = runCatching { p.getInt(KEY_MULTI_PV, DEFAULT_MULTI_PV) }
                .getOrDefault(DEFAULT_MULTI_PV),
            showArrow = runCatching { p.getBoolean(KEY_SHOW_ARROW, true) }.getOrDefault(true),
            showEval = runCatching { p.getBoolean(KEY_SHOW_EVAL, true) }.getOrDefault(true),
            threads = runCatching { p.getInt(KEY_THREADS, DEFAULT_THREADS) }
                .getOrDefault(DEFAULT_THREADS),
            showDetail = runCatching { p.getBoolean(KEY_SHOW_DETAIL, DEFAULT_SHOW_DETAIL) }
                .getOrDefault(DEFAULT_SHOW_DETAIL),
            showEvalBar = runCatching { p.getBoolean(KEY_SHOW_EVAL_BAR, DEFAULT_SHOW_EVAL_BAR) }
                .getOrDefault(DEFAULT_SHOW_EVAL_BAR)
        )
    )

    fun read(prefs: YukiHookPreferences): Settings = readOrNull(prefs) ?: Settings()

    /**
     * Like [read], but returns `null` when the framework preferences are unavailable or the read
     * fails, so hosts can keep their last known settings instead of reverting to defaults.
     */
    fun readOrNull(prefs: YukiHookPreferences): Settings? {
        if (!runCatching { prefs.isAvailable }.getOrDefault(false)) return null
        return runCatching {
            sanitize(
                Settings(
                    engineEnabled = prefs.getBoolean(KEY_ENGINE_ENABLED, true),
                    moveTimeMs = prefs.getInt(KEY_MOVE_TIME_MS, DEFAULT_MOVE_TIME_MS),
                    depth = prefs.getInt(KEY_DEPTH, DEFAULT_DEPTH),
                    multiPv = prefs.getInt(KEY_MULTI_PV, DEFAULT_MULTI_PV),
                    showArrow = prefs.getBoolean(KEY_SHOW_ARROW, true),
                    showEval = prefs.getBoolean(KEY_SHOW_EVAL, true),
                    threads = prefs.getInt(KEY_THREADS, DEFAULT_THREADS),
                    showDetail = prefs.getBoolean(KEY_SHOW_DETAIL, DEFAULT_SHOW_DETAIL),
                    showEvalBar = prefs.getBoolean(KEY_SHOW_EVAL_BAR, DEFAULT_SHOW_EVAL_BAR)
                )
            )
        }.getOrNull()
    }
}

package com.reckless.chessmodule.engine

import android.os.Build
import android.os.Handler
import android.os.Looper
import com.highcapable.yukihookapi.hook.log.YLog
import com.reckless.chessmodule.Config
import com.reckless.chessmodule.overlay.EngineScore
import com.reckless.chessmodule.overlay.OverlayAnalysis
import com.reckless.chessmodule.overlay.Side
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One engine state change for a FEN, always delivered on the main thread.
 *
 * @property fen canonical 6-field FEN this update belongs to, or `null` for a global clear.
 * @property analysis snapshot to render, or `null` when the overlay should be cleared.
 * @property active `true` while the engine is searching this FEN.
 * @property bestMove UCI best move from the final `bestmove` line, when complete.
 * @property final `true` for the last update of a search (completion or error).
 * @property error non-null for engine/binary failures.
 */
data class EngineUpdate(
    val fen: String?,
    val analysis: OverlayAnalysis?,
    val active: Boolean,
    val bestMove: String? = null,
    val final: Boolean = false,
    val error: String? = null
)

/**
 * Shared engine lifecycle and analysis coordinator for the LSPosed hooks.
 *
 * Feeds FEN positions into one lazily started [UciEngine] process, debounces rapid position
 * updates, maps UCI lines to immutable [OverlayAnalysis] snapshots, and delivers throttled
 * updates on the main thread.
 *
 * The search request sends both `movetimeMs` and `depth` (when `settings.depth > 0`) to the
 * engine. Reckless honors the first `go` limit keyword (`depth`) and ignores `movetime` when
 * both are present, so the depth value acts as a depth cap while [UciEngine]'s watchdog still
 * enforces the time cap by sending `stop` at `movetimeMs + 250 ms`. The result is a
 * depth-bounded search with a wall-clock upper bound.
 *
 * @param moduleSourceDir path to the module APK (`PackageParam.module.sourceDir`) or directly
 *   to the engine binary.
 * @param settingsProvider reads module preferences; called at most once per settings TTL.
 * @param listener receives [EngineUpdate]s on the main looper.
 */
class EngineCoordinator(
    private val moduleSourceDir: String?,
    private val settingsProvider: () -> Config.Settings,
    private val listener: (EngineUpdate) -> Unit
) {
    private val stateLock = Any()
    private val settingsLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "reckless-engine-coordinator").apply { isDaemon = true }
    }
    private val searchGeneration = AtomicLong(0L)
    private val workEpoch = AtomicLong(0L)
    private val missingBinaryLogged = AtomicBoolean(false)
    private val failureLogAtNanos = AtomicLong(0L)
    private val exitLogAtNanos = AtomicLong(0L)

    @Volatile
    private var binaryFile: File? = resolveBinaryFile(moduleSourceDir)

    @Volatile
    private var cachedSettings: Config.Settings = Config.Settings()
    private var cachedSettingsAtNanos: Long = 0L

    @Volatile
    private var shutdown = false
    private var pendingFen: String? = null
    private var pendingTask: ScheduledFuture<*>? = null
    private var engine: UciEngine? = null
    private var currentFen: String? = null
    private var searchActive = false
    private var haveResult = false
    private var lastSearchError: String? = null
    private var lastDisabledFen: String? = null
    private var engineEpoch: Long = 0L

    // Main-thread-only delivery throttle state.
    private var lastDeliverNanos: Long = DELIVER_SENTINEL
    private var pendingDelivery: EngineUpdate? = null
    private val throttleRunnable = Runnable { flushPendingDelivery() }

    init {
        logBinaryState(binaryFile)
    }

    private fun logBinaryState(binary: File?) {
        if (binary == null) {
            YLog.warn("EngineCoordinator: cannot resolve engine binary (moduleSourceDir=${moduleSourceDir ?: "null"})")
            return
        }
        val exists = runCatching { binary.isFile }.getOrDefault(false)
        val executableBefore = runCatching { binary.canExecute() }.getOrDefault(false)
        if (exists && !executableBefore) {
            runCatching { binary.setExecutable(true, false) }
        }
        val executableAfter = runCatching { binary.canExecute() }.getOrDefault(false)
        YLog.info(
            "EngineCoordinator: binary=${binary.absolutePath} exists=$exists " +
                "canExecute=$executableAfter"
        )
    }

    private fun currentBinary(): File? {
        val cached = binaryFile
        if (cached != null && runCatching { cached.isFile }.getOrDefault(false)) return cached
        val resolved = resolveBinaryFile(moduleSourceDir) ?: return cached
        if (resolved != cached) {
            binaryFile = resolved
            logBinaryState(resolved)
        }
        return resolved
    }

    /**
     * Submits a FEN for analysis. Rapid calls are debounced; blank, malformed, or incomplete
     * FENs are ignored. A FEN must contain at least `placement side castling ep`; missing
     * halfmove/fullmove counters are padded with `0 1`.
     */
    fun submit(fen: String) {
        val canonical = normalizeFenInput(fen) ?: return
        synchronized(stateLock) {
            if (shutdown) return
            pendingFen = canonical
            pendingTask?.cancel(false)
            pendingTask = runCatching {
                executor.schedule({ processPending() }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    /** Stops any active search, drops pending work, and emits a global empty update. */
    fun clear() {
        synchronized(stateLock) {
            if (shutdown) return
            pendingFen = null
            pendingTask?.cancel(false)
            pendingTask = null
            currentFen = null
            searchActive = false
            haveResult = false
            lastSearchError = null
            lastDisabledFen = null
            workEpoch.incrementAndGet()
            searchGeneration.incrementAndGet()
        }
        synchronized(settingsLock) { cachedSettingsAtNanos = 0L }
        stopEngineIfSearching()
        emitUpdate(
            EngineUpdate(
                fen = null,
                analysis = null,
                active = false,
                bestMove = null,
                final = true,
                error = null
            ),
            immediate = true
        )
    }

    /** Stops and quits the engine, cancels pending work and main-thread callbacks. */
    fun shutdown() {
        val eng: UciEngine?
        synchronized(stateLock) {
            if (shutdown) return
            shutdown = true
            pendingFen = null
            pendingTask?.cancel(false)
            pendingTask = null
            searchActive = false
            haveResult = false
            eng = engine
            engine = null
            engineEpoch = 0L
            workEpoch.incrementAndGet()
            searchGeneration.incrementAndGet()
        }
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { eng?.shutdown() }
            .onFailure { YLog.warn("EngineCoordinator: engine shutdown failed: ${it.message}") }
        executor.shutdownNow()
    }

    /** Last settings snapshot known to the coordinator; does not touch preferences. */
    fun cachedSettings(): Config.Settings = cachedSettings

    /**
     * Returns current settings, refreshing from the provider when the 2 s TTL has elapsed.
     * Intended for hook UI paths that need live setting changes even without a new engine
     * request (e.g. showArrow/showEval toggles, engineEnabled).
     */
    fun currentSettings(): Config.Settings = readSettings()

    private fun isStaleEpoch(epoch: Long): Boolean = synchronized(stateLock) {
        shutdown || workEpoch.get() != epoch
    }

    private fun processPending() {
        var epoch = 0L
        val fen = synchronized(stateLock) {
            val value = pendingFen
            pendingFen = null
            pendingTask = null
            epoch = workEpoch.get()
            if (shutdown) null else value
        } ?: return

        val settings = readSettings()
        if (isStaleEpoch(epoch)) return
        if (!settings.engineEnabled) {
            handleDisabled(fen)
            return
        }

        val binary = currentBinary()
        if (binary == null || !runCatching { binary.isFile }.getOrDefault(false)) {
            val message = "engine binary missing (moduleSourceDir=${moduleSourceDir ?: "null"}, " +
                "resolved=${binary?.absolutePath ?: "null"})"
            synchronized(stateLock) {
                if (shutdown) return
                searchGeneration.incrementAndGet()
                searchActive = false
                haveResult = false
                currentFen = fen
                lastSearchError = message
                lastDisabledFen = null
            }
            stopEngineIfSearching()
            if (missingBinaryLogged.compareAndSet(false, true)) {
                YLog.error("EngineCoordinator: $message")
            }
            emitUpdate(
                EngineUpdate(
                    fen = fen,
                    analysis = null,
                    active = false,
                    bestMove = null,
                    final = true,
                    error = message
                ),
                immediate = true
            )
            return
        }

        val skip = synchronized(stateLock) {
            if (shutdown || workEpoch.get() != epoch) return
            val sameFen = fen == currentFen
            sameFen && (searchActive || (haveResult && lastSearchError == null))
        }
        if (skip) return

        analyzeFen(fen, settings, binary, epoch)
    }

    private fun handleDisabled(fen: String) {
        val alreadyCleared = synchronized(stateLock) {
            if (shutdown) return
            val sameState = lastDisabledFen == fen &&
                currentFen == fen &&
                !searchActive &&
                !haveResult &&
                lastSearchError == null
            searchGeneration.incrementAndGet()
            searchActive = false
            haveResult = false
            currentFen = fen
            lastSearchError = null
            lastDisabledFen = fen
            sameState
        }
        stopEngineIfSearching()
        if (!alreadyCleared) {
            emitUpdate(
                EngineUpdate(
                    fen = fen,
                    analysis = null,
                    active = false,
                    bestMove = null,
                    final = true,
                    error = null
                ),
                immediate = true
            )
        }
    }

    private fun analyzeFen(fen: String, settings: Config.Settings, binary: File, epoch: Long) {
        val generation = synchronized(stateLock) {
            if (shutdown || workEpoch.get() != epoch) return
            currentFen = fen
            searchActive = true
            haveResult = false
            lastSearchError = null
            lastDisabledFen = null
            searchGeneration.incrementAndGet()
        }
        try {
            val eng = ensureEngineReady(binary, settings) ?: return
            if (searchGeneration.get() != generation || shutdown || workEpoch.get() != epoch) return

            eng.setPosition(fen)
            if (searchGeneration.get() != generation || shutdown || workEpoch.get() != epoch) return

            val multiPv = settings.multiPv.coerceIn(Config.MIN_MULTI_PV, Config.MAX_MULTI_PV)
            val request = AnalysisRequest(
                movetimeMs = settings.moveTimeMs
                    .coerceIn(Config.MIN_MOVE_TIME_MS, Config.MAX_MOVE_TIME_MS)
                    .toLong(),
                multiPV = multiPv,
                depth = settings.depth
                    .takeIf { it > 0 }
                    ?.coerceAtMost(Config.MAX_DEPTH)
            )
            val started = eng.analyze(request, SearchListener(generation, fen))
            if (!started) throw UciEngineException("analyze returned false")
            if (searchGeneration.get() != generation || shutdown || workEpoch.get() != epoch) {
                runCatching { eng.stop() }
            }
        } catch (t: Throwable) {
            if (searchGeneration.get() != generation || shutdown || workEpoch.get() != epoch) return
            val message = t.message ?: t.javaClass.simpleName
            if (shouldLogThrottled(failureLogAtNanos)) {
                YLog.error("EngineCoordinator: analysis failed: $message", t)
            }
            synchronized(stateLock) {
                if (searchGeneration.get() == generation) {
                    searchActive = false
                    haveResult = false
                    lastSearchError = message
                }
            }
            emitUpdate(
                EngineUpdate(
                    fen = fen,
                    analysis = null,
                    active = false,
                    bestMove = null,
                    final = true,
                    error = message
                ),
                immediate = true
            )
        }
    }

    private fun ensureEngineReady(binary: File, settings: Config.Settings): UciEngine? {
        val eng = synchronized(stateLock) {
            if (shutdown) return null
            engine ?: UciEngine(binary.absolutePath, "Reckless").also { created ->
                created.onProcessExit = { code, epoch ->
                    if (shouldLogThrottled(exitLogAtNanos)) {
                        YLog.warn("EngineCoordinator: engine process exited (code=$code); will restart on next submit")
                    }
                    synchronized(stateLock) {
                        if (engine === created && engineEpoch == epoch && !searchActive) {
                            searchActive = false
                            haveResult = false
                        }
                    }
                }
                engine = created
            }
        }
        if (!eng.isReady) {
            synchronized(stateLock) {
                if (shutdown) return null
                engineEpoch = 0L
            }
            eng.start(HANDSHAKE_TIMEOUT_MS)
            if (shutdown) {
                runCatching { eng.shutdown() }
                return null
            }
            val epoch = eng.connectionEpoch
            val aborted = synchronized(stateLock) {
                if (shutdown || engine !== eng) {
                    true
                } else {
                    engineEpoch = epoch
                    false
                }
            }
            if (aborted) {
                runCatching { eng.shutdown() }
                return null
            }
            val name = runCatching { eng.engineUciName }.getOrNull()
            YLog.info("EngineCoordinator: engine started (${name ?: "unknown"})")
            applyStartOptions(eng, settings)
        }
        return eng
    }

    private fun shouldLogThrottled(lastAtNanos: AtomicLong): Boolean {
        val now = System.nanoTime()
        val last = lastAtNanos.get()
        if (last != 0L && now - last < FAILURE_LOG_INTERVAL_NANOS) return false
        return lastAtNanos.compareAndSet(last, now)
    }

    /**
     * Applies the UCI options used for hosted analysis: fixed 16 MB hash and 100 ms move
     * overhead, MultiPV from settings (1..3), and Threads from `settings.threads` clamped to
     * 1..2 (Reckless supports SMP threads).
     */
    private fun applyStartOptions(eng: UciEngine, settings: Config.Settings) {
        val multiPv = settings.multiPv.coerceIn(Config.MIN_MULTI_PV, Config.MAX_MULTI_PV)
        val threads = settings.threads.coerceIn(Config.MIN_THREADS, Config.MAX_THREADS)
        val options = listOf(
            "Hash" to "16",
            "Threads" to threads.toString(),
            "MoveOverhead" to "100",
            "MultiPV" to multiPv.toString()
        )
        for ((name, value) in options) {
            runCatching { eng.setOption(name, value) }
                .onFailure { YLog.warn("EngineCoordinator: setOption $name=$value failed: ${it.message}") }
        }
    }

    private fun stopEngineIfSearching() {
        val eng = synchronized(stateLock) { engine }
        if (eng != null) {
            runCatching { if (eng.isSearching) eng.stop() }
                .onFailure { YLog.warn("EngineCoordinator: stop failed: ${it.message}") }
        }
    }

    private fun readSettings(): Config.Settings {
        val now = System.nanoTime()
        synchronized(settingsLock) {
            if (cachedSettingsAtNanos != 0L && now - cachedSettingsAtNanos < SETTINGS_TTL_NANOS) {
                return cachedSettings
            }
        }
        val previous = synchronized(settingsLock) { cachedSettings }
        val fresh = Config.sanitize(
            runCatching { settingsProvider() }
                .getOrElse { error ->
                    YLog.warn("EngineCoordinator: settings read failed: ${error.message}")
                    previous
                }
        )
        if (fresh != previous) {
            YLog.info(
                "EngineCoordinator: settings updated (engine=${fresh.engineEnabled}, " +
                    "time=${fresh.moveTimeMs}ms, depth=${fresh.depth}, multiPv=${fresh.multiPv}, " +
                    "threads=${fresh.threads}, arrow=${fresh.showArrow}, eval=${fresh.showEval}, " +
                    "evalBar=${fresh.showEvalBar}, detail=${fresh.showDetail})"
            )
        }
        synchronized(settingsLock) {
            cachedSettings = fresh
            cachedSettingsAtNanos = System.nanoTime()
        }
        return fresh
    }

    private fun mapAnalysis(fen: String, lines: List<PvLine>, thinking: Boolean): OverlayAnalysis? {
        if (lines.isEmpty()) return null
        val ordered = lines.sortedBy { it.multipv }
        val primary = ordered.firstOrNull { it.multipv == 1 } ?: ordered.first()
        val arrows = ordered.asSequence().mapNotNull { it.firstMove }.take(3).toList()
        val score: EngineScore? = when {
            primary.scoreCp != null -> EngineScore.Centipawns(primary.scoreCp)
            primary.mateIn != null -> EngineScore.Mate(primary.mateIn)
            else -> null
        }
        val side = if (fenSideToMove(fen) == 'b') Side.BLACK else Side.WHITE
        return OverlayAnalysis(
            arrows = arrows,
            score = score,
            sideToMove = side,
            depth = primary.depth.takeIf { it > 0 },
            nps = primary.nps.takeIf { it > 0L },
            thinking = thinking,
            engineOff = false
        )
    }

    private inner class SearchListener(
        private val generation: Long,
        private val fen: String
    ) : AnalysisListener {
        private var latestAnalysis: OverlayAnalysis? = null

        override fun onUpdate(update: AnalysisUpdate) {
            if (searchGeneration.get() != generation || shutdown) return
            val analysis = mapAnalysis(fen, update.lines, thinking = true) ?: return
            latestAnalysis = analysis
            emitUpdate(
                EngineUpdate(
                    fen = fen,
                    analysis = analysis,
                    active = true,
                    bestMove = null,
                    final = false,
                    error = null
                ),
                immediate = false
            )
        }

        override fun onComplete(result: SearchResult) {
            if (searchGeneration.get() != generation || shutdown) return
            val error = result.error
            synchronized(stateLock) {
                if (searchGeneration.get() != generation) return
                searchActive = false
                if (error == null) {
                    haveResult = true
                    lastSearchError = null
                } else {
                    haveResult = false
                    lastSearchError = error
                }
            }
            val analysis = mapAnalysis(fen, result.lines, thinking = false)
                ?: latestAnalysis?.copy(thinking = false)
            emitUpdate(
                EngineUpdate(
                    fen = fen,
                    analysis = analysis,
                    active = false,
                    bestMove = result.bestMove,
                    final = true,
                    error = error
                ),
                immediate = true
            )
        }
    }

    private fun emitUpdate(update: EngineUpdate, immediate: Boolean) {
        if (shutdown) return
        mainHandler.post { deliverOnMain(update, immediate) }
    }

    private fun deliverOnMain(update: EngineUpdate, immediate: Boolean) {
        if (shutdown) return
        if (immediate || update.final) {
            pendingDelivery = null
            mainHandler.removeCallbacks(throttleRunnable)
            lastDeliverNanos = System.nanoTime()
            invokeListener(update)
            return
        }
        val now = System.nanoTime()
        if (lastDeliverNanos == DELIVER_SENTINEL || now - lastDeliverNanos >= THROTTLE_NANOS) {
            pendingDelivery = null
            mainHandler.removeCallbacks(throttleRunnable)
            lastDeliverNanos = now
            invokeListener(update)
        } else {
            pendingDelivery = update
            mainHandler.removeCallbacks(throttleRunnable)
            val remainingNanos = THROTTLE_NANOS - (now - lastDeliverNanos)
            val remainingMs = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
            mainHandler.postDelayed(throttleRunnable, remainingMs)
        }
    }

    private fun flushPendingDelivery() {
        if (shutdown) {
            pendingDelivery = null
            return
        }
        val update = pendingDelivery ?: return
        pendingDelivery = null
        lastDeliverNanos = System.nanoTime()
        invokeListener(update)
    }

    private fun invokeListener(update: EngineUpdate) {
        runCatching { listener(update) }
            .onFailure { YLog.error("EngineCoordinator: listener failed: ${it.message}", it) }
    }

    companion object {
        private const val DEBOUNCE_MS = 65L
        private const val THROTTLE_MS = 80L
        private val THROTTLE_NANOS = TimeUnit.MILLISECONDS.toNanos(THROTTLE_MS)
        private const val SETTINGS_TTL_MS = 2_000L
        private val SETTINGS_TTL_NANOS = TimeUnit.MILLISECONDS.toNanos(SETTINGS_TTL_MS)
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val DELIVER_SENTINEL = Long.MIN_VALUE
        private val FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30L)
        private val CASTLING_PATTERN = Regex("^(-|[A-Ha-hKQkq]{1,4})$")
        private val EN_PASSANT_PATTERN = Regex("^(-|[a-h][36])$")
        private val WHITESPACE = Regex("\\s+")

        /**
         * Normalizes and validates a FEN for engine use. Requires at least
         * `placement side castling ep`; missing halfmove/fullmove counters become `0 1`.
         * Returns `null` for blank or invalid input.
         */
        fun normalizeFenInput(fen: String): String? {
            val trimmed = fen.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(WHITESPACE).filter { it.isNotEmpty() }
            if (parts.size < 2) return null
            val castling = parts.getOrNull(2) ?: "-"
            val ep = parts.getOrNull(3) ?: "-"
            if (!CASTLING_PATTERN.matches(castling)) return null
            if (!EN_PASSANT_PATTERN.matches(ep)) return null
            val half = parts.getOrNull(4)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
            val full = parts.getOrNull(5)?.toIntOrNull()?.takeIf { it >= 1 } ?: 1
            val candidate = "${parts[0]} ${parts[1]} $castling $ep $half $full"
            return runCatching { normalizeFen(candidate) }.getOrNull()
        }

        private fun resolveBinaryFile(moduleSourceDir: String?): File? {
            val raw = moduleSourceDir?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                val source = File(raw)
                if (source.isFile && !source.name.endsWith(".apk", ignoreCase = true)) {
                    return source
                }
                val baseDir = when {
                    source.isDirectory -> source
                    else -> source.parentFile
                }
                if (baseDir != null) {
                    val abiDir = when (runCatching { Build.SUPPORTED_ABIS }.getOrNull()?.firstOrNull()) {
                        "arm64-v8a" -> "arm64"
                        "armeabi-v7a", "armeabi" -> "arm"
                        "x86_64" -> "x86_64"
                        "x86" -> "x86"
                        else -> "arm64"
                    }
                    val direct = File(File(baseDir, "lib"), abiDir).resolve("libreckless.so")
                    if (isFile(direct)) return direct

                    val libRoot = File(baseDir, "lib")
                    val scanned = runCatching {
                        libRoot.listFiles()
                            ?.asSequence()
                            ?.filter { it.isDirectory }
                            ?.map { File(it, "libreckless.so") }
                            ?.firstOrNull { isFile(it) }
                    }.getOrNull()
                    if (scanned != null) return scanned

                    val sameDir = File(baseDir, "libreckless.so")
                    if (isFile(sameDir)) return sameDir

                    val host = hostBinaryFile()
                    if (host != null) return host
                    return direct
                }
            }
            return hostBinaryFile()
        }

        private fun isFile(file: File): Boolean =
            runCatching { file.isFile }.getOrDefault(false)

        /**
         * Under LSPatch the module runs from an APK extracted to the host app's cache, so it has
         * no native library directory of its own. The patched host app carries libreckless.so in
         * its lib/<abi>/ and Android extracts it to the process's nativeLibraryDir at install.
         */
        private fun hostBinaryFile(): File? {
            val nativeDir = runCatching {
                val activityThread = Class.forName("android.app.ActivityThread")
                val app = activityThread.getMethod("currentApplication").invoke(null)
                    as? android.content.Context
                app?.applicationInfo?.nativeLibraryDir
            }.getOrNull()
            if (nativeDir.isNullOrEmpty()) return null
            val candidate = File(nativeDir, "libreckless.so")
            return if (isFile(candidate)) candidate else null
        }
    }
}

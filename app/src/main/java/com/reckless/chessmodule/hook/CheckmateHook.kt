package com.reckless.chessmodule.hook

import android.graphics.Canvas
import android.view.View
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.log.YLog
import com.reckless.chessmodule.Config
import com.reckless.chessmodule.engine.EngineCoordinator
import com.reckless.chessmodule.engine.EngineUpdate
import com.reckless.chessmodule.overlay.BoardCanvasRenderer
import com.reckless.chessmodule.overlay.BoardRect
import com.reckless.chessmodule.overlay.OverlayAnalysis
import java.lang.reflect.Method
import java.util.WeakHashMap

object CheckmateHook : YukiBaseHooker() {

    private const val CHESS_BOARD_VIEW_CLASS =
        "com.splendapps.checkmate.widget.chessboard.ChessBoardView"
    private const val MAX_CACHED_FENS = 16
    private const val SETTINGS_REFRESH_NANOS = 2_000_000_000L
    private val WHITESPACE = Regex("\\s+")

    private val boards = WeakHashMap<View, BoardState>()
    private val latestUpdatesByFen = LinkedHashMap<String, EngineUpdate>()
    private val loggedKeys = HashSet<String>()

    @Volatile
    private var coordinator: EngineCoordinator? = null

    @Volatile
    private var cachedSettings: Config.Settings = Config.Settings()

    private var flipMethod: Method? = null
    private var demoModeMethod: Method? = null
    private var installed = false
    private var cachedSettingsAtNanos: Long = 0L

    private fun refreshSettings(): Config.Settings {
        val now = System.nanoTime()
        if (cachedSettingsAtNanos != 0L && now - cachedSettingsAtNanos < SETTINGS_REFRESH_NANOS) {
            return cachedSettings
        }
        val current = coordinator?.currentSettings() ?: return cachedSettings
        cachedSettings = current
        cachedSettingsAtNanos = now
        return current
    }

    private class BoardState {
        var fen: String? = null
        var rawFen: String? = null
        var fenHasSide: Boolean = false
        var whiteTurn: Boolean = true
        var analysis: OverlayAnalysis? = null
        var error: String? = null
        var renderer: BoardCanvasRenderer? = null
        var appliedSettings: Config.Settings? = null
        var boardRect: BoardRect? = null
    }

    override fun onHook() {
        if (installed) {
            YLog.info("CheckmateHook: hooks already installed in this process")
            return
        }
        installed = true

        val prefs = runCatching { preferences(Config.PREFS_NAME) }.getOrNull()
        cachedSettings = prefs?.let { Config.readOrNull(it) } ?: Config.Settings()
        cachedSettingsAtNanos = System.nanoTime()

        val coord = EngineCoordinator(
            moduleSourceDir = module.sourceDir,
            settingsProvider = {
                prefs?.let { Config.readOrNull(it) }
                    ?: throw IllegalStateException("preferences unavailable")
            },
            listener = { update -> onEngineUpdate(update) }
        )
        coordinator = coord

        YLog.info(
            "CheckmateHook: installing hooks (enabled=${cachedSettings.engineEnabled}, " +
                "time=${cachedSettings.moveTimeMs}ms, depth=${cachedSettings.depth}, " +
                "multiPv=${cachedSettings.multiPv}, threads=${cachedSettings.threads}, " +
                "arrow=${cachedSettings.showArrow}, eval=${cachedSettings.showEval}, " +
                "evalBar=${cachedSettings.showEvalBar}, detail=${cachedSettings.showDetail})"
        )

        val loader = hostClassLoader
        if (loader == null) {
            YLog.error("CheckmateHook: hostClassLoader is null; cannot load $CHESS_BOARD_VIEW_CLASS")
            return
        }
        val clazz = runCatching { loader.loadClass(CHESS_BOARD_VIEW_CLASS) }
            .getOrElse { error ->
                YLog.error("CheckmateHook: failed to load $CHESS_BOARD_VIEW_CLASS: ${error.message}", error)
                return
            }
        YLog.info("CheckmateHook: loaded ${clazz.name}")

        flipMethod = runCatching {
            clazz.getDeclaredMethod("getFlip").apply { isAccessible = true }
        }.getOrNull()
        if (flipMethod == null) {
            YLog.warn("CheckmateHook: getFlip() not found; assuming board is not flipped")
        }
        demoModeMethod = runCatching { clazz.getMethod("getDemoMode") }.getOrNull()

        installSetFenHook(clazz)
        installSetWhiteTurnHook(clazz)
        installSetUserTypeHook(clazz)
        installSetDemoModeHook(clazz)
        installSetDemoFlipHook(clazz)
        installDispatchDrawHook(clazz)
        installRepairipStubHook(loader)
    }

    private fun installRepairipStubHook(loader: ClassLoader) {
        val stubClass = runCatching { loader.loadClass("com.aantik.vmrunnerlogger.Object") }.getOrNull() ?: return
        val method = findMethod(stubClass, "invoke", String::class.java, Array<Any>::class.java) ?: return
        runCatching {
            method.hook {
                intercept {
                    when (firstArg().string()) {
                        // RePairip leaves VMRunner.invoke call sites it cannot devirtualize as a
                        // stub returning null; AsyncTask onPostExecute unboxes these results.
                        "tBN09SpIH9p992EQ" -> Integer.valueOf(0)
                        "2LDeW4hqnPFb69aj" -> java.lang.Boolean.FALSE
                        "cAl939UMBSYIb2hv" -> java.util.Collections.emptyList<Any>()
                        "ksK4S5JQ3hnDPORx" -> emptyArray<String>()
                        else -> null
                    }
                }
            }
            YLog.info("CheckmateHook: hooked RePairip Object.invoke stub")
        }.onFailure { logHookFailure("RePairip Object.invoke", it) }
    }

    private fun installSetFenHook(clazz: Class<*>) {
        val method = findMethod(clazz, "setFen", String::class.java)
        if (method == null) {
            YLog.warn("CheckmateHook: setFen(String) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        onSetFen(instance<View>(), firstArg().string())
                    }.onFailure { logCallbackFailure("setFen", it) }
                }
            }
            YLog.info("CheckmateHook: hooked setFen(String)")
        }.onFailure { logHookFailure("setFen", it) }
    }

    private fun installSetWhiteTurnHook(clazz: Class<*>) {
        val method = findMethod(clazz, "setWhiteTurn", Boolean::class.javaPrimitiveType ?: Boolean::class.java)
        if (method == null) {
            YLog.warn("CheckmateHook: setWhiteTurn(boolean) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        onSetWhiteTurn(instance<View>(), firstArg().boolean())
                    }.onFailure { logCallbackFailure("setWhiteTurn", it) }
                }
            }
            YLog.info("CheckmateHook: hooked setWhiteTurn(boolean)")
        }.onFailure { logHookFailure("setWhiteTurn", it) }
    }

    private fun installSetUserTypeHook(clazz: Class<*>) {
        val method = runCatching {
            clazz.declaredMethods.firstOrNull { it.name == "setUserType" && it.parameterCount == 1 }
                ?.apply { isAccessible = true }
        }.getOrNull()
        if (method == null) {
            YLog.warn("CheckmateHook: setUserType(...) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        instance<View>().postInvalidate()
                    }.onFailure { logCallbackFailure("setUserType", it) }
                }
            }
            YLog.info("CheckmateHook: hooked setUserType(${method.parameterTypes.firstOrNull()?.name})")
        }.onFailure { logHookFailure("setUserType", it) }
    }

    private fun installSetDemoModeHook(clazz: Class<*>) {
        val method = findMethod(clazz, "setDemoMode", Boolean::class.javaPrimitiveType ?: Boolean::class.java)
        if (method == null) {
            YLog.warn("CheckmateHook: setDemoMode(boolean) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        val board = instance<View>()
                        if (firstArg().boolean()) {
                            clearBoardState(board)
                        } else {
                            board.postInvalidate()
                        }
                    }.onFailure { logCallbackFailure("setDemoMode", it) }
                }
            }
            YLog.info("CheckmateHook: hooked setDemoMode(boolean)")
        }.onFailure { logHookFailure("setDemoMode", it) }
    }

    private fun installSetDemoFlipHook(clazz: Class<*>) {
        val method = findMethod(clazz, "setDemoFlip", Boolean::class.javaPrimitiveType ?: Boolean::class.java)
        if (method == null) {
            YLog.warn("CheckmateHook: setDemoFlip(boolean) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        instance<View>().postInvalidate()
                    }.onFailure { logCallbackFailure("setDemoFlip", it) }
                }
            }
            YLog.info("CheckmateHook: hooked setDemoFlip(boolean)")
        }.onFailure { logHookFailure("setDemoFlip", it) }
    }

    private fun installDispatchDrawHook(clazz: Class<*>) {
        val method = findMethod(clazz, "dispatchDraw", Canvas::class.java)
        if (method == null) {
            YLog.warn("CheckmateHook: dispatchDraw(Canvas) not found")
            return
        }
        runCatching {
            method.hook {
                after {
                    runCatching {
                        drawOverlay(instance<View>(), firstArg().get<Canvas>())
                    }.onFailure { logCallbackFailure("dispatchDraw", it) }
                }
            }
            YLog.info("CheckmateHook: hooked dispatchDraw(Canvas)")
        }.onFailure { logHookFailure("dispatchDraw", it) }
    }

    private fun isDemoBoard(board: View): Boolean {
        val method = demoModeMethod ?: return false
        return runCatching { method.invoke(board) as? Boolean ?: false }.getOrDefault(false)
    }

    private fun clearBoardState(board: View) {
        synchronized(boards) {
            val state = boards[board] ?: return
            state.fen = null
            state.rawFen = null
            state.fenHasSide = false
            state.analysis = null
            state.error = null
        }
        board.postInvalidate()
    }

    private fun onSetFen(board: View, rawFen: String?) {
        if (isDemoBoard(board)) {
            clearBoardState(board)
            return
        }
        if (rawFen.isNullOrBlank()) return
        val state = stateFor(board)
        val hadSide = fenSide(rawFen) != null
        val canonical = buildCanonicalFen(rawFen, state.whiteTurn, forceSide = false)
        if (canonical == null) {
            logOnce("invalid-fen", "CheckmateHook: ignoring invalid FEN '$rawFen'")
            return
        }
        val settings = refreshSettings()

        var changed = false
        synchronized(boards) {
            val previous = state.fen
            state.rawFen = rawFen
            state.fenHasSide = hadSide
            state.fen = canonical
            if (previous != canonical) {
                changed = true
                val cached = latestUpdatesByFen[canonical]
                if (cached != null) {
                    applyUpdateLocked(state, cached)
                } else {
                    state.error = null
                    state.analysis = if (settings.engineEnabled) {
                        OverlayAnalysis(thinking = true)
                    } else {
                        null
                    }
                }
            }
        }

        if (changed) {
            logFirstFen(canonical)
            coordinator?.submit(canonical)
        }
        board.postInvalidate()
    }

    private fun onSetWhiteTurn(board: View, whiteTurn: Boolean) {
        if (isDemoBoard(board)) {
            clearBoardState(board)
            return
        }
        val state = stateFor(board)
        val settings = refreshSettings()
        var submitFen: String? = null
        synchronized(boards) {
            state.whiteTurn = whiteTurn
            val raw = state.rawFen ?: return@synchronized
            if (state.fenHasSide) return@synchronized
            val rebuilt = buildCanonicalFen(raw, whiteTurn, forceSide = true) ?: return@synchronized
            if (rebuilt != state.fen) {
                state.fen = rebuilt
                val cached = latestUpdatesByFen[rebuilt]
                if (cached != null) {
                    applyUpdateLocked(state, cached)
                } else {
                    state.error = null
                    state.analysis = if (settings.engineEnabled) {
                        OverlayAnalysis(thinking = true)
                    } else {
                        null
                    }
                }
                submitFen = rebuilt
            }
        }
        submitFen?.let {
            logFirstFen(it)
            coordinator?.submit(it)
        }
        board.postInvalidate()
    }

    private fun onEngineUpdate(update: EngineUpdate) {
        coordinator?.let {
            cachedSettings = it.currentSettings()
            cachedSettingsAtNanos = System.nanoTime()
        }
        synchronized(boards) {
            if (update.fen == null) {
                latestUpdatesByFen.clear()
            } else if (update.final) {
                rememberUpdateLocked(update)
            }
            for ((board, state) in boards) {
                if (update.fen == null) {
                    state.analysis = null
                    state.error = null
                    board.postInvalidate()
                } else if (state.fen == update.fen) {
                    applyUpdateLocked(state, update)
                    board.postInvalidate()
                }
            }
        }
    }

    private fun applyUpdateLocked(state: BoardState, update: EngineUpdate) {
        state.error = update.error
        state.analysis = if (update.error != null) null else update.analysis
    }

    private fun rememberUpdateLocked(update: EngineUpdate) {
        val fen = update.fen ?: return
        val clean = if (update.error != null) update.copy(analysis = null) else update
        latestUpdatesByFen.remove(fen)
        latestUpdatesByFen[fen] = clean
        while (latestUpdatesByFen.size > MAX_CACHED_FENS) {
            val oldest = latestUpdatesByFen.keys.firstOrNull() ?: break
            latestUpdatesByFen.remove(oldest)
        }
    }

    private fun drawOverlay(board: View, canvas: Canvas?) {
        if (canvas == null) return
        if (isDemoBoard(board)) return
        val width = board.width
        val height = board.height
        if (width <= 0 || height <= 0) return

        val settings = refreshSettings()
        if (!settings.engineEnabled) return

        val state = synchronized(boards) { boards[board] } ?: return
        if (state.fen == null) return
        val analysis = state.analysis
        val toDraw = when {
            state.error != null -> OverlayAnalysis(engineOff = true)
            analysis != null -> analysis
            else -> return
        }

        val renderer = state.renderer ?: createRenderer(board).also { state.renderer = it }
        applyRendererSettings(renderer, state, settings)
        val rect = state.boardRect
            ?.takeIf { it.right == width.toFloat() && it.bottom == height.toFloat() }
            ?: BoardRect(0f, 0f, width.toFloat(), height.toFloat()).also { state.boardRect = it }
        renderer.draw(
            canvas,
            width,
            height,
            rect,
            isFlipped(board),
            toDraw
        )
    }

    private fun createRenderer(board: View): BoardCanvasRenderer {
        val metrics = board.resources.displayMetrics
        val density = metrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val scaledDensity = metrics.scaledDensity.takeIf { it.isFinite() && it > 0f } ?: density
        return BoardCanvasRenderer(density, scaledDensity)
    }

    private fun applyRendererSettings(
        renderer: BoardCanvasRenderer,
        state: BoardState,
        settings: Config.Settings
    ) {
        if (state.appliedSettings == settings) return
        renderer.setShowArrow(settings.showArrow)
        renderer.setShowEval(settings.showEval)
        renderer.setSecondaryArrows(settings.multiPv > 1)
        renderer.setShowBadgeDetail(settings.showDetail)
        renderer.setShowEvalBar(settings.showEvalBar)
        state.appliedSettings = settings
    }

    private fun isFlipped(board: View): Boolean {
        val method = flipMethod ?: return false
        return runCatching { method.invoke(board) as? Boolean ?: false }
            .getOrElse {
                logCallbackFailure("getFlip", it)
                false
            }
    }

    private fun stateFor(board: View): BoardState = synchronized(boards) {
        boards.getOrPut(board) { BoardState() }
    }

    private fun buildCanonicalFen(raw: String, whiteTurn: Boolean, forceSide: Boolean): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(WHITESPACE).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val placement = parts[0]
        val existingSide = fenSide(raw)
        val side = if (forceSide || existingSide == null) {
            if (whiteTurn) "w" else "b"
        } else {
            existingSide
        }
        val castling = parts.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "-"
        val ep = parts.getOrNull(3)?.takeIf { it.isNotEmpty() } ?: "-"
        val half = parts.getOrNull(4)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
        val full = parts.getOrNull(5)?.toIntOrNull()?.takeIf { it >= 1 } ?: 1
        return EngineCoordinator.normalizeFenInput("$placement $side $castling $ep $half $full")
    }

    private fun fenSide(raw: String): String? {
        val parts = raw.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return when (parts[1].lowercase()) {
            "w" -> "w"
            "b" -> "b"
            else -> null
        }
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        return runCatching {
            clazz.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
        }.getOrNull()
    }

    private fun logFirstFen(fen: String) {
        logOnce("first-fen", "CheckmateHook: first FEN seen: $fen")
    }

    private fun logOnce(key: String, message: String) {
        val shouldLog = synchronized(loggedKeys) { loggedKeys.add(key) }
        if (shouldLog) YLog.info(message)
    }

    private fun logHookFailure(label: String, error: Throwable) {
        val shouldLog = synchronized(loggedKeys) { loggedKeys.add("hook-fail-$label") }
        if (shouldLog) {
            YLog.error("CheckmateHook: failed to hook $label: ${error.message}", error)
        }
    }

    private fun logCallbackFailure(label: String, error: Throwable) {
        val shouldLog = synchronized(loggedKeys) { loggedKeys.add("callback-fail-$label") }
        if (shouldLog) {
            YLog.warn("CheckmateHook: $label failed: ${error.message}", error)
        }
    }
}

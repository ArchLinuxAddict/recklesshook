package com.reckless.chessmodule.hook

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.hook.param.HookParam
import com.highcapable.yukihookapi.hook.xposed.preference.YukiHookPreferences
import com.reckless.chessmodule.Config
import com.reckless.chessmodule.engine.EngineCoordinator
import com.reckless.chessmodule.engine.EngineUpdate
import com.reckless.chessmodule.overlay.BoardOverlayView
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

object ChessHook : YukiBaseHooker() {

    private const val LEGACY_BOARD = "com.chess.chessboard.view.ChessBoardView"
    private const val V2_BOARD = "com.chess.chessboard.v2.ChessBoardView"
    private const val LEGACY_POSITION_ARG = "com.chess.chessboard.vm.movesinput.y"
    private const val VARIANT_POSITION = "com.chess.chessboard.variants.e"
    private const val SETTINGS_TTL_NANOS = 2_000_000_000L

    private enum class BoardKind { LEGACY, V2 }

    private class BoardUiState {
        var fen: String? = null
        var flipped: Boolean = false
        var positionClass: String? = null
        var overlayRef: WeakReference<BoardOverlayView>? = null
        val overlay: BoardOverlayView? get() = overlayRef?.get()
        var lastSubmitKey: String? = null
    }

    private val states = WeakHashMap<View, BoardUiState>()

    @Volatile
    private var coordinator: EngineCoordinator? = null

    @Volatile
    private var cachedPrefs: YukiHookPreferences? = null

    @Volatile
    private var installed = false

    @Volatile
    private var settingsCache: Config.Settings = Config.Settings()
    @Volatile
    private var settingsCacheAtNanos: Long = 0L

    private val firstFenLoggedKinds = mutableSetOf<BoardKind>()
    private var engineErrorLogged = false
    private var attachFailureLogged = false

    override fun onHook() {
        if (installed) {
            YLog.info("ChessHook: hooks already installed in this process")
            return
        }
        installed = true

        cachedPrefs = runCatching { preferences(Config.PREFS_NAME) }.getOrNull()

        coordinator = runCatching {
            EngineCoordinator(
                moduleSourceDir = runCatching { module.sourceDir }.getOrNull(),
                settingsProvider = { loadSettings() },
                listener = ::onEngineUpdate
            )
        }.onFailure {
            YLog.error("ChessHook: EngineCoordinator init failed: $it")
        }.getOrNull()

        val loader = hostClassLoader
        if (loader == null) {
            YLog.error("ChessHook: hostClassLoader is null; cannot install hooks")
            return
        }

        installLegacyHooks(loader)
        installV2Hooks(loader)

        YLog.info("ChessHook: init complete (coordinator=${coordinator != null})")
    }

    private fun installLegacyHooks(loader: ClassLoader) {
        installAfterHook(loader, LEGACY_BOARD, "setPosition", LEGACY_POSITION_ARG) { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            val y = param.args.getOrNull(0)
            runOnMain(board) {
                val position = readLegacyPosition(y)
                val fen = readFen(position)
                val flipped = readLegacyFlip(board)
                val positionClass = position?.javaClass?.name
                handlePosition(board, BoardKind.LEGACY, fen, flipped, positionClass)
            }
        }
        installAfterHook(
            loader,
            LEGACY_BOARD,
            "onLayout",
            "boolean",
            "int",
            "int",
            "int",
            "int"
        ) { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            runOnMain(board) {
                layoutOverlay(board, BoardKind.LEGACY)
            }
        }
        installAfterHook(loader, LEGACY_BOARD, "setFlipBoard", "boolean") { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            val flipped = param.args.getOrNull(0) as? Boolean ?: readLegacyFlip(board)
            runOnMain(board) {
                handleFlip(board, BoardKind.LEGACY, flipped)
            }
        }
    }

    private fun installV2Hooks(loader: ClassLoader) {
        installAfterHook(loader, V2_BOARD, "setPosition", VARIANT_POSITION) { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            val position = param.args.getOrNull(0)
            runOnMain(board) {
                val fen = readFen(position)
                val flipped = readV2Flip(board)
                val positionClass = position?.javaClass?.name
                handlePosition(board, BoardKind.V2, fen, flipped, positionClass)
            }
        }
        installAfterHook(
            loader,
            V2_BOARD,
            "onLayout",
            "boolean",
            "int",
            "int",
            "int",
            "int"
        ) { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            runOnMain(board) {
                layoutOverlay(board, BoardKind.V2)
            }
        }
        installAfterHook(loader, V2_BOARD, "setBoardFlipped", "boolean") { param ->
            val board = param.instanceOrNull<View>() ?: return@installAfterHook
            val flipped = param.args.getOrNull(0) as? Boolean ?: readV2Flip(board)
            runOnMain(board) {
                handleFlip(board, BoardKind.V2, flipped)
            }
        }
    }

    private fun installAfterHook(
        loader: ClassLoader,
        className: String,
        methodName: String,
        vararg paramTypes: String,
        onAfter: (HookParam) -> Unit
    ) {
        runCatching {
            val clazz = loader.loadClass(className)
            val types = paramTypes.map { resolveType(loader, it) }.toTypedArray()
            val method = findMethod(clazz, methodName, *types)
                ?: error("method not found")
            method.hook {
                after {
                    runCatching { onAfter(this) }.onFailure {
                        YLog.error("ChessHook: $className.$methodName hook body failed: $it")
                    }
                }
            }
            YLog.info(
                "ChessHook: hooked $className.$methodName(" +
                    "${types.joinToString(",") { it.simpleName }})"
            )
        }.onFailure {
            YLog.error("ChessHook: failed to hook $className.$methodName: $it")
        }
    }

    private fun resolveType(loader: ClassLoader, name: String): Class<*> = when (name) {
        "boolean" -> Boolean::class.javaPrimitiveType!!
        "int" -> Int::class.javaPrimitiveType!!
        else -> loader.loadClass(name)
    }

    private fun findMethod(
        clazz: Class<*>,
        name: String,
        vararg parameterTypes: Class<*>
    ): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            val cur = current
            val method = runCatching { cur.getDeclaredMethod(name, *parameterTypes) }.getOrNull()
            if (method != null) {
                method.isAccessible = true
                return method
            }
            current = cur.superclass
        }
        return null
    }

    private fun handlePosition(
        board: View,
        kind: BoardKind,
        fen: String?,
        flipped: Boolean,
        positionClass: String?
    ) {
        val settings = loadSettings()
        val state = stateOf(board)
        state.fen = fen
        state.flipped = flipped
        state.positionClass = positionClass

        val overlay = ensureOverlay(board, state)
        if (overlay == null) {
            logAttachFailureOnce()
            return
        }

        applyOverlaySettings(overlay, settings)

        if (!settings.engineEnabled) {
            state.lastSubmitKey = null
            coordinator?.clear()
            overlay.clear()
        } else if (fen != null) {
            if (fen != state.lastSubmitKey) {
                state.lastSubmitKey = fen
                overlay.clear()
                coordinator?.submit(fen)
                logFirstFen(kind, fen, positionClass)
            }
        } else {
            state.lastSubmitKey = null
            overlay.clear()
        }

        layoutOverlay(board, kind)
        overlay.invalidate()
    }

    private fun handleFlip(board: View, kind: BoardKind, flipped: Boolean) {
        val state = stateOf(board)
        state.flipped = flipped
        val overlay = state.overlay ?: return
        layoutOverlay(board, kind)
        overlay.invalidate()
    }

    private fun ensureOverlay(board: View, state: BoardUiState): BoardOverlayView? {
        state.overlay?.let { existing ->
            if (existing.parent === board) return existing
        }
        val group = board as? ViewGroup ?: return null
        var existing: BoardOverlayView? = null
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is BoardOverlayView) {
                if (existing == null) {
                    existing = child
                } else {
                    group.removeView(child)
                }
            }
        }
        val overlay = existing ?: BoardOverlayView(board.context).also { view ->
            view.isClickable = false
            view.isFocusable = false
            view.isFocusableInTouchMode = false
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            group.addView(view, ViewGroup.LayoutParams(0, 0))
        }
        if (group.indexOfChild(overlay) != group.childCount - 1) {
            overlay.bringToFront()
        }
        state.overlayRef = WeakReference(overlay)
        return overlay
    }

    private fun layoutOverlay(board: View, kind: BoardKind) {
        val state = existingState(board) ?: return
        val overlay = state.overlay ?: return

        val left: Int
        val top: Int
        val width: Int
        val height: Int

        if (kind == BoardKind.V2) {
            val boardRect = readRectField(board, "f")
            val squareSize = callSquareSize(board)
            if (boardRect != null && squareSize > 0f) {
                left = boardRect.left
                top = boardRect.top
                width = (squareSize * 8f).toInt()
                height = width
            } else if (boardRect != null && boardRect.width() > 0 && boardRect.height() > 0) {
                left = boardRect.left
                top = boardRect.top
                width = boardRect.width()
                height = boardRect.height()
            } else {
                return
            }
        } else {
            val side = minOf(board.width, board.height)
            if (side <= 0) return
            left = 0
            top = 0
            width = side
            height = side
        }

        if (width <= 0 || height <= 0) return

        overlay.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        overlay.layout(left, top, left + width, top + height)
        overlay.setBoardRect(0f, 0f, width.toFloat(), height.toFloat(), state.flipped)
        overlay.invalidate()
    }

    private fun onEngineUpdate(update: EngineUpdate) {
        val targetFen = update.fen
        if (targetFen == null) {
            val all = synchronized(states) { states.values.toList() }
            val settings = loadSettings()
            for (state in all) {
                state.lastSubmitKey = null
                val overlay = state.overlay ?: continue
                applyOverlaySettings(overlay, settings)
                overlay.clear()
                overlay.invalidate()
            }
            return
        }
        val matches: List<BoardUiState> = synchronized(states) {
            states.values.filter { it.fen == targetFen }
        }
        if (matches.isEmpty()) return

        val settings = loadSettings()
        val analysis = update.analysis
        val error = update.error
        if (error != null) {
            matches.forEach { it.lastSubmitKey = null }
        }
        val overlays = matches.mapNotNull { it.overlay }
        for (overlay in overlays) {
            applyOverlaySettings(overlay, settings)
            when {
                error != null -> {
                    logEngineErrorOnce(error)
                    overlay.clear()
                }
                !settings.engineEnabled -> overlay.clear()
                analysis != null -> overlay.setAnalysis(analysis)
                else -> overlay.clear()
            }
            overlay.invalidate()
        }
    }

    private fun applyOverlaySettings(overlay: BoardOverlayView, settings: Config.Settings) {
        overlay.setShowArrow(settings.showArrow)
        overlay.setShowEval(settings.showEval)
        overlay.setSecondaryArrows(settings.multiPv > 1)
        overlay.setShowBadgeDetail(settings.showDetail)
        overlay.setShowEvalBar(settings.showEvalBar)
        overlay.setShowStatus(true)
    }

    private fun loadSettings(): Config.Settings {
        val now = System.nanoTime()
        if (settingsCacheAtNanos != 0L && now - settingsCacheAtNanos < SETTINGS_TTL_NANOS) {
            return settingsCache
        }
        val p = cachedPrefs ?: runCatching { preferences(Config.PREFS_NAME) }
            .getOrNull()
            ?.also { cachedPrefs = it }
            ?: return settingsCache
        val fresh = Config.readOrNull(p) ?: return settingsCache
        settingsCache = fresh
        settingsCacheAtNanos = now
        return fresh
    }

    private fun stateOf(board: View): BoardUiState = synchronized(states) {
        states.getOrPut(board) { BoardUiState() }
    }

    private fun existingState(board: View): BoardUiState? = synchronized(states) {
        states[board]
    }

    private fun runOnMain(board: View, action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            board.post(action)
        }
    }

    private fun logFirstFen(kind: BoardKind, fen: String, positionClass: String?) {
        val shouldLog = synchronized(this) {
            firstFenLoggedKinds.add(kind)
        }
        if (shouldLog) {
            YLog.info("ChessHook: first FEN ($kind, position=${positionClass ?: "?"}): $fen")
        }
    }

    private fun logEngineErrorOnce(error: String) {
        val shouldLog = synchronized(this) {
            if (engineErrorLogged) false else {
                engineErrorLogged = true
                true
            }
        }
        if (shouldLog) YLog.error("ChessHook: engine error: $error")
    }

    private fun logAttachFailureOnce() {
        val shouldLog = synchronized(this) {
            if (attachFailureLogged) false else {
                attachFailureLogged = true
                true
            }
        }
        if (shouldLog) YLog.error("ChessHook: board view is not a ViewGroup; cannot attach overlay")
    }

    private fun normalizeFen(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return EngineCoordinator.normalizeFenInput(raw)
    }

    private fun readFen(position: Any?): String? {
        if (position == null) return null
        return runCatching {
            normalizeFen(invokeNoArg(position, "p") as? String)
        }.getOrNull()
    }

    private fun readLegacyPosition(y: Any?): Any? {
        if (y == null) return null
        return runCatching {
            val field = runCatching {
                y.javaClass.getDeclaredField("a").apply { isAccessible = true }
            }.getOrNull()
            val fromField = field?.let { runCatching { it.get(y) }.getOrNull() }
            if (fromField != null) {
                fromField
            } else {
                val fromMethod = runCatching {
                    y.javaClass.methods.firstOrNull { method ->
                        method.parameterCount == 0 &&
                            (method.name == "a" || method.name == "getA") &&
                            method.returnType != Void.TYPE
                    }
                }.getOrNull()
                fromMethod?.let { runCatching { it.invoke(y) }.getOrNull() }
                    ?: runCatching { invokeNoArg(y, "p") }.getOrNull()?.let { y }
            }
        }.getOrNull()
    }

    private fun readLegacyFlip(board: Any): Boolean = runCatching {
        (invokeNoArg(board, "getFlipBoard") as? Boolean) ?: false
    }.getOrDefault(false)

    private fun readV2Flip(board: Any): Boolean = runCatching {
        (invokeNoArg(board, "b") as? Boolean) ?: false
    }.getOrDefault(false)

    private fun callSquareSize(board: Any): Float {
        val direct = runCatching {
            (invokeNoArg(board, "getSquareSize") as? Number)?.toFloat()
        }.getOrNull()
        if (direct != null && direct > 0f) return direct
        val delegated = runCatching {
            val delegate = invokeNoArg(board, "getDrawDelegate")
            ((delegate?.let { invokeNoArg(it, "getSquareSize") } as? Number)?.toFloat())
        }.getOrNull()
        if (delegated != null && delegated > 0f) return delegated
        return direct ?: delegated ?: 0f
    }

    private fun readRectField(board: Any, fieldName: String): Rect? = runCatching {
        var current: Class<*>? = board.javaClass
        while (current != null) {
            val cur = current
            val field = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return@runCatching field.get(board) as? Rect
            }
            current = cur.superclass
        }
        null
    }.getOrNull()

    private fun invokeNoArg(target: Any, methodName: String): Any? {
        return runCatching {
            val method = findNoArgMethod(target.javaClass, methodName) ?: return null
            method.invoke(target)
        }.getOrNull()
    }

    private fun findNoArgMethod(clazz: Class<*>, methodName: String): Method? {
        runCatching { clazz.getMethod(methodName) }.getOrNull()?.let { method ->
            method.isAccessible = true
            return method
        }
        var current: Class<*>? = clazz
        while (current != null) {
            val cur = current
            val method = runCatching { cur.getDeclaredMethod(methodName) }.getOrNull()
            if (method != null) {
                method.isAccessible = true
                return method
            }
            current = cur.superclass
        }
        return null
    }
}

package com.reckless.chessmodule

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.highcapable.yukihookapi.YukiHook
import com.highcapable.yukihookapi.hook.log.YLog
import com.highcapable.yukihookapi.runtime.bridge.FrameworkServiceBridge
import com.reckless.chessmodule.engine.AnalysisListener
import com.reckless.chessmodule.engine.AnalysisRequest
import com.reckless.chessmodule.engine.AnalysisUpdate
import com.reckless.chessmodule.engine.PvLine
import com.reckless.chessmodule.engine.SearchResult
import com.reckless.chessmodule.engine.UciEngine
import com.reckless.chessmodule.engine.UciEngineException
import com.reckless.chessmodule.engine.fenSideToMove
import com.reckless.chessmodule.overlay.EngineScore
import com.reckless.chessmodule.overlay.ScoreFormat
import com.reckless.chessmodule.overlay.Side
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var statusPill: TextView
    private lateinit var statusText: TextView
    private lateinit var versionText: TextView
    private lateinit var savedText: TextView
    private lateinit var engineEnabled: Switch
    private lateinit var moveTimeSeek: SeekBar
    private lateinit var moveTimeValue: TextView
    private lateinit var depthSeek: SeekBar
    private lateinit var depthValue: TextView
    private lateinit var multiPv1: Button
    private lateinit var multiPv2: Button
    private lateinit var multiPv3: Button
    private lateinit var threads1: Button
    private lateinit var threads2: Button
    private lateinit var showArrow: Switch
    private lateinit var showEval: Switch
    private lateinit var showEvalBar: Switch
    private lateinit var showDetail: Switch
    private lateinit var testButton: Button
    private lateinit var testProgress: ProgressBar
    private lateinit var testStatus: TextView
    private lateinit var testOutput: TextView

    private var serviceBridge: FrameworkServiceBridge? = null
    private var summaryText: String? = null
    private var selectedMultiPv: Int = Config.DEFAULT_MULTI_PV
    private var selectedThreads: Int = Config.DEFAULT_THREADS

    private var testRunning = false
    private var testGeneration = 0L

    @Volatile
    private var testEngine: UciEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusPill = findViewById(R.id.statusPill)
        statusText = findViewById(R.id.statusText)
        versionText = findViewById(R.id.versionText)
        savedText = findViewById(R.id.savedText)
        engineEnabled = findViewById(R.id.engineEnabled)
        moveTimeSeek = findViewById(R.id.moveTimeSeek)
        moveTimeValue = findViewById(R.id.moveTimeValue)
        depthSeek = findViewById(R.id.depthSeek)
        depthValue = findViewById(R.id.depthValue)
        multiPv1 = findViewById(R.id.multiPv1)
        multiPv2 = findViewById(R.id.multiPv2)
        multiPv3 = findViewById(R.id.multiPv3)
        threads1 = findViewById(R.id.threads1)
        threads2 = findViewById(R.id.threads2)
        showArrow = findViewById(R.id.showArrow)
        showEval = findViewById(R.id.showEval)
        showEvalBar = findViewById(R.id.showEvalBar)
        showDetail = findViewById(R.id.showDetail)
        testButton = findViewById(R.id.testButton)
        testProgress = findViewById(R.id.testProgress)
        testStatus = findViewById(R.id.testStatus)
        testOutput = findViewById(R.id.testOutput)

        versionText.text = getString(R.string.version_format, BuildConfig.VERSION_NAME)

        setupControls()
        bind(Config.read(this))

        findViewById<Button>(R.id.saveButton).setOnClickListener { saveSettings() }

        refreshStatus(false)
        serviceBridge = YukiHook.Status.observeFrameworkService(null, object : FrameworkServiceBridge {
            override fun onServiceChanged(available: Boolean) {
                val sync = if (available) {
                    Config.pushToShared(this@MainActivity)
                } else {
                    Config.SyncState.UNAVAILABLE
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (summaryText != null) {
                        renderSync(sync)
                    }
                    refreshStatus(available)
                }
            }
        })
    }

    override fun onDestroy() {
        testGeneration++
        testRunning = false
        val engine = testEngine
        testEngine = null
        if (engine != null) {
            Thread({
                runCatching { engine.shutdown() }
            }, "reckless-test-shutdown").apply { isDaemon = true }.start()
        }
        serviceBridge?.unregister()
        serviceBridge = null
        super.onDestroy()
    }

    private fun setupControls() {
        moveTimeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateMoveTimeLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        depthSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateDepthLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        multiPv1.setOnClickListener { selectMultiPv(1) }
        multiPv2.setOnClickListener { selectMultiPv(2) }
        multiPv3.setOnClickListener { selectMultiPv(3) }
        threads1.setOnClickListener { selectThreads(1) }
        threads2.setOnClickListener { selectThreads(2) }
        testButton.setOnClickListener { runEngineTest() }
    }

    private fun selectMultiPv(value: Int) {
        selectedMultiPv = value.coerceIn(Config.MIN_MULTI_PV, Config.MAX_MULTI_PV)
        updateSegmentedSelection()
    }

    private fun selectThreads(value: Int) {
        selectedThreads = value.coerceIn(Config.MIN_THREADS, Config.MAX_THREADS)
        updateSegmentedSelection()
    }

    private fun updateSegmentedSelection() {
        multiPv1.isSelected = selectedMultiPv == 1
        multiPv2.isSelected = selectedMultiPv == 2
        multiPv3.isSelected = selectedMultiPv == 3
        threads1.isSelected = selectedThreads == 1
        threads2.isSelected = selectedThreads == 2
    }

    private fun moveTimeFromSeek(): Int =
        Config.MIN_MOVE_TIME_MS + moveTimeSeek.progress * MOVE_TIME_STEP_MS

    private fun updateMoveTimeLabel() {
        moveTimeValue.text = getString(R.string.move_time_value, moveTimeFromSeek())
    }

    private fun updateDepthLabel() {
        val depth = depthSeek.progress
        depthValue.text = if (depth <= 0) {
            getString(R.string.depth_time_only)
        } else {
            getString(R.string.depth_value, depth)
        }
    }

    private fun saveSettings() {
        val parsed = parseSettings()
        val result = Config.write(this, parsed.settings)
        bind(result.settings)
        summaryText = getString(
            if (parsed.adjusted) R.string.saved_summary_adjusted else R.string.saved_summary,
            result.settings.moveTimeMs,
            result.settings.depth,
            result.settings.multiPv
        )
        renderSync(result.sync)
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
    }

    private fun parseSettings(): ParsedSettings {
        val requested = Config.Settings(
            engineEnabled = engineEnabled.isChecked,
            moveTimeMs = moveTimeFromSeek(),
            depth = depthSeek.progress,
            multiPv = selectedMultiPv,
            showArrow = showArrow.isChecked,
            showEval = showEval.isChecked,
            threads = selectedThreads,
            showDetail = showDetail.isChecked,
            showEvalBar = showEvalBar.isChecked
        )
        val normalized = Config.sanitize(requested)
        val adjusted = normalized != requested
        return ParsedSettings(normalized, adjusted)
    }

    private fun renderSync(sync: Config.SyncState) {
        val summary = summaryText ?: return
        val syncText = getString(
            when (sync) {
                Config.SyncState.SYNCED -> R.string.sync_synced
                Config.SyncState.UNAVAILABLE -> R.string.sync_unavailable
                Config.SyncState.FAILED -> R.string.sync_failed
            }
        )
        savedText.text = "$summary\n$syncText"
        savedText.setTextColor(
            when (sync) {
                Config.SyncState.SYNCED -> getColor(R.color.accent)
                Config.SyncState.UNAVAILABLE -> getColor(R.color.warning)
                Config.SyncState.FAILED -> getColor(R.color.error)
            }
        )
    }

    private fun bind(settings: Config.Settings) {
        engineEnabled.isChecked = settings.engineEnabled
        val clampedMoveTime = settings.moveTimeMs.coerceIn(UI_MIN_MOVE_TIME_MS, UI_MAX_MOVE_TIME_MS)
        moveTimeSeek.progress = ((clampedMoveTime - Config.MIN_MOVE_TIME_MS) / MOVE_TIME_STEP_MS.toFloat())
            .roundToInt()
            .coerceIn(0, MOVE_TIME_MAX_PROGRESS)
        depthSeek.progress = settings.depth.coerceIn(0, UI_MAX_DEPTH)
        selectedMultiPv = settings.multiPv.coerceIn(Config.MIN_MULTI_PV, Config.MAX_MULTI_PV)
        selectedThreads = settings.threads.coerceIn(Config.MIN_THREADS, Config.MAX_THREADS)
        showArrow.isChecked = settings.showArrow
        showEval.isChecked = settings.showEval
        showEvalBar.isChecked = settings.showEvalBar
        showDetail.isChecked = settings.showDetail
        updateMoveTimeLabel()
        updateDepthLabel()
        updateSegmentedSelection()
    }

    private fun refreshStatus(serviceAvailable: Boolean) {
        val text = runCatching {
            val active = YukiHook.Status.isModuleActive
            val executor = YukiHook.Status.Executor
            buildString {
                append("Framework service: ").append(if (serviceAvailable) "connected" else "not connected")
                append("\nModule active: ").append(active)
                if (active) {
                    append("\nFramework: ").append(executor.name).append(" ").append(executor.version)
                    append(" (API ").append(executor.apiVersion).append(")")
                }
                append("\nScope targets: com.chess, com.splendapps.checkmate")
            }
        }.getOrElse {
            YLog.warn("Status check failed: ${it.message}")
            getString(R.string.status_loading)
        }
        statusText.text = text
        statusPill.text = getString(
            if (serviceAvailable) R.string.status_connected else R.string.status_disconnected
        )
        statusPill.setBackgroundResource(
            if (serviceAvailable) R.drawable.bg_pill_green else R.drawable.bg_pill_amber
        )
    }

    // ---------------------------------------------------------------------------------------------
    // In-app engine test bench
    // ---------------------------------------------------------------------------------------------

    private fun runEngineTest() {
        if (testRunning) return
        val binary = resolveEngineBinary()
        if (binary == null) {
            showTestError(getString(R.string.test_binary_missing))
            return
        }

        testRunning = true
        val generation = ++testGeneration
        testButton.isEnabled = false
        testProgress.visibility = View.VISIBLE
        testStatus.setTextColor(getColor(R.color.text_secondary))
        testStatus.setText(R.string.test_engine_thinking)
        testOutput.visibility = View.GONE
        testOutput.text = getString(R.string.test_no_result)

        Thread({
            val engine = UciEngine(binary.absolutePath, "Reckless")
            testEngine = engine
            var finishedResult: SearchResult? = null
            var finishedName: String? = null
            var failure: String? = null
            try {
                if (!runCatching { binary.canExecute() }.getOrDefault(false)) {
                    runCatching { binary.setExecutable(true, false) }
                }
                engine.start(HANDSHAKE_TIMEOUT_MS)
                engine.setOption("Hash", "16")
                engine.setOption("Threads", "1")
                engine.setPositionStartpos()

                val latch = CountDownLatch(1)
                var completion: SearchResult? = null
                val listener = object : AnalysisListener {
                    override fun onUpdate(update: AnalysisUpdate) {
                        val line = update.lines.firstOrNull { it.multipv == 1 } ?: update.latest
                        postToUi(generation) {
                            if (completion == null && testRunning) {
                                testStatus.text = if (line.depth > 0) {
                                    getString(R.string.test_engine_thinking_depth, line.depth)
                                } else {
                                    getString(R.string.test_engine_thinking)
                                }
                            }
                        }
                    }

                    override fun onComplete(result: SearchResult) {
                        completion = result
                        latch.countDown()
                    }
                }
                val started = engine.analyze(
                    AnalysisRequest(movetimeMs = TEST_MOVETIME_MS, multiPV = 1),
                    listener
                )
                if (!started) throw UciEngineException(getString(R.string.test_analyze_failed))
                if (!latch.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    runCatching { engine.stop() }
                    throw UciEngineException(getString(R.string.test_timeout))
                }
                val result = completion ?: throw UciEngineException(getString(R.string.test_unknown_error))
                if (result.error != null) throw UciEngineException(result.error)
                finishedResult = result
                finishedName = engine.engineUciName ?: "Reckless"
            } catch (t: Throwable) {
                failure = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                runCatching { engine.shutdown() }
                if (testEngine === engine) testEngine = null
            }

            val result = finishedResult
            val name = finishedName
            val error = failure
            postToUi(generation) {
                finishTestUi()
                if (result != null) {
                    showTestResult(result, name ?: "Reckless")
                } else {
                    showTestError(error ?: getString(R.string.test_unknown_error))
                }
            }
        }, "reckless-engine-test").apply { isDaemon = true }.start()
    }

    private fun finishTestUi() {
        testRunning = false
        testButton.isEnabled = true
        testProgress.visibility = View.GONE
    }

    private fun showTestResult(result: SearchResult, engineName: String) {
        val pv = result.lines.firstOrNull { it.multipv == 1 } ?: result.lines.firstOrNull()
        val bestMove = result.bestMove ?: getString(R.string.test_no_move)
        val scoreText = formatTestScore(pv, result.fen)
        val depth = pv?.depth ?: 0
        val nps = pv?.nps ?: 0L
        val output = buildString {
            append(getString(R.string.test_result_name, engineName)).append('\n')
            append(getString(R.string.test_result_move, bestMove)).append('\n')
            append(getString(R.string.test_result_score, scoreText)).append('\n')
            append(getString(R.string.test_result_depth, depth)).append('\n')
            append(getString(R.string.test_result_nps, ScoreFormat.formatNps(nps)))
        }
        testStatus.setTextColor(getColor(R.color.accent))
        testStatus.setText(R.string.test_engine_done)
        testOutput.setTextColor(getColor(R.color.text_primary))
        testOutput.text = output
        testOutput.visibility = View.VISIBLE
    }

    private fun showTestError(message: String) {
        testRunning = false
        testButton.isEnabled = true
        testProgress.visibility = View.GONE
        testStatus.setTextColor(getColor(R.color.error))
        testStatus.setText(R.string.test_engine_failed)
        testOutput.setTextColor(getColor(R.color.error))
        testOutput.text = getString(R.string.test_error_prefix, message)
        testOutput.visibility = View.VISIBLE
    }

    private fun formatTestScore(pv: PvLine?, fen: String): String {
        if (pv == null) return "—"
        val raw: EngineScore = pv.scoreCp?.let { EngineScore.Centipawns(it) }
            ?: pv.mateIn?.let { EngineScore.Mate(it) }
            ?: return "—"
        val side = if (fenSideToMove(fen) == 'b') Side.BLACK else Side.WHITE
        val whiteScore = ScoreFormat.toWhitePerspective(raw, side)
        return ScoreFormat.formatWhitePov(whiteScore)
    }

    private fun postToUi(generation: Long, block: () -> Unit) {
        runOnUiThread {
            if (generation != testGeneration || isFinishing || isDestroyed) return@runOnUiThread
            block()
        }
    }

    private fun resolveEngineBinary(): File? {
        val info = applicationInfo
        if (info == null) return null
        val candidates = ArrayList<File>()

        val nativeDir = info.nativeLibraryDir
        if (!nativeDir.isNullOrEmpty()) {
            val dir = File(nativeDir)
            candidates += File(dir, ENGINE_LIB_NAME)
            runCatching { dir.listFiles() }.getOrNull()?.forEach { file ->
                if (file.isFile && file.name == ENGINE_LIB_NAME) candidates += file
            }
        }

        val sourceDir = info.sourceDir
        if (!sourceDir.isNullOrEmpty()) {
            val base = File(sourceDir).parentFile
            if (base != null) {
                val libRoot = File(base, "lib")
                runCatching { libRoot.listFiles() }.getOrNull()?.forEach { abiDir ->
                    if (abiDir.isDirectory) {
                        candidates += File(abiDir, ENGINE_LIB_NAME)
                        runCatching { abiDir.listFiles() }.getOrNull()?.forEach { file ->
                            if (file.isFile && file.name == ENGINE_LIB_NAME) candidates += file
                        }
                    }
                }
                runCatching { Build.SUPPORTED_ABIS }.getOrNull()?.forEach { abi ->
                    candidates += File(File(libRoot, mapAbiDir(abi)), ENGINE_LIB_NAME)
                }
                candidates += File(base, ENGINE_LIB_NAME)
            }
        }

        val seen = HashSet<String>()
        for (candidate in candidates) {
            if (!seen.add(candidate.absolutePath)) continue
            if (runCatching { candidate.isFile && candidate.canRead() }.getOrDefault(false)) {
                return candidate
            }
        }
        return null
    }

    private fun mapAbiDir(abi: String): String = when (abi) {
        "arm64-v8a" -> "arm64"
        "armeabi-v7a", "armeabi" -> "arm"
        "x86_64" -> "x86_64"
        "x86" -> "x86"
        else -> abi
    }

    private data class ParsedSettings(
        val settings: Config.Settings,
        val adjusted: Boolean
    )

    companion object {
        private const val MOVE_TIME_STEP_MS = 50
        private const val UI_MIN_MOVE_TIME_MS = Config.MIN_MOVE_TIME_MS
        private const val UI_MAX_MOVE_TIME_MS = 5_000
        private const val MOVE_TIME_MAX_PROGRESS = (UI_MAX_MOVE_TIME_MS - UI_MIN_MOVE_TIME_MS) / MOVE_TIME_STEP_MS
        private const val UI_MAX_DEPTH = 30
        private const val TEST_MOVETIME_MS = 800L
        private const val TEST_TIMEOUT_SECONDS = 15L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val ENGINE_LIB_NAME = "libreckless.so"
    }
}

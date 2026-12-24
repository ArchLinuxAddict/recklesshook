package com.reckless.chessmodule.engine

import java.io.IOException
import java.io.OutputStream
import java.util.TreeMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Self-contained UCI engine client for the Reckless chess engine (and UCI engines in general).
 *
 * Pure JDK (java.lang.Process / java.io / java.util.concurrent), no Android dependencies.
 * Designed to be spawned inside an Android app sandbox (LSPosed module process):
 *  - uses [ProcessBuilder] directly with `redirectErrorStream(true)` (never `sh -c`),
 *  - does not require a writable working directory or a tty,
 *  - one daemon reader thread, one daemon writer thread fed by a bounded blocking queue,
 *  - bounded line length (64 KiB) and bounded command queue; no unbounded buffering,
 *  - ordered teardown: `quit` -> 500 ms grace -> `destroyForcibly()` -> join threads.
 *
 * ### Reckless-specific behavior this client accounts for (see Reckless `src/uci.rs`, `src/thread.rs`)
 *  - While a search is RUNNING the engine's stdin listener silently drops every command except
 *    `isready`, `stop`, `quit` (`uci.rs:136-143`). Therefore [setPosition], [setOption], [newGame]
 *    and a second [analyze] first call `stop` and wait for the terminating `bestmove` line.
 *  - `go` limit parsing is order-sensitive and returns on the first recognized keyword
 *    (`uci.rs:437-480`), so `go depth D movetime M` runs a depth-limited search and ignores
 *    `movetime`. This client therefore runs a watchdog that sends `stop` at `movetimeMs` even when
 *    a depth limit is given.
 *  - `setoption name Hash value <non-int>` and `MoveOverhead` panic the engine
 *    (`uci.rs:311`, `uci.rs:319`). Numeric options are validated/clamped against the `uci`
 *    option metadata before being sent.
 *  - Button options (e.g. `Clear Hash`) must be sent *without* `value` (`uci.rs:306`).
 *  - Truncated FENs are accepted by the engine, but invalid FENs are only reported on stderr and
 *    leave the previous position active (`uci.rs:274-277`); invalid moves are silently ignored
 *    (`uci.rs:292-297`). This client validates and normalizes FENs and move syntax client-side.
 *  - `bestmove (none)` is emitted when there is no legal move / empty `searchmoves`
 *    (`uci.rs:197-210`); it maps to [SearchResult.bestMove] == null.
 *  - Scores are from the side-to-move's point of view (negamax root, no white normalization);
 *    `thread.rs:298-378` formats `info depth .. seldepth .. multipv .. score cp N|mate M
 *    [upperbound|lowerbound] nodes .. time .. nps .. hashfull .. tbhits .. pv ...`.
 *  - Promotion moves are lowercase (`e7e8q`), no `ponder` is ever printed in `bestmove`.
 *  - On mate-in-N positions the engine rapidly iterates to depth 239 (MAX_PLY) and prints one
 *    `info` line per depth in a few milliseconds; callers should expect bursts of updates.
 *
 * ### Threading / callbacks
 *  - [AnalysisListener] callbacks and [onStopped] are invoked on the engine reader thread,
 *    outside all internal locks, in stream order. Keep them short; do not block.
 *    Exception: completions synthesized by [shutdown] / restart / a failed stdin write may run
 *    on the calling thread (still outside all locks).
 *  - [logger] receives protocol diagnostics (`tx: ...` commands, `engine: ...` stderr/stdout
 *    lines, dropped overlong lines) and never prints to stderr by default.
 *  - A search completion (bestmove, stop, process death, shutdown) fires [AnalysisListener.onComplete]
 *    and [onStopped] exactly once.
 *  - Public methods are safe to call from any thread. [stop] is non-blocking; [stopAndWait] blocks.
 *
 * @param binaryPath absolute path of the engine executable (e.g. app `nativeLibraryDir`/reckless).
 * @param engineName used for log prefixes and thread names.
 * @param logger pluggable log sink; default is a no-op (no stderr output).
 */
class UciEngine(
    val binaryPath: String,
    val engineName: String = "Reckless",
    private val logger: (String) -> Unit = {},
) {
    private val stateLock = ReentrantLock()
    private val handshakeCond = stateLock.newCondition()
    private val idleCond = stateLock.newCondition()
    private val controlLock = ReentrantLock()
    private val lifecycleLock = ReentrantLock()

    private val generation = AtomicLong(0L)
    private val connectionEpochCounter = AtomicLong(0L)

    @Volatile
    private var connection: Connection? = null

    private var activeSearch: ActiveSearch? = null
    private var engineReady: Boolean = false
    private var publishedOptions: Map<String, UciOption> = emptyMap()
    private var currentFen: String = START_FEN
    private var currentMultiPV: Int = 1
    private var uciEngineName: String? = null

    /** Called once whenever a search terminates (bestmove, stop, process death, shutdown). */
    @Volatile
    var onStopped: ((SearchResult) -> Unit)? = null

    /**
     * Called once when the engine process exits unexpectedly with its exit code (if known) and
     * the [connectionEpoch] of the connection that exited.
     */
    @Volatile
    var onProcessExit: ((Int?, Long) -> Unit)? = null

    /** Options advertised by the engine's most recent `uci` handshake. */
    val options: Map<String, UciOption>
        get() = stateLock.withLock { publishedOptions }

    /** Engine `id name` string from the last handshake, e.g. `Reckless 0.10.0-dev-8d7d1dd8`. */
    val engineUciName: String?
        get() = stateLock.withLock { uciEngineName }

    /** Monotonic epoch of the current connection; 0 when no connection is attached. */
    val connectionEpoch: Long
        get() = stateLock.withLock { connection?.epoch ?: 0L }

    /** True if the engine process is alive and finished its `uci`/`isready` handshake. */
    val isReady: Boolean
        get() = stateLock.withLock {
            val c = connection
            engineReady && c != null && !c.closed && c.process.isAlive && !c.deathHandled.get()
        }

    /** True while a search is in flight (a `go` was sent and its `bestmove` has not arrived). */
    val isSearching: Boolean
        get() = stateLock.withLock { activeSearch != null }

    /** True if a live engine process is attached. */
    val isRunning: Boolean
        get() = stateLock.withLock { connection?.let { !it.closed && it.process.isAlive } == true }

    /**
     * Starts the engine process and performs the `uci` / `isready` handshake.
     * Idempotent: calling it while already running and ready is a no-op.
     * Restarts after a crash or a previous [shutdown].
     *
     * @throws UciEngineException if the binary cannot be spawned or the handshake fails/times out.
     */
    @JvmOverloads
    fun start(handshakeTimeoutMs: Long = 10_000L) {
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be > 0" }
        lifecycleLock.withLock {
            val alreadyRunning = stateLock.withLock {
                val c = connection
                engineReady && c != null && !c.closed && c.process.isAlive && !c.deathHandled.get()
            }
            if (alreadyRunning) return
            teardown(false)

            val process: Process = try {
                val pb = ProcessBuilder(binaryPath)
                pb.redirectErrorStream(true)
                pb.redirectInput(ProcessBuilder.Redirect.PIPE)
                pb.redirectOutput(ProcessBuilder.Redirect.PIPE)
                pb.start()
            } catch (e: IOException) {
                throw UciEngineException("failed to spawn engine '$binaryPath': ${e.message}", e)
            }

            val watchdog = Executors.newSingleThreadScheduledExecutor(object : ThreadFactory {
                override fun newThread(r: Runnable): Thread =
                    Thread(r, "uci-$engineName-watchdog").apply { isDaemon = true }
            })
            val conn = Connection(
                connectionEpochCounter.incrementAndGet(),
                process,
                ArrayBlockingQueue(COMMAND_QUEUE_CAPACITY),
                watchdog,
            )
            val reader = Thread({ readerLoop(conn) }, "uci-$engineName-reader").apply {
                isDaemon = true
            }
            val writer = Thread({ writerLoop(conn) }, "uci-$engineName-writer").apply {
                isDaemon = true
            }
            conn.reader = reader
            conn.writer = writer

            stateLock.withLock {
                connection = conn
                engineReady = false
                activeSearch = null
                publishedOptions = emptyMap()
                uciEngineName = null
                currentFen = START_FEN
                currentMultiPV = 1
            }

            reader.start()
            writer.start()

            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeTimeoutMs)
            try {
                if (!enqueue(conn, "uci", 1000L)) {
                    throw UciEngineException("engine stdin rejected 'uci' command")
                }
                stateLock.withLock {
                    while (!conn.uciOk) {
                        if (conn.deathHandled.get() || !conn.process.isAlive) {
                            throw UciEngineException(
                                "engine exited during handshake (exit=${runCatching { process.exitValue() }.getOrNull()})",
                            )
                        }
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) throw UciEngineException("timeout waiting for 'uciok' after ${handshakeTimeoutMs}ms")
                        handshakeCond.awaitNanos(remaining)
                    }
                    publishedOptions = LinkedHashMap(conn.optionsMap)
                    uciEngineName = conn.idName
                    val defaultMultiPV = publishedOptions["MultiPV"]?.default?.toIntOrNull()
                    if (defaultMultiPV != null && defaultMultiPV >= 1) currentMultiPV = defaultMultiPV
                }
                if (!enqueue(conn, "isready", 1000L)) {
                    throw UciEngineException("engine stdin rejected 'isready' command")
                }
                stateLock.withLock {
                    while (!conn.readyOk) {
                        if (conn.deathHandled.get() || !conn.process.isAlive) {
                            throw UciEngineException(
                                "engine exited during handshake (exit=${runCatching { process.exitValue() }.getOrNull()})",
                            )
                        }
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) throw UciEngineException("timeout waiting for 'readyok' after ${handshakeTimeoutMs}ms")
                        handshakeCond.awaitNanos(remaining)
                    }
                    engineReady = true
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                teardown(false)
                throw UciEngineException("interrupted during engine handshake", e)
            } catch (e: Exception) {
                teardown(false)
                throw if (e is UciEngineException) e else UciEngineException("engine start failed: ${e.message}", e)
            }
        }
    }

    /**
     * Ordered shutdown: stops any active search, sends `quit`, waits up to 500 ms, then
     * `destroyForcibly()`, closes streams, cancels the watchdog, interrupts and joins threads.
     * Idempotent. A later [start] spawns a fresh process.
     */
    fun shutdown() {
        lifecycleLock.withLock { teardown(true) }
    }

    /**
     * Sets a UCI option. Values are validated against the engine's advertised option metadata
     * (and Reckless's known spin option ranges) to avoid crashing the engine (Reckless panics on
     * non-numeric `Hash`/`MoveOverhead` values). Button options (e.g. `Clear Hash`) are sent
     * without a `value` token; [value] is ignored for them.
     *
     * Any active search is stopped and awaited first, because Reckless ignores `setoption` while
     * searching.
     *
     * @throws IllegalArgumentException for invalid/out-of-range values or line-breaking input.
     * @throws UciEngineException if the engine is not running or does not accept the command.
     */
    @JvmOverloads
    fun setOption(name: String, value: String = "") {
        val cleanName = validateNoNewlines(name, "option name").trim()
        require(cleanName.isNotEmpty()) { "option name must not be empty" }
        val opt = options[cleanName]
        val effectiveType = opt?.type ?: KNOWN_OPTION_TYPES[cleanName]
        val line = when (effectiveType) {
            "button" -> "setoption name $cleanName"
            "spin" -> {
                val v = value.trim().toIntOrNull()
                    ?: throw IllegalArgumentException("option '$cleanName' requires an integer value, got '$value'")
                val min = opt?.min ?: KNOWN_SPIN_RANGES[cleanName]?.first
                val max = opt?.max ?: KNOWN_SPIN_RANGES[cleanName]?.second
                if (min != null && v < min) throw IllegalArgumentException("option '$cleanName' value $v is below minimum $min")
                if (max != null && v > max) throw IllegalArgumentException("option '$cleanName' value $v is above maximum $max")
                "setoption name $cleanName value $v"
            }
            "check" -> {
                val v = value.trim().lowercase()
                require(v == "true" || v == "false") { "option '$cleanName' requires 'true' or 'false', got '$value'" }
                "setoption name $cleanName value $v"
            }
            else -> {
                val cleanValue = validateNoNewlines(value, "option value").trim()
                if (cleanValue.isEmpty() && opt?.type == null) "setoption name $cleanName"
                else "setoption name $cleanName value $cleanValue"
            }
        }
        controlLock.withLock {
            ensureUsable()
            if (!stopActiveSearchAndWait(STOP_TIMEOUT_MS)) {
                throw UciEngineException("engine did not stop for setOption")
            }
            val c = connection ?: throw UciEngineException("engine not started")
            if (!enqueue(c, line)) throw UciEngineException("failed to send setOption")
            if (cleanName == "MultiPV") {
                value.trim().toIntOrNull()?.let { v -> stateLock.withLock { currentMultiPV = v } }
            }
        }
    }

    /** Sends `ucinewgame` (clears Reckless's transposition table and histories). Does not reset the position. */
    fun newGame() {
        controlLock.withLock {
            ensureUsable()
            if (!stopActiveSearchAndWait(STOP_TIMEOUT_MS)) {
                throw UciEngineException("engine did not stop for newGame")
            }
            val c = connection ?: throw UciEngineException("engine not started")
            generation.incrementAndGet()
            if (!enqueue(c, "ucinewgame")) throw UciEngineException("failed to send ucinewgame")
        }
    }

    /**
     * Sets a position from a full FEN, optionally followed by legal UCI moves.
     *
     * The FEN is validated and normalized; missing move counters are padded (`0 1`), and extra
     * fields are ignored. Moves are syntax-checked but not legality-checked (Reckless silently
     * ignores illegal moves, which would desynchronize the engine; pass legal moves).
     *
     * Reckless ignores `position` while searching, so any active search is stopped and awaited
     * first, and the generation token is bumped so stale search results can never be emitted.
     *
     * @throws IllegalArgumentException for malformed FEN or move syntax.
     * @throws UciEngineException if the engine is not running or cannot be stopped.
     */
    @JvmOverloads
    fun setPosition(fen: String, moves: List<String> = emptyList()) {
        validateNoNewlines(fen, "FEN")
        val normalized = normalizeFen(fen)
        val validatedMoves = moves.map { validateMove(it) }
        val baseStm = fenSideToMove(normalized)
        val effectiveStm = if (validatedMoves.size % 2 == 0) baseStm else flipColor(baseStm)
        sendPosition("fen $normalized", validatedMoves, withSideToMove(normalized, effectiveStm))
    }

    /**
     * Sets the starting position, optionally followed by legal UCI moves.
     *
     * @throws IllegalArgumentException for malformed move syntax.
     * @throws UciEngineException if the engine is not running or cannot be stopped.
     */
    @JvmOverloads
    fun setPositionStartpos(moves: List<String> = emptyList()) {
        val validatedMoves = moves.map { validateMove(it) }
        val effectiveStm = if (validatedMoves.size % 2 == 0) 'w' else 'b'
        sendPosition("startpos", validatedMoves, withSideToMove(START_FEN, effectiveStm))
    }

    private fun sendPosition(basePosition: String, moves: List<String>, effectiveFen: String) {
        controlLock.withLock {
            ensureUsable()
            if (!stopActiveSearchAndWait(STOP_TIMEOUT_MS)) {
                throw UciEngineException("engine did not stop for setPosition")
            }
            val c = connection ?: throw UciEngineException("engine not started")
            val cmd = buildString {
                append("position ")
                append(basePosition)
                if (moves.isNotEmpty()) {
                    append(" moves ")
                    append(moves.joinToString(" "))
                }
            }
            generation.incrementAndGet()
            stateLock.withLock { currentFen = effectiveFen }
            if (!enqueue(c, cmd)) throw UciEngineException("failed to send position")
        }
    }

    /**
     * Starts a search for the current position.
     *
     * MultiPV is synced via `setoption name MultiPV value N` when it differs from the last value
     * sent. If a previous search is still running it is stopped and awaited first.
     *
     * `go` construction:
     *  - `depth != null` -> `go depth D` (plus `movetime M` if `movetimeMs > 0`; Reckless stops at
     *    the first limit keyword, so depth wins, and the client watchdog still sends `stop` at
     *    `movetimeMs + 250 ms`),
     *  - `movetimeMs > 0` only -> `go movetime M` (watchdog `stop` at `M + 250 ms` as a safety net),
     *  - neither -> `go infinite` (must be ended with [stop] or [shutdown]).
     *
     * @return true if the search was started.
     * @throws IllegalStateException if multiPV is outside 1..3.
     * @throws UciEngineException if the engine is not running, prior search won't stop, or the
     *         command cannot be enqueued.
     */
    @JvmOverloads
    fun analyze(request: AnalysisRequest, listener: AnalysisListener = NoopAnalysisListener): Boolean {
        require(request.multiPV in 1..MAX_REQUEST_MULTIPV) { "multiPV must be in 1..$MAX_REQUEST_MULTIPV, got ${request.multiPV}" }
        require(request.movetimeMs >= 0L) { "movetimeMs must be >= 0" }
        require(request.depth == null || request.depth > 0) { "depth must be > 0 when specified" }
        controlLock.withLock {
            ensureUsable()
            val c = connection ?: throw UciEngineException("engine not started")
            if (!stopActiveSearchAndWait(STOP_TIMEOUT_MS)) {
                throw UciEngineException("previous search did not stop")
            }
            var needMultiPv = false
            stateLock.withLock {
                if (!engineReady) throw UciEngineException("engine is not ready")
                needMultiPv = request.multiPV != currentMultiPV
            }
            if (needMultiPv && !enqueue(c, "setoption name MultiPV value ${request.multiPV}")) {
                throw UciEngineException("failed to send MultiPV option")
            }
            val search: ActiveSearch
            val goLine: String
            stateLock.withLock {
                if (!engineReady || connection !== c) throw UciEngineException("engine is not ready")
                if (needMultiPv) currentMultiPV = request.multiPV
                val gen = generation.incrementAndGet()
                search = ActiveSearch(gen, currentFen, listener)
                activeSearch = search
            }
            goLine = buildGoCommand(request)
            if (!enqueue(c, goLine, 2000L)) {
                stateLock.withLock {
                    if (activeSearch === search) activeSearch = null
                    idleCond.signalAll()
                }
                throw UciEngineException("failed to send go command")
            }
            if (request.movetimeMs > 0L) scheduleWatchdog(c, search, request.movetimeMs)
            return true
        }
    }

    /**
     * Requests the engine to stop the current search. Non-blocking; the engine still emits
     * `bestmove`, at which point [AnalysisListener.onComplete] and [onStopped] fire once.
     */
    fun stop() {
        var conn: Connection? = null
        stateLock.withLock {
            val c = connection ?: return
            val search = activeSearch ?: return
            if (!search.stopRequested) search.stopRequested = true
            conn = c
        }
        conn?.let { if (!enqueue(it, "stop", 0L)) log("failed to enqueue stop") }
    }

    /**
     * Requests stop and waits for the terminating `bestmove`, firing callbacks on the reader
     * thread. Returns true if no search is active on return.
     */
    @JvmOverloads
    fun stopAndWait(timeoutMs: Long = STOP_TIMEOUT_MS): Boolean {
        require(timeoutMs > 0) { "timeoutMs must be > 0" }
        return stopActiveSearchAndWait(timeoutMs)
    }

    private fun stopActiveSearchAndWait(timeoutMs: Long): Boolean {
        var conn: Connection? = null
        var search: ActiveSearch? = null
        stateLock.withLock {
            conn = connection
            search = activeSearch
            if (activeSearch == null) return true
            if (!search!!.stopRequested) search!!.stopRequested = true
        }
        val c = conn ?: return true
        val s = search ?: return true
        enqueue(c, "stop", 500L)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        stateLock.withLock {
            while (activeSearch === s) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return activeSearch !== s
                try {
                    idleCond.awaitNanos(remaining)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return activeSearch !== s
                }
            }
            return true
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Process plumbing
    // ---------------------------------------------------------------------------------------------

    private fun teardown(gracefulQuit: Boolean) {
        var conn: Connection? = null
        var search: ActiveSearch? = null
        stateLock.withLock {
            conn = connection
            connection = null
            search = activeSearch
            activeSearch = null
            engineReady = false
            idleCond.signalAll()
            handshakeCond.signalAll()
        }
        val c = conn ?: return

        if (gracefulQuit && c.process.isAlive) {
            c.queue.clear()
            if (search != null) {
                enqueue(c, "stop", 100L)
            }
            enqueue(c, "quit", 500L)
            try {
                c.process.waitFor(QUIT_GRACE_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        c.closed = true
        if (c.process.isAlive) {
            c.process.destroyForcibly()
            try {
                c.process.waitFor(500L, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        runCatching { c.process.inputStream.close() }
        runCatching { c.process.outputStream.close() }
        runCatching { c.process.errorStream.close() }
        c.watchdog.shutdownNow()
        c.writer?.interrupt()
        c.reader?.interrupt()
        joinQuietly(c.writer, 1000L)
        joinQuietly(c.reader, 1000L)

        if (search != null) {
            val reason = if (gracefulQuit) "engine shutdown" else "engine restarted"
            dispatchFailure(search!!, reason)
        }
    }

    private fun joinQuietly(thread: Thread?, timeoutMs: Long) {
        if (thread == null || thread === Thread.currentThread()) return
        try {
            thread.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun writerLoop(conn: Connection) {
        try {
            val out: OutputStream = conn.process.outputStream
            while (!conn.closed) {
                val line = try {
                    conn.queue.poll(100L, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: continue
                if (line.isEmpty()) continue
                try {
                    log("tx: $line")
                    val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
                    synchronized(conn.stdinLock) {
                        out.write(bytes)
                        out.flush()
                    }
                } catch (e: IOException) {
                    if (!conn.closed) failConnection(conn, "stdin write failed: ${e.message}")
                    break
                }
            }
            runCatching { out.close() }
        } catch (e: Exception) {
            if (!conn.closed) {
                log("writer loop error: ${e.message}")
                failConnection(conn, "writer error: ${e.message}")
            }
        }
    }

    private fun readerLoop(conn: Connection) {
        var closeReason: String? = null
        try {
            val input = conn.process.inputStream
            val buf = ByteArray(8192)
            val lineBuf = ByteArray(MAX_LINE_BYTES)
            var len = 0
            var overflow = false
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (e: IOException) {
                    if (!conn.closed) closeReason = "stdout read failed: ${e.message}"
                    break
                }
                if (n < 0) break
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    if (b == '\n'.code) {
                        if (overflow) {
                            log("dropped overlong engine line (> $MAX_LINE_BYTES bytes)")
                        } else {
                            var lineLen = len
                            if (lineLen > 0 && (lineBuf[lineLen - 1].toInt() and 0xFF) == '\r'.code) lineLen--
                            if (lineLen > 0) {
                                val text = String(lineBuf, 0, lineLen, Charsets.UTF_8)
                                try {
                                    handleLine(conn, text)
                                } catch (t: Throwable) {
                                    log("error handling engine line: $t")
                                }
                            }
                        }
                        len = 0
                        overflow = false
                    } else if (!overflow) {
                        if (len < MAX_LINE_BYTES) {
                            lineBuf[len++] = b.toByte()
                        } else {
                            overflow = true
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (!conn.closed) closeReason = "reader error: ${t.message}"
        } finally {
            onTransportClosed(conn, closeReason ?: "engine closed stdout")
        }
    }

    private fun failConnection(conn: Connection, reason: String) {
        if (!conn.deathHandled.compareAndSet(false, true)) return
        var dead: ActiveSearch? = null
        var wasCurrent = false
        stateLock.withLock {
            val c = connection
            if (c === conn && !conn.closed) {
                wasCurrent = true
                engineReady = false
                dead = activeSearch
                activeSearch = null
                idleCond.signalAll()
                handshakeCond.signalAll()
            }
        }
        conn.closed = true
        if (conn.process.isAlive) {
            runCatching { conn.process.destroyForcibly() }
        }
        runCatching { conn.process.inputStream.close() }
        runCatching { conn.process.outputStream.close() }
        runCatching { conn.process.errorStream.close() }
        runCatching { conn.watchdog.shutdownNow() }
        if (wasCurrent) {
            log("engine connection failed: $reason")
            dead?.let { dispatchFailure(it, "engine connection failed: $reason") }
            runCatching { conn.process.waitFor(200L, TimeUnit.MILLISECONDS) }
            val code = runCatching { conn.process.exitValue() }.getOrNull()
            invokeSafely { onProcessExit?.invoke(code, conn.epoch) }
        }
    }

    private fun onTransportClosed(conn: Connection, reason: String) {
        if (!conn.deathHandled.compareAndSet(false, true)) return
        var dead: ActiveSearch? = null
        var wasCurrent = false
        stateLock.withLock {
            val c = connection
            if (c === conn && !conn.closed) {
                wasCurrent = true
                engineReady = false
                dead = activeSearch
                activeSearch = null
                idleCond.signalAll()
                handshakeCond.signalAll()
            }
        }
        conn.closed = true
        if (conn.process.isAlive) {
            runCatching { conn.process.destroyForcibly() }
        }
        runCatching { conn.process.inputStream.close() }
        runCatching { conn.process.outputStream.close() }
        runCatching { conn.process.errorStream.close() }
        runCatching { conn.watchdog.shutdownNow() }
        if (wasCurrent) {
            log("engine connection lost: $reason")
            dead?.let { dispatchFailure(it, "engine connection lost: $reason") }
            runCatching { conn.process.waitFor(200L, TimeUnit.MILLISECONDS) }
            val code = runCatching { conn.process.exitValue() }.getOrNull()
            invokeSafely { onProcessExit?.invoke(code, conn.epoch) }
        }
    }

    private fun enqueue(conn: Connection, line: String, timeoutMs: Long = 2000L): Boolean {
        if (conn.closed || !conn.process.isAlive) return false
        val clean = line.replace('\r', ' ').replace('\n', ' ')
        return try {
            val accepted = conn.queue.offer(clean, timeoutMs, TimeUnit.MILLISECONDS)
            if (!accepted) log("command queue full, dropped command after ${timeoutMs}ms: $clean")
            accepted
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun ensureUsable() {
        val ok = stateLock.withLock {
            val c = connection
            engineReady && c != null && !c.closed && c.process.isAlive && !c.deathHandled.get()
        }
        if (!ok) throw UciEngineException("engine '$engineName' is not running; call start() first")
    }

    private fun buildGoCommand(request: AnalysisRequest): String {
        return when {
            request.depth != null -> buildString {
                append("go depth ").append(request.depth)
                if (request.movetimeMs > 0L) append(" movetime ").append(request.movetimeMs)
            }
            request.movetimeMs > 0L -> "go movetime ${request.movetimeMs}"
            else -> "go infinite"
        }
    }

    private fun scheduleWatchdog(conn: Connection, search: ActiveSearch, movetimeMs: Long) {
        val delay = movetimeMs + WATCHDOG_GRACE_MS
        var shouldSchedule = false
        stateLock.withLock {
            shouldSchedule = connection === conn && activeSearch === search && !search.stopRequested
        }
        if (!shouldSchedule) return
        val future = conn.watchdog.schedule({
            var sendStop = false
            stateLock.withLock {
                if (connection === conn && activeSearch === search && !search.stopRequested) {
                    search.stopRequested = true
                    sendStop = true
                }
            }
            if (sendStop) {
                log("watchdog stopping search after ${delay}ms")
                enqueue(conn, "stop", 200L)
            }
        }, delay, TimeUnit.MILLISECONDS)
        var cancelNow = false
        stateLock.withLock {
            if (connection === conn && activeSearch === search && !search.stopRequested) {
                search.watchdog = future
            } else {
                cancelNow = true
            }
        }
        if (cancelNow) future.cancel(false)
    }

    // ---------------------------------------------------------------------------------------------
    // Protocol parsing
    // ---------------------------------------------------------------------------------------------

    private fun handleLine(conn: Connection, line: String) {
        when {
            line == "uciok" -> stateLock.withLock {
                if (connection === conn) {
                    conn.uciOk = true
                    handshakeCond.signalAll()
                }
            }
            line == "readyok" -> stateLock.withLock {
                if (connection === conn) {
                    conn.readyOk = true
                    handshakeCond.signalAll()
                }
            }
            line == "id name" -> {
                conn.idName = ""
            }
            line.startsWith("id name ") -> {
                val name = line.substring(8).trim()
                conn.idName = name
                stateLock.withLock { if (connection === conn) uciEngineName = name }
            }
            line.startsWith("id author ") -> Unit
            line.startsWith("option ") -> {
                parseOptionLine(line)?.let { conn.optionsMap[it.name] = it }
            }
            line == "info" || line.startsWith("info ") -> handleInfo(conn, line)
            line == "bestmove" || line.startsWith("bestmove ") -> handleBestMove(conn, line)
            line.isBlank() -> Unit
            else -> log("engine: $line")
        }
    }

    private fun handleInfo(conn: Connection, line: String) {
        val tokens = splitWhitespace(line)
        var depth = 0
        var seldepth = 0
        var multipv = 1
        var scoreCp: Int? = null
        var mateIn: Int? = null
        var bound: String? = null
        var nodes = 0L
        var nps = 0L
        var hashfull = 0
        var tbhits = 0L
        var timeMs = 0L
        var pv: List<String> = emptyList()
        var sawScoreOrPv = false

        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> {
                    depth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: depth
                    i += 2
                }
                "seldepth" -> {
                    seldepth = tokens.getOrNull(i + 1)?.toIntOrNull() ?: seldepth
                    i += 2
                }
                "multipv" -> {
                    multipv = tokens.getOrNull(i + 1)?.toIntOrNull()?.takeIf { it >= 1 } ?: multipv
                    i += 2
                }
                "score" -> {
                    val kind = tokens.getOrNull(i + 1)
                    val value = tokens.getOrNull(i + 2)?.toIntOrNull()
                    if (kind == "cp" || kind == "mate") {
                        if (value == null) {
                            log("ignoring malformed info score: $line")
                            return
                        }
                        if (kind == "cp") {
                            scoreCp = value
                            mateIn = null
                        } else {
                            mateIn = value
                            scoreCp = null
                        }
                        sawScoreOrPv = true
                        i += 3
                        val boundToken = tokens.getOrNull(i)
                        if (boundToken == "upperbound" || boundToken == "lowerbound") {
                            bound = boundToken
                            i++
                        }
                    } else {
                        i++
                    }
                }
                "nodes" -> {
                    nodes = parseLong(tokens.getOrNull(i + 1), nodes)
                    i += 2
                }
                "nps" -> {
                    nps = parseLong(tokens.getOrNull(i + 1), nps)
                    i += 2
                }
                "hashfull" -> {
                    hashfull = tokens.getOrNull(i + 1)?.toIntOrNull() ?: hashfull
                    i += 2
                }
                "tbhits" -> {
                    tbhits = parseLong(tokens.getOrNull(i + 1), tbhits)
                    i += 2
                }
                "time" -> {
                    timeMs = parseLong(tokens.getOrNull(i + 1), timeMs)
                    i += 2
                }
                "pv" -> {
                    if (i + 1 < tokens.size) {
                        pv = ArrayList(tokens.subList(i + 1, tokens.size))
                        sawScoreOrPv = true
                    }
                    i = tokens.size
                }
                "string" -> {
                    val message = if (i + 1 < tokens.size) tokens.subList(i + 1, tokens.size).joinToString(" ") else ""
                    log("engine: info string $message")
                    return
                }
                "refutation" -> {
                    i += 2
                    while (i < tokens.size && tokens[i] !in INFO_KEYWORDS) i++
                }
                "currline" -> {
                    i += 2
                    while (i < tokens.size && tokens[i] !in INFO_KEYWORDS) i++
                }
                "currmove" -> i += 2
                "currmovenumber", "cpuload", "ebf", "hashfullpermill" -> i += 2
                "wdl" -> i += 4
                "tbhitsmax" -> i += 2
                else -> i++
            }
        }
        if (!sawScoreOrPv) return

        val pvLine = PvLine(
            multipv = multipv,
            depth = depth,
            seldepth = seldepth,
            scoreCp = scoreCp,
            mateIn = mateIn,
            bound = bound,
            nodes = nodes,
            nps = nps,
            hashfull = hashfull,
            tbhits = tbhits,
            timeMs = timeMs,
            pv = pv,
        )

        var update: AnalysisUpdate? = null
        var listener: AnalysisListener? = null
        stateLock.withLock {
            val search = activeSearch
            if (search == null || connection !== conn || search.generation != generation.get()) return
            search.lines[multipv] = pvLine
            listener = search.listener
            update = AnalysisUpdate(
                generation = search.generation,
                fen = search.fen,
                latest = pvLine,
                lines = search.lines.values.toList(),
            )
        }
        val u = update ?: return
        val l = listener ?: return
        try {
            l.onUpdate(u)
        } catch (t: Throwable) {
            log("onUpdate callback threw: $t")
        }
    }

    private fun handleBestMove(conn: Connection, line: String) {
        val tokens = splitWhitespace(line)
        if (tokens.isEmpty() || tokens[0] != "bestmove") return
        val rawMove = tokens.getOrNull(1)
        val bestMove = if (rawMove == null || rawMove == "(none)") null else rawMove
        val ponder = if (tokens.getOrNull(2) == "ponder") tokens.getOrNull(3) else null

        var result: SearchResult? = null
        var listener: AnalysisListener? = null
        var watchdog: ScheduledFuture<*>? = null
        stateLock.withLock {
            val search = activeSearch
            if (search == null || connection !== conn) {
                log("ignoring unexpected bestmove line: $line")
                return
            }
            if (search.generation != generation.get()) {
                log("received bestmove for stale generation ${search.generation} (current ${generation.get()})")
            }
            activeSearch = null
            watchdog = search.watchdog
            listener = search.listener
            result = SearchResult(
                generation = search.generation,
                fen = search.fen,
                bestMove = bestMove,
                ponderMove = ponder,
                lines = search.lines.values.toList(),
                stopped = search.stopRequested,
                error = null,
            )
            idleCond.signalAll()
        }
        watchdog?.cancel(false)
        val r = result ?: return
        val l = listener ?: return
        invokeCallbacks(l, r)
    }

    private fun dispatchFailure(search: ActiveSearch, reason: String) {
        search.watchdog?.cancel(false)
        val result = SearchResult(
            generation = search.generation,
            fen = search.fen,
            bestMove = null,
            ponderMove = null,
            lines = search.lines.values.toList(),
            stopped = true,
            error = reason,
        )
        invokeCallbacks(search.listener, result)
    }

    private fun invokeCallbacks(listener: AnalysisListener, result: SearchResult) {
        try {
            listener.onComplete(result)
        } catch (t: Throwable) {
            log("onComplete callback threw: $t")
        }
        val callback = onStopped
        if (callback != null) {
            try {
                callback(result)
            } catch (t: Throwable) {
                log("onStopped callback threw: $t")
            }
        }
    }

    private fun invokeSafely(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            log("callback threw: $t")
        }
    }

    private fun log(message: String) {
        try {
            logger(message)
        } catch (_: Throwable) {
            // never let a logger failure kill the reader thread
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Internal types
    // ---------------------------------------------------------------------------------------------

    private class Connection(
        val epoch: Long,
        val process: Process,
        val queue: ArrayBlockingQueue<String>,
        val watchdog: ScheduledExecutorService,
    ) {
        val stdinLock = Any()
        val deathHandled = AtomicBoolean(false)
        @Volatile var closed = false
        @Volatile var uciOk = false
        @Volatile var readyOk = false
        @Volatile var reader: Thread? = null
        @Volatile var writer: Thread? = null
        @Volatile var idName: String? = null
        val optionsMap: MutableMap<String, UciOption> = LinkedHashMap()
    }

    private class ActiveSearch(
        val generation: Long,
        val fen: String,
        val listener: AnalysisListener,
    ) {
        val lines: TreeMap<Int, PvLine> = TreeMap()
        var stopRequested: Boolean = false
        var watchdog: ScheduledFuture<*>? = null
    }

    companion object {
        const val START_FEN: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        const val MAX_MULTIPV: Int = 3
        const val MAX_REQUEST_MULTIPV: Int = 3
        const val MAX_LINE_BYTES: Int = 64 * 1024
        const val COMMAND_QUEUE_CAPACITY: Int = 64
        const val STOP_TIMEOUT_MS: Long = 3000L
        const val QUIT_GRACE_MS: Long = 500L
        const val WATCHDOG_GRACE_MS: Long = 250L

        private val WHITESPACE = Regex("\\s+")
        private val KNOWN_SPIN_RANGES: Map<String, Pair<Int, Int>> = mapOf(
            "Hash" to (1 to 262144),
            "Threads" to (1 to 512),
            "MoveOverhead" to (0 to 2000),
            "MultiPV" to (1 to 256),
        )
        private val KNOWN_OPTION_TYPES: Map<String, String> = mapOf(
            "Hash" to "spin",
            "Threads" to "spin",
            "MoveOverhead" to "spin",
            "MultiPV" to "spin",
            "Minimal" to "check",
            "UCI_Chess960" to "check",
            "Clear Hash" to "button",
        )
        private val INFO_KEYWORDS: Set<String> = setOf(
            "depth", "seldepth", "time", "nodes", "pv", "multipv", "score", "currmove",
            "currmovenumber", "hashfull", "tbhits", "sbhits", "cpuload", "string", "refutation",
            "currline", "wdl", "ebf", "upperbound", "lowerbound",
        )

        internal fun splitWhitespace(line: String): List<String> {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return emptyList()
            return trimmed.split(WHITESPACE)
        }

        private fun parseLong(token: String?, default: Long): Long {
            if (token == null) return default
            token.toLongOrNull()?.let { return it }
            token.toDoubleOrNull()?.let { return it.toLong() }
            return default
        }

        private fun parseOptionLine(line: String): UciOption? {
            val tokens = splitWhitespace(line)
            if (tokens.size < 4 || tokens[0] != "option") return null
            val typeIdx = tokens.indexOf("type")
            if (typeIdx <= 1 || typeIdx + 1 >= tokens.size) return null
            val nameStart = if (tokens.getOrNull(1) == "name") 2 else 1
            if (nameStart >= typeIdx) return null
            val name = tokens.subList(nameStart, typeIdx).joinToString(" ")
            val type = tokens[typeIdx + 1]
            var default: String? = null
            var min: Int? = null
            var max: Int? = null
            var i = typeIdx + 2
            while (i < tokens.size) {
                when (tokens[i]) {
                    "default" -> {
                        val start = i + 1
                        var end = start
                        while (end < tokens.size && tokens[end] != "min" && tokens[end] != "max" && tokens[end] != "var") end++
                        default = tokens.subList(start, end).joinToString(" ")
                        i = end
                    }
                    "min" -> {
                        min = tokens.getOrNull(i + 1)?.toIntOrNull()
                        i += 2
                    }
                    "max" -> {
                        max = tokens.getOrNull(i + 1)?.toIntOrNull()
                        i += 2
                    }
                    "var" -> i += 2
                    else -> i++
                }
            }
            return UciOption(name = name, type = type, default = default, min = min, max = max, raw = line)
        }
    }
}

/** Mate scores emitted by [PvLine.rawScoreForSideToMove]/[PvLine.scoreWhite]: `±(BASE - mateIn)`. */
const val MATE_SCORE_BASE: Int = 30_000

/** Base class for client-side errors (spawn failure, handshake timeout, dead engine, ...). */
open class UciEngineException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A UCI option advertised by the engine in its `uci` handshake. */
data class UciOption(
    val name: String,
    val type: String,
    val default: String?,
    val min: Int?,
    val max: Int?,
    val raw: String,
)

/**
 * One principal variation line as reported by the engine.
 *
 * [scoreCp] and [mateIn] are the raw engine values and are from the **side-to-move's** point of
 * view (Reckless is negamax at the root; e.g. Black to move and losing reports negative scores).
 * Exactly one of [scoreCp] / [mateIn] is non-null for a scored line. [mateIn] is in moves;
 * `mateIn == 0` means the side to move is already checkmated (`info depth 0 score mate 0`).
 * [bound] is `"upperbound"` / `"lowerbound"` when the search reported a bound, else null.
 *
 * Use [scoreWhite], [mateForWhite] or [scoreForSideToMove] to normalize against a FEN's
 * side-to-move field.
 */
data class PvLine(
    val multipv: Int,
    val depth: Int = 0,
    val seldepth: Int = 0,
    val scoreCp: Int? = null,
    val mateIn: Int? = null,
    val bound: String? = null,
    val nodes: Long = 0L,
    val nps: Long = 0L,
    val hashfull: Int = 0,
    val tbhits: Long = 0L,
    val timeMs: Long = 0L,
    val pv: List<String> = emptyList(),
) {
    /** First move of the PV in UCI notation, e.g. `e2e4` or `e7e8q`. Null if no PV. */
    val firstMove: String?
        get() = pv.firstOrNull()

    /**
     * Raw score expressed from the side-to-move's POV as centipawns. Mate scores are mapped to
     * `±(MATE_SCORE_BASE - |mate|)` so larger mates are larger magnitudes; `mate 0` maps to
     * `-MATE_SCORE_BASE` (side to move is mated).
     */
    fun rawScoreForSideToMove(): Int? {
        val cp = scoreCp
        if (cp != null) return cp
        val mate = mateIn ?: return null
        return when {
            mate > 0 -> MATE_SCORE_BASE - mate
            mate < 0 -> -(MATE_SCORE_BASE + mate)
            else -> -MATE_SCORE_BASE
        }
    }

    /**
     * Centipawn evaluation from **White's** point of view, using the side-to-move field of [fen]
     * (which must be the position that was searched; use [SearchResult.fen]). Mate scores are
     * mapped as in [rawScoreForSideToMove] with the sign flipped when Black is to move.
     */
    fun scoreWhite(fen: String): Int? {
        val raw = rawScoreForSideToMove() ?: return null
        return if (fenSideToMove(fen) == 'w') raw else -raw
    }

    /** Mate distance from **White's** POV: positive = White mates, negative = White is mated, 0 = STM mated. */
    fun mateForWhite(fen: String): Int? {
        val mate = mateIn ?: return null
        if (mate == 0) return 0
        return if (fenSideToMove(fen) == 'w') mate else -mate
    }

    /**
     * Score (centipawns, mates mapped) from the POV of the side to move in [fen].
     * For the FEN that was actually searched this equals [rawScoreForSideToMove].
     */
    fun scoreForSideToMove(fen: String): Int? {
        val white = scoreWhite(fen) ?: return null
        return if (fenSideToMove(fen) == 'w') white else -white
    }
}

/**
 * Incremental search update.
 *
 * [lines] is a snapshot of all current MultiPV lines sorted by multipv index 1..n (each update
 * replaces the line at the same multipv index); [latest] is the line that just arrived.
 * [fen] is the search root FEN with the side-to-move field adjusted for any `moves` passed to
 * [UciEngine.setPosition], so [PvLine.scoreWhite] works directly with it.
 */
data class AnalysisUpdate(
    val generation: Long,
    val fen: String,
    val latest: PvLine,
    val lines: List<PvLine>,
)

/** Final result of a search. Delivered exactly once per [UciEngine.analyze] call. */
data class SearchResult(
    val generation: Long,
    val fen: String,
    /** Best move in UCI notation (`e7e8q` for promotion), or null for `bestmove (none)` / failure. */
    val bestMove: String?,
    val ponderMove: String?,
    /** Last MultiPV snapshot sorted by multipv index. */
    val lines: List<PvLine>,
    /** True if [UciEngine.stop] / watchdog / shutdown ended the search, or if it failed. */
    val stopped: Boolean,
    /** Non-null when the search ended abnormally (process death, shutdown/restart during search). */
    val error: String?,
)

/** Request for [UciEngine.analyze]. */
data class AnalysisRequest(
    /** Soft/hard time limit in ms. 0 with `depth == null` means `go infinite`. */
    val movetimeMs: Long = 0L,
    /** Optional depth limit. When set with movetime, Reckless honors depth first; the client watchdog still stops at movetime. */
    val depth: Int? = null,
    /** Number of PV lines, 1..3. Synced to the engine via `setoption name MultiPV`. */
    val multiPV: Int = 1,
)

/** Listener for incremental [AnalysisUpdate]s and the single [SearchResult] completion. */
interface AnalysisListener {
    fun onUpdate(update: AnalysisUpdate) {}
    fun onComplete(result: SearchResult) {}
}

/** Default no-op listener. */
object NoopAnalysisListener : AnalysisListener

/** Returns the side to move from a FEN's second field (`'w'` or `'b'`, defaults to `'w'`). */
fun fenSideToMove(fen: String): Char {
    val parts = fen.trim().split(Regex("\\s+"))
    val c = parts.getOrNull(1)?.firstOrNull()?.lowercaseChar()
    return if (c == 'b') 'b' else 'w'
}

internal fun flipColor(stm: Char): Char = if (stm == 'w') 'b' else 'w'

internal fun withSideToMove(normalizedFen: String, stm: Char): String {
    val parts = normalizedFen.trim().split(Regex("\\s+")).toMutableList()
    if (parts.size >= 2) {
        parts[1] = if (stm == 'b') "b" else "w"
        return parts.joinToString(" ")
    }
    return normalizedFen
}

/** Validates and normalizes a FEN: pads missing move counters with `0 1`, truncates extra fields. */
internal fun normalizeFen(fen: String): String {
    val parts = fen.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    require(parts.size >= 2) { "invalid FEN (expected at least board and side-to-move): '$fen'" }
    require(parts.size <= 6) { "invalid FEN (too many fields): '$fen'" }
    validateBoardField(parts[0], fen)
    val stmRaw = parts[1]
    require(stmRaw.length == 1) { "invalid FEN side-to-move '$stmRaw' in '$fen'" }
    val stm = stmRaw[0].lowercaseChar()
    require(stm == 'w' || stm == 'b') { "invalid FEN side-to-move '$stmRaw' in '$fen'" }
    val castling = parts.getOrNull(2)?.takeIf { it.isNotEmpty() } ?: "-"
    require(FEN_CASTLING_PATTERN.matches(castling)) { "invalid FEN castling '$castling' in '$fen'" }
    val ep = parts.getOrNull(3)?.takeIf { it.isNotEmpty() } ?: "-"
    require(FEN_EN_PASSANT_PATTERN.matches(ep)) { "invalid FEN en-passant '$ep' in '$fen'" }
    val half = parts.getOrNull(4)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
    val full = parts.getOrNull(5)?.toIntOrNull()?.takeIf { it >= 1 } ?: 1
    return "${parts[0]} ${if (stm == 'w') "w" else "b"} $castling $ep $half $full"
}

private fun validateBoardField(board: String, originalFen: String) {
    val ranks = board.split('/')
    require(ranks.size == 8) { "invalid FEN board field (need 8 ranks): '$originalFen'" }
    for (rank in ranks) {
        var squares = 0
        for (ch in rank) {
            when {
                ch in '1'..'8' -> squares += ch.digitToInt()
                ch in "prnbqkPRNBQK" -> squares += 1
                else -> throw IllegalArgumentException("invalid FEN board character '$ch' in '$originalFen'")
            }
        }
        require(squares == 8) { "invalid FEN rank '$rank' (has $squares squares) in '$originalFen'" }
    }
}

internal fun validateMove(move: String): String {
    val m = validateNoNewlines(move, "move").trim().lowercase()
    require(MOVE_PATTERN.matches(m)) { "invalid UCI move '$move'" }
    return m
}

internal fun validateNoNewlines(value: String, what: String): String {
    require(value.indexOf('\n') < 0 && value.indexOf('\r') < 0) { "$what must not contain newline characters" }
    return value
}

private val MOVE_PATTERN = Regex("^[a-h][1-8][a-h][1-8][qrbn]?$")
private val FEN_CASTLING_PATTERN = Regex("^(-|[A-Ha-hKQkq]{1,4})$")
private val FEN_EN_PASSANT_PATTERN = Regex("^(-|[a-h][36])$")

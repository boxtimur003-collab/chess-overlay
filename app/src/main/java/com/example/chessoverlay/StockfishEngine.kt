package com.example.chessoverlay

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class SfResult(val move: Move?, val mateIn: Int, val depth: Int, val cp: Int, val error: String?)

/** Stockfish как отдельный процесс (libstockfish.so из jniLibs), общение по протоколу UCI. */
object StockfishEngine {
    private const val EOF = "<<EOF>>"

    @Volatile
    private var proc: Process? = null
    private var out: BufferedWriter? = null
    private var lines = LinkedBlockingQueue<String>()

    @Volatile
    private var ready = false

    fun binary(ctx: Context): File = File(ctx.applicationInfo.nativeLibraryDir, "libstockfish.so")

    private fun send(cmd: String) {
        val w = out ?: return
        w.write(cmd)
        w.write("\n")
        w.flush()
    }

    private fun waitFor(q: LinkedBlockingQueue<String>, token: String, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return false
            val l = q.poll(left, TimeUnit.MILLISECONDS) ?: return false
            if (l == EOF) return false
            if (l.startsWith(token)) return true
        }
    }

    /** Возвращает null, если Stockfish запущен и готов, иначе текст ошибки. */
    @Synchronized
    fun start(ctx: Context): String? {
        val p0 = proc
        if (p0 != null && ready && p0.isAlive) return null
        stop()
        val f = binary(ctx)
        if (f.exists().not()) {
            return "нет файла libstockfish.so (jniLibs/arm64-v8a, useLegacyPackaging)"
        }
        try {
            f.setExecutable(true)
        } catch (e: Exception) {
        }
        try {
            val p = ProcessBuilder(f.absolutePath).redirectErrorStream(true).start()
            val q = LinkedBlockingQueue<String>()
            proc = p
            lines = q
            out = p.outputStream.bufferedWriter()
            val t = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { q.put(it) }
                } catch (e: Exception) {
                }
                q.put(EOF)
            }
            t.isDaemon = true
            t.start()
            send("uci")
            if (waitFor(q, "uciok", 30000L).not()) {
                stop()
                return "Stockfish не ответил (несовместимый процессор?)"
            }
            val cores = Runtime.getRuntime().availableProcessors()
            send("setoption name Threads value ${(cores / 2).coerceIn(1, 4)}")
            send("setoption name Hash value 64")
            send("isready")
            if (waitFor(q, "readyok", 30000L).not()) {
                stop()
                return "Stockfish не завершил запуск"
            }
            ready = true
            return null
        } catch (e: Exception) {
            stop()
            return e.message ?: "ошибка запуска"
        }
    }

    fun stop() {
        ready = false
        try {
            out?.write("quit\n")
            out?.flush()
        } catch (e: Exception) {
        }
        try {
            proc?.destroy()
        } catch (e: Exception) {
        }
        proc = null
        out = null
    }

    private fun parse(s: String): Move? {
        if (s.length < 4) return null
        val f1 = s[0] - 'a'
        val r1 = s[1] - '0'
        val f2 = s[2] - 'a'
        val r2 = s[3] - '0'
        if (f1 !in 0..7 || f2 !in 0..7 || r1 !in 1..8 || r2 !in 1..8) return null
        val promo = if (s.length >= 5) s[4].lowercaseChar() else ' '
        return Move((8 - r1) * 8 + f1, (8 - r2) * 8 + f2, promo)
    }

    /** Лучший ход для позиции fen за moveMs мс. Найденный форсированный мат (глубина >= 12) прерывает поиск раньше. */
    @Synchronized
    fun best(ctx: Context, fen: String, moveMs: Long): SfResult {
        val err = start(ctx)
        if (err != null) return SfResult(null, 0, 0, 0, err)
        val q = lines
        q.clear()
        try {
            send("position fen $fen")
            send("go movetime $moveMs")
        } catch (e: Exception) {
            stop()
            return SfResult(null, 0, 0, 0, "запись в Stockfish не удалась")
        }
        var mate = 0
        var depth = 0
        var cp = 0
        var stopped = false
        val end = System.currentTimeMillis() + moveMs + 10000L
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) {
                stop()
                return SfResult(null, 0, depth, cp, "таймаут")
            }
            val l = q.poll(left, TimeUnit.MILLISECONDS)
            if (l == null) {
                stop()
                return SfResult(null, 0, depth, cp, "таймаут")
            }
            if (l == EOF) {
                ready = false
                return SfResult(null, 0, depth, cp, "Stockfish завершился")
            }
            if (l.startsWith("info") && l.contains(" score ") && l.contains("bound").not()) {
                val tk = l.split(" ")
                val di = tk.indexOf("depth")
                if (di >= 0 && di + 1 < tk.size) depth = tk[di + 1].toIntOrNull() ?: depth
                val si = tk.indexOf("score")
                if (si >= 0 && si + 2 < tk.size) {
                    val v = tk[si + 2].toIntOrNull() ?: 0
                    if (tk[si + 1] == "mate") {
                        mate = v
                        cp = 0
                    } else if (tk[si + 1] == "cp") {
                        cp = v
                        mate = 0
                    }
                }
                if (mate > 0 && depth >= 12 && stopped.not()) {
                    stopped = true
                    send("stop")
                }
            }
            if (l.startsWith("bestmove")) {
                val tk = l.split(" ")
                val s = if (tk.size > 1) tk[1] else ""
                val mv = parse(s)
                return SfResult(mv, if (mate > 0) mate else 0, depth, cp, if (mv == null) "нет хода ($s)" else null)
            }
        }
    }
}

package com.rohan.wsa

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.TimeUnit

/** Blackjack brain: reads the screen (colours + ML Kit OCR), applies basic strategy, taps buttons. */
object Bot {

    /** Raw RGBA frame. */
    class Frame(val buf: ByteBuffer, val w: Int, val h: Int, val rs: Int, val ps: Int) {
        fun rgb(x: Int, y: Int): Int {
            if (x < 0 || y < 0 || x >= w || y >= h) return 0xFF shl 24
            val o = y * rs + x * ps
            return (0xFF shl 24) or
                    ((buf.get(o).toInt() and 255) shl 16) or
                    ((buf.get(o + 1).toInt() and 255) shl 8) or
                    (buf.get(o + 2).toInt() and 255)
        }
    }

    // Colour sample points and tap points as fractions of the screen (measured from the game UI).
    private val HIT = floatArrayOf(0.871f, 0.621f)
    private val STAND = floatArrayOf(0.871f, 0.745f)
    private val DOUBLE = floatArrayOf(0.871f, 0.496f)
    private val BET = floatArrayOf(0.903f, 0.876f)
    private val REPLAY = floatArrayOf(0.609f, 0.658f)
    private val LEAVE = floatArrayOf(0.391f, 0.658f)

    private val HIT_T = floatArrayOf(0.871f, 0.643f)
    private val STAND_T = floatArrayOf(0.871f, 0.768f)
    private val DOUBLE_T = floatArrayOf(0.871f, 0.518f)
    private val BET_T = floatArrayOf(0.903f, 0.903f)
    private val REPLAY_T = floatArrayOf(0.609f, 0.685f)

    @Volatile
    var debug = "idle"

    private var lastProc = 0L
    private var holdUntil = 0L
    private var lastKey: String? = null
    private var stable = 0
    private var betSeen = 0
    private var replaySeen = 0

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    fun reset() {
        lastKey = null; stable = 0; betSeen = 0; replaySeen = 0; holdUntil = 0; debug = "idle"
    }

    // ---------- colour helpers ----------

    private fun avg(f: Frame, p: FloatArray): Int {
        val cx = (p[0] * f.w).toInt()
        val cy = (p[1] * f.h).toInt()
        var r = 0; var g = 0; var b = 0
        for (dy in -2..2) for (dx in -2..2) {
            val c = f.rgb(cx + dx, cy + dy)
            r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255
        }
        return (0xFF shl 24) or ((r / 25) shl 16) or ((g / 25) shl 8) or (b / 25)
    }

    private fun isGreen(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return g > r + 30 && g > b + 50 && g > 70
    }

    private fun isRed(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return r > 140 && g < 80 && b < 80
    }

    private fun isLime(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return g > 180 && b < 110 && r < 215 && g > r + 30
    }

    private fun isOrange(c: Int): Boolean {
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        return r > 200 && g > 90 && g < 200 && b < 90 && r > g + 50
    }

    private fun tap(f: Frame, p: FloatArray) {
        TapService.instance?.tap((p[0] * f.w).toInt(), (p[1] * f.h).toInt())
    }

    // ---------- main loop (called for every frame, cheap early-out) ----------

    fun process(f: Frame, now: Long) {
        if (now - lastProc < 300 || now < holdUntil) return
        lastProc = now

        val hit = isGreen(avg(f, HIT))
        val stand = isRed(avg(f, STAND))
        val dbl = isGreen(avg(f, DOUBLE))
        val bet = isGreen(avg(f, BET))
        val replay = isGreen(avg(f, REPLAY)) && isRed(avg(f, LEAVE))

        when {
            hit && stand -> {
                betSeen = 0; replaySeen = 0
                playHand(f, dbl, now)
            }
            replay -> {
                lastKey = null; stable = 0; betSeen = 0
                replaySeen++
                debug = "Result popup"
                if (replaySeen >= 2) {
                    tap(f, REPLAY_T)
                    debug = "Result popup -> REPLAY"
                    holdUntil = now + 2500
                    replaySeen = 0
                }
            }
            bet -> {
                lastKey = null; stable = 0; replaySeen = 0
                betSeen++
                debug = "Bet screen"
                if (betSeen >= 2) {
                    tap(f, BET_T)
                    debug = "Bet screen -> BET"
                    holdUntil = now + 2500
                    betSeen = 0
                }
            }
            else -> {
                lastKey = null; stable = 0; betSeen = 0; replaySeen = 0
                debug = "Waiting (no buttons)"
            }
        }
    }

    private fun playHand(f: Frame, canDouble: Boolean, now: Long) {
        val pText = ocr(f, 0.665f, 0.745f, true)
        val dText = ocr(f, 0.34f, 0.40f, false)

        val player = parsePlayer(pText)
        val up = parseDealer(dText)
        if (player == null || up == null) {
            debug = "OCR unsure: P='${pText.trim()}' D='${dText.trim()}'"
            lastKey = null; stable = 0
            return
        }

        val key = "${player.first}/${player.second}|$up"
        if (key != lastKey) {
            lastKey = key; stable = 1
            debug = "Reading $key"
            return
        }
        stable++
        if (stable < 2) return

        val a = decide(player.first, player.second, up, canDouble)
        debug = "Player ${player.first}${if (player.second) " soft" else ""} vs $up -> " +
                (if (a == 'H') "HIT" else if (a == 'S') "STAND" else "DOUBLE")
        when (a) {
            'D' -> tap(f, DOUBLE_T)
            'H' -> tap(f, HIT_T)
            else -> tap(f, STAND_T)
        }
        holdUntil = now + 1600
        lastKey = null; stable = 0
    }

    // ---------- strategy ----------

    /** Basic strategy (best possible without card counting). up = dealer upcard 2..11 (11 = Ace). */
    fun decide(total: Int, soft: Boolean, up: Int, canDouble: Boolean): Char {
        if (total >= 21) return 'S'
        var a: Char
        if (!soft) {
            a = when {
                total <= 8 -> 'H'
                total == 9 -> if (up in 3..6) 'D' else 'H'
                total == 10 -> if (up <= 9) 'D' else 'H'
                total == 11 -> if (up <= 10) 'D' else 'H'
                total == 12 -> if (up in 4..6) 'S' else 'H'
                total <= 16 -> if (up <= 6) 'S' else 'H'
                else -> 'S'
            }
        } else {
            a = when {
                total <= 14 -> if (up in 5..6) 'D' else 'H'
                total <= 16 -> if (up in 4..6) 'D' else 'H'
                total == 17 -> if (up in 3..6) 'D' else 'H'
                total == 18 -> if (up in 3..6) 'D' else if (up <= 8) 'S' else 'H'
                else -> 'S'
            }
        }
        if (a == 'D' && !canDouble) a = if (soft && total == 18) 'S' else 'H'
        return a
    }

    // ---------- OCR ----------

    /** Crops the text band (skipping the label), keeps only text-coloured pixels as black on white, runs ML Kit. */
    private fun ocr(f: Frame, fy0: Float, fy1: Float, lime: Boolean): String {
        val x0 = (0.122f * f.w).toInt()
        val x1 = (0.26f * f.w).toInt()
        val y0 = (fy0 * f.h).toInt()
        val y1 = (fy1 * f.h).toInt()
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 0 || h <= 0) return ""

        val scale = 3
        val pad = 24
        val bw = w * scale + pad * 2
        val bh = h * scale + pad * 2
        val px = IntArray(bw * bh)
        Arrays.fill(px, -1) // white
        val black = 0xFF shl 24
        for (y in 0 until h) for (x in 0 until w) {
            val c = f.rgb(x0 + x, y0 + y)
            val on = if (lime) isLime(c) else isOrange(c)
            if (on) {
                for (dy in 0 until scale) for (dx in 0 until scale) {
                    px[(pad + y * scale + dy) * bw + pad + x * scale + dx] = black
                }
            }
        }
        val bmp = Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888)
        return try {
            val res = Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)), 2, TimeUnit.SECONDS)
            res.text
        } catch (e: Exception) {
            ""
        }
    }

    private fun normDigits(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            sb.append(
                when (ch) {
                    'O', 'o', 'Q', 'D' -> '0'
                    'l', 'I', 'i', '|', '!' -> '1'
                    'S', 's' -> '5'
                    'B' -> '8'
                    'Z', 'z' -> '2'
                    'g' -> '9'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun digitTokens(s: String): List<String> =
        Regex("\\d+").findAll(normDigits(s)).map { it.value }.toList()

    /** Returns (total, isSoft) or null. Soft hands show "low / high" where high = low + 10. */
    private fun parsePlayer(text: String): Pair<Int, Boolean>? {
        val t = digitTokens(text)
        if (t.isEmpty()) return null
        if (t.size >= 2) {
            val a = t.first().toIntOrNull() ?: return null
            val b = t.last().toIntOrNull() ?: return null
            return if (b == a + 10 && a in 2..11 && b <= 21) Pair(b, true) else null
        }
        val s = t[0]
        val n = s.toIntOrNull() ?: return null
        if (n in 4..21) return Pair(n, false)
        // '/' may have been dropped or misread as a digit: try splitting, skipping at most one char.
        for (i in 1 until s.length) {
            for (j in i..minOf(i + 1, s.length - 1)) {
                val a = s.substring(0, i).toIntOrNull() ?: continue
                val b = s.substring(j).toIntOrNull() ?: continue
                if (b == a + 10 && a in 2..11 && b <= 21) return Pair(b, true)
            }
        }
        return null
    }

    /** Dealer shows "?+N". Returns upcard value 2..11 or null. */
    private fun parseDealer(text: String): Int? {
        val plus = text.indexOf('+')
        if (plus < 0) return null
        val after = text.substring(plus + 1)
        val t = digitTokens(after)
        if (t.isEmpty()) return null
        if (after.contains('/') || t.size >= 2) return 11
        return when (val n = t[0].toIntOrNull()) {
            null -> null
            1, 11 -> 11
            in 2..10 -> n
            else -> null
        }
    }
}

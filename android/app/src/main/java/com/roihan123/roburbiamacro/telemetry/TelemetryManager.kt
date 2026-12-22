package com.roihan123.roburbiamacro.telemetry

import com.roihan123.roburbiamacro.vision.CollageBuilder
import com.roihan123.roburbiamacro.vision.VisionEngine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Non-blocking local catch logger (CSV + JSONL + optional capped JPEG photos)
 * and async Discord Webhook delivery worker with HTTP 429 retry-after support.
 */
class TelemetryManager(
    private val logsDir: File,
    private val hourlyIntervalMs: Long = 3_600_000L,
) {
    companion object {
        const val DISCORD_AVATAR_URL =
            "https://raw.githubusercontent.com/roihan123/roburbia-fishing-macro/main/assets/logo.png"

        private const val CSV_HEADER =
            "timestamp,event,catch_num,rarity,reel_sec,hour_catches,session_catches,casts,hooks,misses,catch_rate_pct,photo_path"

        fun formatUptime(seconds: Long): String {
            val sec = max(0L, seconds)
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            return when {
                h > 0 -> "${h}h %02dm".format(m)
                m > 0 -> "${m}m %02ds".format(s)
                else -> "${s}s"
            }
        }

        fun hexToColorInt(hex: String, fallback: Int = 0x3B82F6): Int =
            try {
                hex.trim().removePrefix("#").toInt(16) and 0xFFFFFF
            } catch (_: Exception) {
                fallback
            }
    }

    private data class HourBucket(
        val label: String,
        var catches: Int = 0,
        var misses: Int = 0,
        var casts: Int = 0,
        var hooks: Int = 0,
        val rarities: MutableMap<String, Int> = LinkedHashMap(),
        val recentJpegs: ArrayDeque<ByteArray> = ArrayDeque(8),
    )

    private sealed class EventItem {
        data class Catch(
            val timeMs: Long,
            val jpegBytes: ByteArray?,
            val rarity: String,
            val embedColor: Int,
            val reelSec: Float,
            val catchNum: Int,
            val hourCatches: Int,
            val sessionCatches: Int,
            val casts: Int,
            val hooks: Int,
            val misses: Int,
            val hourlyRate: Float,
            val uptimeSec: Long,
        ) : EventItem()

        data class Miss(
            val timeMs: Long,
            val reelSec: Float,
            val hourCatches: Int,
            val sessionCatches: Int,
            val casts: Int,
            val hooks: Int,
            val misses: Int,
        ) : EventItem()

        data class HourlySummary(
            val timeMs: Long,
            val bucketLabel: String,
            val bucketCatches: Int,
            val bucketMisses: Int,
            val bucketRarities: Map<String, Int>,
            val recentJpegs: List<ByteArray>,
            val pastHours: List<Pair<String, Int>>,
            val sessionCatches: Int,
            val sessionMisses: Int,
            val sessionCasts: Int,
            val sessionHooks: Int,
            val hourlyRate: Float,
            val uptimeSec: Long,
        ) : EventItem()

        data class Disconnect(
            val timeMs: Long,
            val jpegBytes: ByteArray?,
            val stalledSec: Int,
            val sessionCatches: Int,
            val uptimeSec: Long,
        ) : EventItem()
    }

    private val lock = Any()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val photosDir = File(logsDir, "photos")
    private val jsonlFile = File(logsDir, "catches.jsonl")
    private val csvFile = File(logsDir, "catches.csv")
    private val errorLogFile = File(logsDir, "macro.log")

    private var webhookUrl = ""
    private var sendCatches = true
    private var sendHourly = true
    private var sendDisconnect = true
    private var saveLocalPhotos = false
    private var maxLocalPhotos = 100
    private var accentColor = 0x3B82F6

    private var sessionActive = false
    private var sessionStartedAt = System.currentTimeMillis()
    private var lastHourlySentAt = System.currentTimeMillis()
    private var sessionCatches = 0
    private var sessionMisses = 0
    private var sessionCasts = 0
    private var sessionHooks = 0
    private val catchTimestamps = ArrayDeque<Long>(512)
    private var currentHour = HourBucket(label = hourLabel(System.currentTimeMillis()))
    private val pastHours = ArrayDeque<Pair<String, Int>>(6)

    @Volatile
    var lastStatus: String = "Logs ready"
        private set

    private val queue = LinkedBlockingQueue<EventItem>(128)
    @Volatile
    private var shutdownFlag = false
    private val workerThread = Thread(::runWorker, "TelemetryWorker").apply {
        isDaemon = true
        start()
    }

    fun configure(
        webhookUrl: String,
        sendCatches: Boolean,
        sendHourly: Boolean,
        sendDisconnect: Boolean,
        saveLocalPhotos: Boolean,
        maxLocalPhotos: Int,
        accentHex: String,
    ) {
        synchronized(lock) {
            this.webhookUrl = webhookUrl.trim()
            this.sendCatches = sendCatches
            this.sendHourly = sendHourly
            this.sendDisconnect = sendDisconnect
            this.saveLocalPhotos = saveLocalPhotos
            this.maxLocalPhotos = max(1, maxLocalPhotos)
            this.accentColor = hexToColorInt(accentHex)
        }
    }

    fun getHourlyRate(): Float {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val cutoff = now - 3_600_000L
            while (catchTimestamps.isNotEmpty() && catchTimestamps.first() < cutoff) {
                catchTimestamps.removeFirst()
            }
            val count = catchTimestamps.size
            val elapsedSec = max(60f, (now - sessionStartedAt) / 1000f)
            return if (elapsedSec < 3600f && count > 0) {
                count * (3600f / elapsedSec)
            } else {
                count.toFloat()
            }
        }
    }

    fun resetSession() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            sessionStartedAt = now
            lastHourlySentAt = now
            sessionCatches = 0
            sessionMisses = 0
            sessionCasts = 0
            sessionHooks = 0
            catchTimestamps.clear()
            pastHours.clear()
            currentHour = HourBucket(label = hourLabel(now))
        }
    }

    fun markSessionRunning(running: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (running && !sessionActive) {
                sessionActive = true
                if (sessionCatches == 0 && sessionCasts == 0) {
                    sessionStartedAt = now
                    lastHourlySentAt = now
                }
            } else if (!running) {
                sessionActive = false
            }
        }
    }

    fun recordCast() = synchronized(lock) {
        sessionCasts++
        currentHour.casts++
    }

    fun recordHook() = synchronized(lock) {
        sessionHooks++
        currentHour.hooks++
    }

    fun recordCatch(
        jpegBytes: ByteArray?,
        rarity: String,
        embedColor: Int,
        reelSec: Float,
    ) {
        val now = System.currentTimeMillis()
        val item: EventItem.Catch
        synchronized(lock) {
            sessionCatches++
            currentHour.catches++
            currentHour.rarities[rarity] = (currentHour.rarities[rarity] ?: 0) + 1
            if (jpegBytes != null) {
                if (currentHour.recentJpegs.size >= 8) currentHour.recentJpegs.removeFirst()
                currentHour.recentJpegs.addLast(jpegBytes)
            }
            catchTimestamps.addLast(now)
            item = EventItem.Catch(
                timeMs = now,
                jpegBytes = jpegBytes,
                rarity = rarity,
                embedColor = embedColor,
                reelSec = reelSec,
                catchNum = sessionCatches,
                hourCatches = currentHour.catches,
                sessionCatches = sessionCatches,
                casts = sessionCasts,
                hooks = sessionHooks,
                misses = sessionMisses,
                hourlyRate = getHourlyRate(),
                uptimeSec = max(0L, (now - sessionStartedAt) / 1000L),
            )
        }
        enqueue(item)
    }

    fun recordMiss(reelSec: Float) {
        val now = System.currentTimeMillis()
        val item = synchronized(lock) {
            sessionMisses++
            currentHour.misses++
            EventItem.Miss(
                timeMs = now,
                reelSec = reelSec,
                hourCatches = currentHour.catches,
                sessionCatches = sessionCatches,
                casts = sessionCasts,
                hooks = sessionHooks,
                misses = sessionMisses,
            )
        }
        enqueue(item)
    }

    fun recordDisconnectAlert(screenshotJpeg: ByteArray?, stalledSec: Int) {
        val now = System.currentTimeMillis()
        val item = synchronized(lock) {
            if (!sendDisconnect) return
            EventItem.Disconnect(
                timeMs = now,
                jpegBytes = screenshotJpeg,
                stalledSec = stalledSec,
                sessionCatches = sessionCatches,
                uptimeSec = max(0L, (now - sessionStartedAt) / 1000L),
            )
        }
        enqueue(item)
    }

    fun tickHourlyCheck() {
        val now = System.currentTimeMillis()
        val due = synchronized(lock) {
            if (!sessionActive) false
            else if (now - lastHourlySentAt >= hourlyIntervalMs) {
                lastHourlySentAt = now
                true
            } else false
        }
        if (due) sendSummaryNow(rotateBucket = true)
    }

    fun sendSummaryNow(rotateBucket: Boolean = false) {
        val now = System.currentTimeMillis()
        val item = synchronized(lock) {
            val b = currentHour
            val jpegs = b.recentJpegs.toList()
            val rars = LinkedHashMap(b.rarities)
            val past = pastHours.toList()
            val bLabel = b.label
            val bCatches = b.catches
            val bMisses = b.misses
            if (rotateBucket) {
                if (pastHours.size >= 6) pastHours.removeFirst()
                pastHours.addLast(bLabel to bCatches)
                currentHour = HourBucket(label = hourLabel(now))
                lastHourlySentAt = now
            }
            EventItem.HourlySummary(
                timeMs = now,
                bucketLabel = bLabel,
                bucketCatches = bCatches,
                bucketMisses = bMisses,
                bucketRarities = rars,
                recentJpegs = jpegs,
                pastHours = past,
                sessionCatches = sessionCatches,
                sessionMisses = sessionMisses,
                sessionCasts = sessionCasts,
                sessionHooks = sessionHooks,
                hourlyRate = getHourlyRate(),
                uptimeSec = max(0L, (now - sessionStartedAt) / 1000L),
            )
        }
        enqueue(item)
    }

    fun sendTestMessageBlocking(): Pair<Boolean, String> {
        val (url, accent) = synchronized(lock) { webhookUrl to accentColor }
        if (url.isBlank()) {
            lastStatus = "Paste a Discord Webhook URL first"
            return false to lastStatus
        }
        if (!url.startsWith("https://discord.com/api/webhooks/") &&
            !url.startsWith("https://discordapp.com/api/webhooks/")
        ) {
            lastStatus = "Invalid Discord Webhook URL"
            return false to lastStatus
        }

        val embed = JSONObject().apply {
            put("title", "Roburbia Mobile Macro Connected")
            put("description", "Catch card photos and hourly money/catch recaps from your phone will appear here.")
            put("color", accent)
            put("timestamp", isoUtc(System.currentTimeMillis()))
            put("footer", JSONObject().apply {
                put("text", "Roburbia Fishing Macro Mobile by roihan123")
                put("icon_url", DISCORD_AVATAR_URL)
            })
        }
        val (ok, err) = postDiscord(url, JSONObject().put("embeds", JSONArray().put(embed)), null, null)
        lastStatus = if (ok) "Discord test sent OK" else "Discord error: $err"
        return ok to lastStatus
    }

    fun shutdown() {
        shutdownFlag = true
        workerThread.interrupt()
    }

    // ------------------------------------------------------------------
    // Background Worker
    // ------------------------------------------------------------------

    private fun enqueue(item: EventItem) {
        if (!queue.offer(item)) {
            queue.poll()
            queue.offer(item)
        }
    }

    private fun runWorker() {
        while (!shutdownFlag) {
            val item = try {
                queue.poll(400, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                if (shutdownFlag) break else continue
            } ?: continue

            try {
                when (item) {
                    is EventItem.Catch -> handleCatch(item)
                    is EventItem.Miss -> handleMiss(item)
                    is EventItem.HourlySummary -> handleHourlySummary(item)
                    is EventItem.Disconnect -> handleDisconnect(item)
                }
            } catch (e: Exception) {
                logError("Worker error: ${e.message}")
            }
        }
    }

    private fun handleCatch(item: EventItem.Catch) {
        val attempts = max(1, item.sessionCatches + item.misses)
        val catchRate = (1000.0 * item.sessionCatches / attempts).toInt() / 10.0

        val (url, sendC, saveLocal, maxLocal, accent) = synchronized(lock) {
            Tuple5(webhookUrl, sendCatches, saveLocalPhotos, maxLocalPhotos, accentColor)
        }

        var photoPath = ""
        if (item.jpegBytes != null && saveLocal) {
            try {
                val dayDir = File(photosDir, dayFormat(item.timeMs)).apply { mkdirs() }
                val fname = "catch_%04d_%s.jpg".format(item.catchNum, timeCompact(item.timeMs))
                val outFile = File(dayDir, fname)
                outFile.writeBytes(item.jpegBytes)
                photoPath = outFile.absolutePath
                pruneOldPhotos(maxLocal)
            } catch (e: Exception) {
                logError("Photo save error: ${e.message}")
            }
        }

        appendLogs(
            timestamp = isoLocal(item.timeMs),
            event = "catch",
            catchNum = item.catchNum.toString(),
            rarity = item.rarity,
            reelSec = "%.2f".format(Locale.US, item.reelSec),
            hourCatches = item.hourCatches.toString(),
            sessionCatches = item.sessionCatches.toString(),
            casts = item.casts.toString(),
            hooks = item.hooks.toString(),
            misses = item.misses.toString(),
            catchRatePct = "%.1f".format(Locale.US, catchRate),
            photoPath = photoPath,
        )

        if (url.isBlank() || !sendC) {
            lastStatus = "Logged catch #${item.catchNum}"
            return
        }

        val color = if (item.embedColor != 0) item.embedColor
        else VisionEngine.RARITY_COLORS[item.rarity] ?: accent
        val title = if (item.rarity == "Caught") "Catch #${item.catchNum}" else "Catch #${item.catchNum} • ${item.rarity}"

        val embed = JSONObject().apply {
            put("title", title)
            put("color", color)
            put("fields", JSONArray().apply {
                put(fieldObj("This Hour", "**${item.hourCatches}** (${item.hourlyRate.toInt()}/hr)", true))
                put(fieldObj("Session", "**${item.sessionCatches}** (${catchRate.toInt()}%)", true))
                put(fieldObj("Reel Time", "%.1fs".format(Locale.US, item.reelSec), true))
            })
            put("timestamp", isoUtc(item.timeMs))
            put("footer", JSONObject().apply {
                put("text", "Mobile • by roihan123 • Casts ${item.casts} • Hooks ${item.hooks} • Uptime ${formatUptime(item.uptimeSec)}")
                put("icon_url", DISCORD_AVATAR_URL)
            })
            if (item.jpegBytes != null) {
                put("image", JSONObject().put("url", "attachment://catch.jpg"))
            }
        }

        val (ok, err) = postDiscord(
            url,
            JSONObject().put("embeds", JSONArray().put(embed)),
            if (item.jpegBytes != null) "catch.jpg" else null,
            item.jpegBytes,
        )
        lastStatus = if (ok) "Sent catch #${item.catchNum} to Discord" else "Saved locally (Discord: $err)"
    }

    private fun handleMiss(item: EventItem.Miss) {
        val attempts = max(1, item.sessionCatches + item.misses)
        val catchRate = (1000.0 * item.sessionCatches / attempts).toInt() / 10.0
        appendLogs(
            timestamp = isoLocal(item.timeMs),
            event = "miss",
            catchNum = "",
            rarity = "",
            reelSec = "%.2f".format(Locale.US, item.reelSec),
            hourCatches = item.hourCatches.toString(),
            sessionCatches = item.sessionCatches.toString(),
            casts = item.casts.toString(),
            hooks = item.hooks.toString(),
            misses = item.misses.toString(),
            catchRatePct = "%.1f".format(Locale.US, catchRate),
            photoPath = "",
        )
    }

    private fun handleHourlySummary(item: EventItem.HourlySummary) {
        val attempts = max(1, item.sessionCatches + item.sessionMisses)
        val catchRate = (1000.0 * item.sessionCatches / attempts).toInt() / 10.0
        val rarityJson = JSONObject().apply {
            item.bucketRarities.forEach { (k, v) -> put(k, v) }
        }.toString()

        appendLogs(
            timestamp = isoLocal(item.timeMs),
            event = "hourly_summary",
            catchNum = item.sessionCatches.toString(),
            rarity = rarityJson,
            reelSec = "",
            hourCatches = item.bucketCatches.toString(),
            sessionCatches = item.sessionCatches.toString(),
            casts = item.sessionCasts.toString(),
            hooks = item.sessionHooks.toString(),
            misses = item.sessionMisses.toString(),
            catchRatePct = "%.1f".format(Locale.US, catchRate),
            photoPath = "",
        )

        val (url, sendH, accent) = synchronized(lock) { Triple(webhookUrl, sendHourly, accentColor) }
        if (url.isBlank() || !sendH) {
            lastStatus = "Hourly log saved (${item.bucketCatches} fish)"
            return
        }

        val fields = JSONArray().apply {
            put(fieldObj("This Hour", "**${item.bucketCatches}** caught (${item.bucketMisses} missed)", true))
            put(fieldObj("Session Total", "**${item.sessionCatches}** fish", true))
            put(fieldObj("Rate / Accuracy", "**${item.hourlyRate.toInt()}/hr** • ${catchRate.toInt()}%", true))

            val named = item.bucketRarities.filter { it.key != "Caught" && it.value > 0 }
            if (named.isNotEmpty()) {
                val line = named.entries.joinToString("  •  ") { "${it.key}: **${it.value}**" }
                put(fieldObj("Rarities This Hour", line, false))
            }

            val trend = (item.pastHours.takeLast(5) + (item.bucketLabel to item.bucketCatches))
                .joinToString("  |  ") { "`${it.first}` **${it.second}**" }
            put(fieldObj("Hourly Trend", trend, false))
        }

        val collage = CollageBuilder.buildHourlyCollage(item.recentJpegs, maxImages = 8)
        val embed = JSONObject().apply {
            put("title", "Hourly Fishing Recap (${hhmm(item.timeMs)})")
            put("color", accent)
            put("fields", fields)
            put("timestamp", isoUtc(item.timeMs))
            put("footer", JSONObject().apply {
                put("text", "Mobile • by roihan123 • Casts ${item.sessionCasts} • Hooks ${item.sessionHooks} • Uptime ${formatUptime(item.uptimeSec)}")
                put("icon_url", DISCORD_AVATAR_URL)
            })
            if (collage != null) {
                put("image", JSONObject().put("url", "attachment://hourly_collage.jpg"))
            }
        }

        val (ok, err) = postDiscord(
            url,
            JSONObject().put("embeds", JSONArray().put(embed)),
            if (collage != null) "hourly_collage.jpg" else null,
            collage,
        )
        lastStatus = if (ok) "Sent hourly recap (${item.bucketCatches} fish)" else "Recap failed: $err"
    }

    private fun handleDisconnect(item: EventItem.Disconnect) {
        appendLogs(
            timestamp = isoLocal(item.timeMs),
            event = "disconnect_alert",
            catchNum = item.sessionCatches.toString(),
            rarity = "",
            reelSec = item.stalledSec.toString(),
            hourCatches = "",
            sessionCatches = item.sessionCatches.toString(),
            casts = "",
            hooks = "",
            misses = "",
            catchRatePct = "",
            photoPath = "",
        )
        val (url, sendD) = synchronized(lock) { webhookUrl to sendDisconnect }
        if (url.isBlank() || !sendD) return

        val embed = JSONObject().apply {
            put("title", "AFK Alert — Fishing HUD Missing")
            put(
                "description",
                "Action button has been hidden for **${item.stalledSec}s** while running.\n" +
                    "Roblox may have disconnected or a popup is blocking the screen."
            )
            put("color", 0xEF4444)
            put("timestamp", isoUtc(item.timeMs))
            put("footer", JSONObject().apply {
                put("text", "Mobile • by roihan123 • Session catches: ${item.sessionCatches} • Uptime ${formatUptime(item.uptimeSec)}")
                put("icon_url", DISCORD_AVATAR_URL)
            })
            if (item.jpegBytes != null) {
                put("image", JSONObject().put("url", "attachment://status.jpg"))
            }
        }

        postDiscord(
            url,
            JSONObject().put("embeds", JSONArray().put(embed)),
            if (item.jpegBytes != null) "status.jpg" else null,
            item.jpegBytes,
        )
    }

    private fun postDiscord(
        url: String,
        payload: JSONObject,
        fileName: String?,
        fileBytes: ByteArray?,
    ): Pair<Boolean, String> {
        payload.put("username", "Roburbia Macro")
        payload.put("avatar_url", DISCORD_AVATAR_URL)
        val payloadStr = payload.toString()

        for (attempt in 0..2) {
            try {
                val body = if (fileName != null && fileBytes != null) {
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("payload_json", payloadStr)
                        .addFormDataPart(
                            "file",
                            fileName,
                            fileBytes.toRequestBody("image/jpeg".toMediaType()),
                        )
                        .build()
                } else {
                    payloadStr.toRequestBody("application/json; charset=utf-8".toMediaType())
                }

                val req = Request.Builder().url(url).post(body).build()
                http.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in 200..299) return true to ""
                    if (code == 429 && attempt < 2) {
                        val retrySec = try {
                            JSONObject(resp.body?.string().orEmpty()).optDouble("retry_after", 1.5)
                        } catch (_: Exception) {
                            1.5
                        }
                        Thread.sleep((min(8.0, max(0.5, retrySec)) * 1000).toLong())
                        return@use
                    }
                    val err = "HTTP $code"
                    logError("Discord webhook failed: $err")
                    return false to err
                }
            } catch (e: Exception) {
                if (attempt < 2) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) {}
                } else {
                    val err = e.javaClass.simpleName
                    logError("Discord exception: ${e.message}")
                    return false to err
                }
            }
        }
        return false to "Retry limit"
    }

    private fun appendLogs(
        timestamp: String,
        event: String,
        catchNum: String,
        rarity: String,
        reelSec: String,
        hourCatches: String,
        sessionCatches: String,
        casts: String,
        hooks: String,
        misses: String,
        catchRatePct: String,
        photoPath: String,
    ) {
        try {
            logsDir.mkdirs()
            val rowObj = JSONObject().apply {
                put("timestamp", timestamp)
                put("event", event)
                put("catch_num", catchNum)
                put("rarity", rarity)
                put("reel_sec", reelSec)
                put("hour_catches", hourCatches)
                put("session_catches", sessionCatches)
                put("casts", casts)
                put("hooks", hooks)
                put("misses", misses)
                put("catch_rate_pct", catchRatePct)
                put("photo_path", photoPath)
            }
            jsonlFile.appendText(rowObj.toString() + "\n")

            if (!csvFile.exists() || csvFile.length() == 0L) {
                csvFile.appendText(CSV_HEADER + "\n")
            }
            val csvEsc = { s: String ->
                if (s.contains(',') || s.contains('"') || s.contains('\n')) {
                    "\"${s.replace("\"", "\"\"")}\""
                } else s
            }
            val csvRow = listOf(
                timestamp, event, catchNum, rarity, reelSec,
                hourCatches, sessionCatches, casts, hooks, misses,
                catchRatePct, photoPath,
            ).joinToString(",", transform = csvEsc)
            csvFile.appendText(csvRow + "\n")
        } catch (e: Exception) {
            logError("Local log write error: ${e.message}")
        }
    }

    private fun pruneOldPhotos(maxKeep: Int) {
        if (!photosDir.exists()) return
        val files = photosDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("jpg", ignoreCase = true) }
            .sortedBy { it.lastModified() }
            .toList()
        val excess = files.size - maxKeep
        if (excess > 0) {
            files.take(excess).forEach { runCatching { it.delete() } }
        }
    }

    private fun logError(msg: String) {
        try {
            logsDir.mkdirs()
            errorLogFile.appendText("[${isoLocal(System.currentTimeMillis())}] $msg\n")
        } catch (_: Exception) {
        }
    }

    private fun fieldObj(name: String, value: String, inline: Boolean) = JSONObject().apply {
        put("name", name)
        put("value", value)
        put("inline", inline)
    }

    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    private fun hourLabel(ms: Long): String =
        SimpleDateFormat("HH:00", Locale.US).format(Date(ms))

    private fun hhmm(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))

    private fun dayFormat(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    private fun timeCompact(ms: Long): String =
        SimpleDateFormat("HHmmss", Locale.US).format(Date(ms))

    private fun isoLocal(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(ms))

    private fun isoUtc(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(ms))
}

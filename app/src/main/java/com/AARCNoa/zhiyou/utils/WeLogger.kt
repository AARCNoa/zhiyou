package com.AARCNoa.zhiyou.utils

import android.util.Log
import com.AARCNoa.zhiyou.BuildConfig
import com.AARCNoa.zhiyou.utils.fs.KnownPaths
import com.AARCNoa.zhiyou.utils.fs.createDirsSafe
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.div
import kotlin.math.min

object WeLogger {

    private const val TAG = BuildConfig.LOG_TAG

    private const val CHUNK_SIZE = 4000
    // A single verbose packet/database dump must not enqueue hundreds of thousands of chars.
    private const val MAX_CHUNKS = 16
    private const val MAX_LOG_FILE_BYTES = 4L * 1024 * 1024
    private const val MAX_RECORD_CHARS = 32_000
    private const val MAX_TOTAL_LOG_BYTES = 24L * 1024 * 1024
    private const val MAX_LOG_AGE_DAYS = 3L
    private const val QUEUE_CAPACITY = 2048
    private const val RESERVED_IMPORTANT_CAPACITY = 128
    private const val BATCH_SIZE = 64
    private const val FLUSH_TIMEOUT_MILLIS = 3000L

    /** 日志文件名不带模块品牌；旧版 `wcx-` 前缀仍被正则兼容，启动迁移会改名。 */
    private const val LOG_PREFIX = "log-"

    private val timestampFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val logFileRegex = Regex("""(?:wcx-|log-)(\d{4}-\d{2}-\d{2})(?:-\d{13}(?:-\d+)?)?\.log""")

    private sealed interface WriteTask {
        data class Record(
            val level: String,
            val tag: String?,
            val msg: String,
            val throwable: Throwable?,
            /**
             * 只存毫秒时间戳：日志调用遍布 hook / DB / 网络热路径，`LocalDateTime.now()`
             * 的对象分配与格式化不该由调用方付钱，放到写线程一次性转换即可。
             */
            val epochMillis: Long,
        ) : WriteTask

        class Flush(val completed: CountDownLatch) : WriteTask
        class Clear(val completed: CountDownLatch) : WriteTask
    }

    /**
     * A bounded queue keeps logging fire-and-forget even if storage is temporarily slow. A
     * dropped-record counter is emitted by the writer once it catches up, so loss is visible.
     */
    private val writeQueue = ArrayBlockingQueue<WriteTask>(QUEUE_CAPACITY, true)
    private val droppedRecords = AtomicLong()
    private val writerThread = Thread(::runWriter, "mm-io").apply {
        isDaemon = true
        start()
    }

    private var writer: BufferedWriter? = null
    private var currentLogDate: LocalDate? = null
    private var currentLogPath: java.nio.file.Path? = null
    private var currentLogBytes: Long = 0L

    // ========== File Logging Internals ==========

    private fun getOrRotateWriter(logDate: LocalDate): BufferedWriter? {
        if (writer != null && currentLogDate == logDate) return writer

        closeWriter()
        val logsDir = runCatching { KnownPaths.logsDir }.getOrNull() ?: return null

        pruneLogs(logsDir)
        val logPath = logsDir / "$LOG_PREFIX${dateFmt.format(logDate)}.log"
        return runCatching {
            BufferedWriter(
                OutputStreamWriter(
                    Files.newOutputStream(
                        logPath,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND,
                    ),
                    StandardCharsets.UTF_8,
                ),
            ).also {
                writer = it
                currentLogDate = logDate
                currentLogPath = logPath
                currentLogBytes = Files.size(logPath)
            }
        }.getOrNull()
    }

    private fun closeWriter() {
        writer?.runCatching { flush(); close() }
        writer = null
        currentLogDate = null
        currentLogPath = null
        currentLogBytes = 0L
    }

    private fun rotateCurrentLog() {
        val oldPath = currentLogPath
        val oldDate = currentLogDate
        closeWriter()
        if (oldPath != null && oldDate != null) {
            runCatching {
                if (Files.exists(oldPath) && Files.size(oldPath) > 0L) {
                    val dir = oldPath.parent
                    var rotated = dir.resolve("$LOG_PREFIX${dateFmt.format(oldDate)}-${System.currentTimeMillis()}.log")
                    var suffix = 1
                    while (Files.exists(rotated)) {
                        rotated = dir.resolve("$LOG_PREFIX${dateFmt.format(oldDate)}-${System.currentTimeMillis()}-$suffix.log")
                        suffix++
                    }
                    Files.move(oldPath, rotated, StandardCopyOption.REPLACE_EXISTING)
                }
            }.onFailure { Log.w(TAG, "failed to rotate run log", it) }
            runCatching { pruneLogs(oldPath.parent) }
        }
    }

    private fun pruneLogs(logsDir: java.nio.file.Path) {
        runCatching {
            val thresholdDate = LocalDate.now().minusDays(MAX_LOG_AGE_DAYS)
            val files = logsDir.toFile().listFiles()
                ?.filter { it.isFile && logFileRegex.matches(it.name) }
                ?.toMutableList()
                ?: return

            files.forEach { file ->
                val match = logFileRegex.matchEntire(file.name) ?: return@forEach
                val fileDate = runCatching { LocalDate.parse(match.groupValues[1], dateFmt) }.getOrNull()
                if (fileDate != null && fileDate.isBefore(thresholdDate)) {
                    file.delete()
                }
            }

            // Enforce a global disk budget as well as age-based retention. Oldest files go first.
            val remaining = logsDir.toFile().listFiles()
                ?.filter { it.isFile && logFileRegex.matches(it.name) }
                ?.sortedBy { it.lastModified() }
                ?: return
            var totalBytes = remaining.sumOf { it.length() }
            for (file in remaining) {
                if (totalBytes <= MAX_TOTAL_LOG_BYTES) break
                val length = file.length()
                if (file.delete()) totalBytes -= length
            }
        }
    }

    private fun clearRunLogsOnWriterThread() {
        closeWriter()
        droppedRecords.set(0L)
        val dir = logsDir ?: return
        runCatching {
            dir.toFile().listFiles()?.filter { it.isFile && logFileRegex.matches(it.name) }?.forEach { it.delete() }
        }
    }

    private fun runWriter() {
        val batch = ArrayList<WriteTask>(BATCH_SIZE)

        while (!Thread.currentThread().isInterrupted) {
            val first = try {
                writeQueue.take()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            batch += first
            writeQueue.drainTo(batch, BATCH_SIZE - 1)

            var hasWrites = false
            batch.forEach { task ->
                when (task) {
                    is WriteTask.Record -> {
                        writeDroppedNotice(task.epochMillis)
                        val written = writeRecord(task)
                        hasWrites = written || hasWrites
                        if (written && (task.level == "E" || task.level == "W" || task.level == "A")) {
                            flushWriter()
                            hasWrites = false
                        }
                    }

                    is WriteTask.Flush -> {
                        try {
                            writeDroppedNotice(System.currentTimeMillis())
                            flushWriter()
                        } finally {
                            task.completed.countDown()
                        }
                        hasWrites = false
                    }

                    is WriteTask.Clear -> {
                        try {
                            clearRunLogsOnWriterThread()
                        } finally {
                            task.completed.countDown()
                        }
                        hasWrites = false
                    }
                }
            }

            if (hasWrites) flushWriter()
            batch.clear()
        }
    }

    private fun writeRecord(record: WriteTask.Record): Boolean {
        val time = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(record.epochMillis),
            java.time.ZoneId.systemDefault(),
        )
        var w = getOrRotateWriter(time.toLocalDate()) ?: return false
        return runCatching {
            // 落盘前统一脱敏（tag / 正文 / 异常堆栈）。logcat 在 emit / logChunked 里已按原文输出；
            // 所有记录（含 logChunked 拆出来的分片）都只经 writeRecord 写文件，所以放这一处即可。
            // 路径、轮转、队列都不变；脱敏失败时 LogSanitizer 原样返回，不影响落盘。
            val fileTag = record.tag?.let { sanitizeForFile(it) }
            val fileMsg = sanitizeForFile(record.msg)
            val fileStack = record.throwable?.let { sanitizeForFile(Log.getStackTraceString(it)) }
            val text = buildString {
                append(timestampFmt.format(time))
                append(' ')
                append(record.level)
                append('/')
                append(TAG)
                append(' ')
                append(fileTag)
                append(": ")
                append(fileMsg)
                if (fileStack != null) {
                    append('\n')
                    append(fileStack)
                }
            }
            // Bound a single record too: stack traces or generated payloads can otherwise be huge.
            val boundedText = if (text.length > MAX_RECORD_CHARS) {
                text.take(MAX_RECORD_CHARS) + "\n[log record truncated at $MAX_RECORD_CHARS characters]"
            } else text
            val bytesToWrite = boundedText.toByteArray(StandardCharsets.UTF_8).size.toLong() + 1L

            if (currentLogBytes > 0L && currentLogBytes + bytesToWrite > MAX_LOG_FILE_BYTES) {
                rotateCurrentLog()
                w = getOrRotateWriter(time.toLocalDate()) ?: return false
            }
            w.write(boundedText)
            w.write('\n'.code)
            currentLogBytes += bytesToWrite
            true
        }.getOrElse {
            Log.e(TAG, "failed to write log file", it)
            false
        }
    }

    private fun writeDroppedNotice(epochMillis: Long) {
        val count = droppedRecords.getAndSet(0)
        if (count == 0L) return

        writeRecord(
            WriteTask.Record(
                level = "W",
                tag = "WeLogger",
                msg = "dropped $count log record(s) because the async queue was full or reserved for important logs",
                throwable = null,
                epochMillis = epochMillis,
            )
        )
    }

    /** 脱敏是尽力而为：任何失败（含首次类初始化异常）都退回原文，不能让日志写不进去。 */
    private fun sanitizeForFile(text: String): String =
        try {
            LogSanitizer.sanitize(text)
        } catch (_: Throwable) {
            text
        }

    private fun flushWriter() {
        writer?.runCatching { flush() }
    }

    private fun enqueue(record: WriteTask.Record) {
        // Keep verbose diagnostics in logcat, but avoid persisting high-volume D/V traffic in
        // release builds. INFO/WARN/ERROR remain available in the in-app log viewer.
        if (record.level == "V" || (record.level == "D" && !BuildConfig.DEBUG)) return
        val isImportant = record.level == "E" || record.level == "W" || record.level == "A"
        val hasRoom = isImportant || writeQueue.remainingCapacity() > RESERVED_IMPORTANT_CAPACITY
        if (!hasRoom || !writeQueue.offer(record)) {
            droppedRecords.incrementAndGet()
        }
    }

    /**
     * Wait for all records currently queued, then flush the active writer. This is intentionally
     * blocking because it is used at explicit synchronization points such as crash handling and
     * before the log viewer reads the current file; normal log calls never wait for the writer.
     */
    fun flush() {
        if (Thread.currentThread() === writerThread) {
            writeDroppedNotice(System.currentTimeMillis())
            flushWriter()
            return
        }

        val completed = CountDownLatch(1)
        val barrier = WriteTask.Flush(completed)
        val enqueued = try {
            writeQueue.offer(barrier, FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!enqueued) {
            Log.w(TAG, "timed out while enqueueing log flush barrier")
            return
        }

        val finished = try {
            completed.await(FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            Log.w(TAG, "timed out while flushing log queue")
        }
    }

    // ========== File Logging: public accessors (for the log viewer UI) ==========

    /** The directory run logs are written to (`moduleData/logs`), created on first access. */
    val logsDir: java.nio.file.Path?
        get() = runCatching { KnownPaths.logsDir }.getOrNull()

    /**
     * All run-log segments (current daily file plus rotated size-limited segments), newest first.
     * Flushes the active writer first so the current file reflects recent entries before reading.
     */
    val allLogFiles: List<java.nio.file.Path>
        get() {
            flush()
            val dir = logsDir ?: return emptyList()
            return runCatching {
                dir.toFile().listFiles()
                    ?.filter { it.isFile && logFileRegex.matches(it.name) }
                    ?.sortedByDescending { it.lastModified() }
                    ?.map { it.toPath() }
                    ?: emptyList()
            }.getOrDefault(emptyList())
        }

    /** Clears run logs on the writer thread so the open file handle cannot keep writing to a deleted file. */
    fun clearRunLogs() {
        if (Thread.currentThread() === writerThread) {
            clearRunLogsOnWriterThread()
            return
        }
        val completed = CountDownLatch(1)
        val enqueued = try {
            writeQueue.offer(WriteTask.Clear(completed), FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!enqueued) {
            Log.w(TAG, "timed out while enqueueing run-log clear request")
            return
        }
        try {
            if (!completed.await(FLUSH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "timed out while clearing run logs")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ========== 落点：logcat + 文件队列 ==========

    /**
     * 所有级别的唯一落点。
     *
     * `Log.e/w/i/d(tag, msg, t)` 的 logcat 输出等于 `msg + '\n' + Log.getStackTraceString(t)`，
     * 所以这里统一用 `Log.println`，5 个级别不必各写一遍「有无 throwable」的分支。
     * D/V 只保留在 debug 包：release 下连 logcat 都不打，避免热路径上的同步写 logd 拖慢 UI。
     */
    private fun emit(priority: Int, level: String, tag: String?, msg: String, t: Throwable?) {
        if (priority <= Log.DEBUG && !BuildConfig.DEBUG) return
        val text = if (t == null) "$tag: $msg" else "$tag: $msg\n${Log.getStackTraceString(t)}"
        Log.println(priority, TAG, text)
        enqueue(WriteTask.Record(level, tag, msg, t, System.currentTimeMillis()))
    }

    fun e(tag: String?, msg: String) = emit(Log.ERROR, "E", tag, msg, null)
    fun w(tag: String?, msg: String) = emit(Log.WARN, "W", tag, msg, null)
    fun i(tag: String?, msg: String) = emit(Log.INFO, "I", tag, msg, null)
    fun d(tag: String?, msg: String) = emit(Log.DEBUG, "D", tag, msg, null)
    fun v(tag: String?, msg: String) = emit(Log.VERBOSE, "V", tag, msg, null)

    fun e(tag: String?, msg: String, e: Throwable) = emit(Log.ERROR, "E", tag, msg, e)
    fun w(tag: String?, msg: String, e: Throwable) = emit(Log.WARN, "W", tag, msg, e)
    fun i(tag: String?, msg: String, e: Throwable) = emit(Log.INFO, "I", tag, msg, e)
    fun d(tag: String?, msg: String, e: Throwable) = emit(Log.DEBUG, "D", tag, msg, e)
    fun v(tag: String?, msg: String, e: Throwable) = emit(Log.VERBOSE, "V", tag, msg, e)

    // ========== Stack Trace ==========

    val currentStackTrace: String
        get() {
            return Thread.currentThread().stackTrace
                .drop(2) // drop getStackTrace + this function
                .joinToString(separator = "\n") { element ->
                    "at ${element.className}.${element.methodName}(${element.fileName}:${element.lineNumber})"
                }
        }

    // ========== Chunked ==========

    fun logChunked(priority: Int, tag: String, msg: String) {
        if (msg.length <= CHUNK_SIZE) {
            Log.println(priority, TAG, "$tag: $msg")
            enqueue(WriteTask.Record(priority.toPriorityChar(), tag, msg, null, System.currentTimeMillis()))
            return
        }

        val len = msg.length
        val chunkCount = (len + CHUNK_SIZE - 1) / CHUNK_SIZE
        if (chunkCount > MAX_CHUNKS) {
            val head = msg.substring(0, CHUNK_SIZE)
            val headMsg = "[chunked] too long ($len chars, $chunkCount chunks). head:\n$head"
            val truncMsg = "[chunked] truncated. consider writing to file for full dump."
            Log.println(priority, TAG, "$tag: $headMsg")
            Log.println(priority, TAG, "$tag: $truncMsg")
            val timestamp = System.currentTimeMillis()
            enqueue(WriteTask.Record(priority.toPriorityChar(), tag, headMsg, null, timestamp))
            enqueue(WriteTask.Record(priority.toPriorityChar(), tag, truncMsg, null, timestamp))
            return
        }

        var i = 0
        var part = 1
        val timestamp = System.currentTimeMillis()
        while (i < len) {
            val end = min(i + CHUNK_SIZE, len)
            val chunk = msg.substring(i, end)
            val partMsg = "[part $part/$chunkCount] $chunk"
            Log.println(priority, TAG, "$tag: $partMsg")
            enqueue(WriteTask.Record(priority.toPriorityChar(), tag, partMsg, null, timestamp))
            i += CHUNK_SIZE
            part++
        }
    }

    fun logChunkedI(tag: String, msg: String) = logChunked(Log.INFO, tag, msg)
    fun logChunkedD(tag: String, msg: String) = logChunked(Log.DEBUG, tag, msg)

    // ========== Helpers ==========

    private fun Int.toPriorityChar(): String = when (this) {
        Log.VERBOSE -> "V"
        Log.DEBUG -> "D"
        Log.INFO -> "I"
        Log.WARN -> "W"
        Log.ERROR -> "E"
        Log.ASSERT -> "A"
        else -> "?"
    }

    // ========== Diagnostics: compact digest for the in-app cards ==========

    /** 单条问题记录（W/E/A 级日志 + 其后续行，如堆栈）。 */
    data class LogProblem(val level: String, val header: String, val detail: List<String>)

    /** 运行日志的精简摘要，供三个诊断页展示与一键复制。 */
    data class LogDigest(
        val fileName: String?,
        val fileSizeText: String,
        val totalRecords: Int,
        val errorCount: Int,
        val warnCount: Int,
        val droppedCount: Long,
        val problems: List<LogProblem>,
    ) {
        /** 结构化、可分享的精简文本（问题优先，控制每条堆栈行数）。 */
        fun toShareText(): String = buildString {
            appendLine("【知友 运行日志摘要】")
            appendLine("文件：${fileName ?: "无"}（$fileSizeText）")
            appendLine("记录：$totalRecords 条 ｜ 错误 $errorCount ｜ 警告 $warnCount" +
                if (droppedCount > 0L) " ｜ 队列丢弃 $droppedCount" else "")
            if (problems.isEmpty()) {
                append("问题：无（未见错误或警告）")
            } else {
                appendLine("问题（最近 ${problems.size} 条，新→旧）：")
                problems.forEach { p ->
                    appendLine("· ${p.header}")
                    p.detail.take(8).forEach { detail -> appendLine("    $detail") }
                }
            }
        }
    }

    private const val TAIL_READ_BYTES = 256 * 1024L
    private val recordHeadRegex = Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} [VDIWEA]/""")
    private val recordLevelRegex = Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} ([VDIWEA])/""")

    /**
     * 收集最近日志的精简摘要（问题列表 + 计数）。
     *
     * 只读取文件尾部固定字节数，避免把整份日志（可能数 MB）读进内存；随后按行首时间戳
     * 切分成记录，仅保留 W/E/A 级，供诊断页展示与「复制问题摘要」使用。
     */
    fun digest(maxProblems: Int = 40): LogDigest {
        flush()
        val file = allLogFiles.firstOrNull()
            ?: return LogDigest(null, "0 B", 0, 0, 0, droppedRecords.get(), emptyList())
        val bytes = runCatching { Files.size(file) }.getOrDefault(0L)
        val records = splitRecords(readTail(file, TAIL_READ_BYTES))
        var errors = 0
        var warns = 0
        val problems = ArrayList<LogProblem>()
        records.forEach { rec ->
            when (recordLevelRegex.find(rec.first())?.groupValues?.get(1)) {
                "E", "A" -> {
                    errors++
                    problems += LogProblem("E", rec.first(), rec.drop(1))
                }
                "W" -> {
                    warns++
                    problems += LogProblem("W", rec.first(), rec.drop(1))
                }
            }
        }
        return LogDigest(
            fileName = file.fileName.toString(),
            fileSizeText = formatBytes(bytes),
            totalRecords = records.size,
            errorCount = errors,
            warnCount = warns,
            droppedCount = droppedRecords.get(),
            problems = problems.takeLast(maxProblems).asReversed(),
        )
    }

    /** 最近 [maxLines] 行原始日志（当前日志文件，按时间正序）。 */
    fun readRecentLines(maxLines: Int = 300): Pair<String?, List<String>> {
        flush()
        val file = allLogFiles.firstOrNull() ?: return null to emptyList()
        return file.fileName.toString() to readTail(file, TAIL_READ_BYTES).split('\n').takeLast(maxLines)
    }

    private fun readTail(file: java.nio.file.Path, maxBytes: Long): String = runCatching {
        val size = Files.size(file)
        val start = maxOf(0L, size - maxBytes)
        val text = Files.newByteChannel(file, StandardOpenOption.READ).use { channel ->
            channel.position(start)
            val buf = java.nio.ByteBuffer.allocate((size - start).toInt())
            while (buf.hasRemaining() && channel.read(buf) > 0) {
                // 读满缓冲区为止
            }
            String(buf.array(), 0, buf.position(), StandardCharsets.UTF_8)
        }
        // 从文件中部截断时，丢掉首个不完整的行
        if (start > 0L) text.substringAfter('\n', "") else text
    }.getOrDefault("")

    private fun splitRecords(text: String): List<List<String>> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<List<String>>()
        var current = ArrayList<String>()
        for (line in text.split('\n')) {
            val isHead = recordHeadRegex.containsMatchIn(line)
            if (isHead) {
                if (current.isNotEmpty()) out += current
                current = ArrayList()
            }
            if (isHead || current.isNotEmpty()) current += line
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    private fun formatBytes(bytes: Long): String =
        if (bytes >= 1024L) "${bytes / 1024L} KB" else "$bytes B"
}

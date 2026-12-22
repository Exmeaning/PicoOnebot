package pico.onebot.msg

import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.Performance
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * OneBot 的 `message_id` 是 int32,NT 的消息标识是 `msgId`(u64)+ `msgSeq` + 会话。
 * 这里维护双向映射并按登录账号 (`selfUin`) 分文件落盘,重启后 `delete_msg` / `get_msg` / reply
 * 仍能回溯,同时避免多账号切换时串号污染。
 */
object MsgIdStore {

    class Entry(
        val messageId: Int,
        val msgId: Long,
        val msgSeq: Long,
        val chatType: Int,
        val peerUid: String,
        val senderUin: Long,
        val time: Long,
        /** msgSeq 是否已由服务端确认（发送时的占位 seq 不能用于回应等按 seq 定位的操作）。 */
        val seqConfirmed: Boolean = true
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("message_id", messageId)
            .put("msg_id", msgId)
            .put("msg_seq", msgSeq)
            .put("chat_type", chatType)
            .put("peer_uid", peerUid)
            .put("sender_uin", senderUin)
            .put("time", time)
            .put("seq_confirmed", seqConfirmed)
    }

    private class SaveSnap(
        val targetFile: File,
        val rev: Long,
        val curCounter: Int,
        val entries: List<Entry>,
        val baseId: String? = null,
        val stagingId: String? = null
    )

    private const val CAP = 10000

    /**
     * 有脏数据时最迟多久落一次盘。以前只在攒满 50 条或 JVM 关闭钩子里落盘,而容器里重启 QQ 用的是
     * `am force-stop`(SIGKILL),钩子根本不跑 —— 生产上磁盘 counter 落后实际已发号 24 个。
     * 时间维度兜底后,强杀最多丢这么几秒内的映射。
     */
    private const val FLUSH_DELAY_MS = 5_000L
    private const val LEGACY_FILE_NAME = "msgid.json"
    private const val LEGACY_MIGRATED_NAME = "msgid.json.migrated"

    private val byMessageId = LinkedHashMap<Int, Entry>(256, 0.75f, false)
    private val byMsgId = HashMap<Long, Entry>()

    /**
     * (chatType, peerUid, msgSeq) → Entry。回复引用只稳定给得出 seq,
     * msgId 在跨设备同步的记录里未必对得上,所以需要第二条查找路径。
     */
    private data class SeqKey(val chatType: Int, val peerUid: String, val msgSeq: Long)
    private val bySeq = HashMap<SeqKey, Entry>()

    // 每次原子覆盖一份相对同一快照的累积增量。保留上限小于预留号段，
    // 降级旧版本时至多看不到最近的增量，不会立即复用这些消息号。
    private const val DELTA_LIMIT = 128
    private var baseId: String? = null
    private val changes = LinkedHashMap<Int, Entry>()
    private val fullWrites = java.util.concurrent.atomic.AtomicLong()
    private val deltaWrites = java.util.concurrent.atomic.AtomicLong()
    private val writtenBytes = java.util.concurrent.atomic.AtomicLong()
    private val writeErrors = java.util.concurrent.atomic.AtomicLong()

    fun stats(): JSONObject = JSONObject()
        .put("size", size())
        .put("resumed", synchronized(this) { resumed })
        .put("full_writes", fullWrites.get())
        .put("delta_writes", deltaWrites.get())
        .put("written_bytes", writtenBytes.get())
        .put("write_errors", writeErrors.get())

    private var resumed = 0L
    private var activeUin = 0L
    private var counter = 1
    private var dirty = 0
    private var revision = 0L
    private var saveRunning = false
    private var resaveNeeded = false
    private var flushScheduled = false
    @Volatile
    private var file: File? = null
    private val saveLock = Any()
    private val lastWrittenRevByPath = HashMap<String, Long>()
    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pico-msgid-io").apply { isDaemon = true }
    }

    private fun accountFile(uin: Long): File = File(Config.dataDir, "msgid-$uin.json")
    private fun legacyFile(): File = File(Config.dataDir, LEGACY_FILE_NAME)

    fun load() {
        val uin = KernelGate.selfUin()
        if (uin > 0L) {
            switchAccount(uin)
        }
    }

    /**
     * 切换或绑定当前登录账号的消息 ID 持久化命名空间 (`msgid-<uin>.json`)。
     * 若新账号文件尚未存在但存在旧版 `msgid.json`，执行一次性兼容加载并迁移，
     * 避免后续切换至其他账号时重复导入旧账号记录。
     */
    fun switchAccount(uin: Long, expectedEpoch: Long? = null) {
        if (synchronized(this) { activeUin == uin && file != null }) return
        synchronized(saveLock) { switchLocked(uin, expectedEpoch) }
    }

    private fun switchLocked(uin: Long, expectedEpoch: Long?) {
        if (uin <= 0L) return
        if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
        val prevSnap: SaveSnap? = synchronized(this) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            if (activeUin == uin && file != null) return
            val snap = captureDirtySnapLocked()
            clearMemoryLocked()
            activeUin = 0L
            file = null
            snap
        }
        if (prevSnap != null) {
            writeSnapshot(prevSnap)
        }
        if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return

        val acctFile = accountFile(uin)
        val legacy = legacyFile()
        val sourceFile = when {
            acctFile.isFile -> acctFile
            legacy.isFile -> legacy
            else -> null
        }
        val fromLegacy = (sourceFile != null && sourceFile == legacy)
        // 定时落盘可能正在 io 线程上写同一个文件(onSessionLost 时 dirty 已被它清零,不会在这里排队);
        // 拿 saveLock 等它写完再读,否则读到 rename 之前的旧文件,最近几秒的映射就永久丢了。
        val parsed = sourceFile?.let { readEntriesFromFile(it, uin) }

        val migratedSnap: SaveSnap? = synchronized(this) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            if (activeUin == uin && file != null) return
            clearMemoryLocked()
            activeUin = uin
            file = acctFile
            if (parsed != null) {
                if (parsed.reserved) {
                    for (e in parsed.entries) put(e, bumpCounter = false, seqIfAbsent = !e.seqConfirmed)
                    // 计数器以文件里记的(已含预留段的)值为准,不让旧条目把它拉回去:
                    // 回绕后条目号可能比计数器大,按条目推进会重新落进"可能已发出但没落盘"的那一段。
                    // 与现存条目撞号由 nextId 跳过。
                    counter = parsed.counter
                    // 续写必须保留所有已落盘的增量，包括对快照中旧序号的修正。
                    if (!fromLegacy && parsed.checkpoint != null) {
                        baseId = parsed.checkpoint
                        for (e in parsed.pending) changes[e.messageId] = e
                        resumed++
                    }
                } else {
                    // 旧版本写的文件没有预留段:照旧按条目推进,再补跳一段,
                    // 升级后第一次启动也不会复用旧版本强杀前发出、但没来得及落盘的号。
                    counter = parsed.counter
                    for (e in parsed.entries) put(e, seqIfAbsent = !e.seqConfirmed)
                    counter = MsgIdCounter.advance(counter, MsgIdCounter.RESERVE)
                }
            }
            revision++
            if (fromLegacy && byMessageId.isNotEmpty()) {
                SaveSnap(acctFile, revision, counter, ArrayList(byMessageId.values))
            } else {
                null
            }
        }

        if (sourceFile != null) {
            PicoLog.i(
                "msgid store loaded for uin=$uin: ${size()} entries" +
                    (if (fromLegacy) " (migrated from $LEGACY_FILE_NAME)" else "")
            )
        }

        if (fromLegacy) {
            val persisted = if (migratedSnap != null) writeSnapshot(migratedSnap) else true
            if (persisted) {
                val backup = File(Config.dataDir, LEGACY_MIGRATED_NAME)
                if (!legacy.renameTo(backup)) {
                    PicoLog.w("msgid legacy file rename failed: " + legacy.absolutePath)
                }
            }
        }
    }

    /** 切号/会话丢失时先将当前账号脏数据落盘，再清空内存映射，防止跨账号串号查询。 */
    fun onSessionLost(): Unit = synchronized(saveLock) {
        val snap: SaveSnap? = synchronized(this) {
            val pending = captureDirtySnapLocked()
            clearMemoryLocked()
            activeUin = 0L
            file = null
            pending
        }
        if (snap != null) {
            writeSnapshot(snap)
        }
    }

    private fun clearMemoryLocked() {
        changes.clear()
        baseId = null
        byMessageId.clear()
        byMsgId.clear()
        bySeq.clear()
        counter = 1
        dirty = 0
        resaveNeeded = false
    }

    private fun captureDirtySnapLocked(): SaveSnap? {
        val target = file ?: return null
        if (dirty <= 0 && !resaveNeeded && changes.isEmpty()) return null
        resaveNeeded = false
        dirty = 0
        return SaveSnap(target, revision, counter, ArrayList(byMessageId.values))
    }

    /** @param reserved 文件是新格式,counter 已含落盘时的预留段 */
    internal class LoadedFile(
        val counter: Int, val reserved: Boolean, val entries: List<Entry>,
        val checkpoint: String? = null, val pending: List<Entry> = emptyList()
    )

    private fun reusable(root: JSONObject, parsed: LoadedFile, limit: Int): Boolean {
        val rows = root.optJSONArray("entries") ?: return false
        if (root.optInt("reserve") != MsgIdCounter.RESERVE || root.optInt("counter") <= 0 ||
            parsed.entries.size != rows.length() || rows.length() > limit) return false
        val ids = HashSet<Int>()
        for (i in parsed.entries.indices) {
            val row = rows.getJSONObject(i)
            if (!ids.add(parsed.entries[i].messageId) || row.opt("seq_confirmed") !is Boolean ||
                row.opt("peer_uid") !is String || row.opt("msg_id") !is Number ||
                row.opt("msg_seq") !is Number || row.opt("chat_type") !is Number ||
                row.opt("sender_uin") !is Number || row.opt("time") !is Number) return false
        }
        return true
    }

    private fun deltaFile(f: File) = File(f.parentFile, f.name + ".delta")

    internal fun readEntriesFromFile(f: File, activeUin: Long): LoadedFile? {
        if (!f.isFile) return null
        return try {
            val root = JSONObject(f.readText())
            val full = parseEntries(root, activeUin)
            val id = root.optString("checkpoint", "")
            val delta = deltaFile(f)
            if (id.isEmpty()) return full
            val canResume = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
                reusable(root, full, CAP)
            if (!delta.isFile) {
                if (!canResume || delta.exists()) return full
                return LoadedFile(full.counter, true, full.entries, id)
            }
            try {
                val patch = JSONObject(delta.readText())
                if (id != patch.optString("checkpoint") || !patch.has("reserve")) return full
                val diff = parseEntries(patch, activeUin)
                if (diff.entries.size !in 1..DELTA_LIMIT || !patch.has("counter")) return full
                val merged = LinkedHashMap<Int, Entry>()
                for (e in full.entries) merged[e.messageId] = e
                for (e in diff.entries) merged[e.messageId] = e
                val it = merged.entries.iterator()
                while (merged.size > CAP) {
                    it.next()
                    it.remove()
                }
                if (canResume && reusable(patch, diff, DELTA_LIMIT)) {
                    LoadedFile(diff.counter, true, ArrayList(merged.values), id, diff.entries)
                } else {
                    LoadedFile(diff.counter, true, ArrayList(merged.values))
                }
            } catch (e: Exception) {
                PicoLog.w("msgid delta load failed, using checkpoint", e)
                full
            }
        } catch (t: Throwable) {
            PicoLog.w("msgid store load failed (" + f.name + ")", t)
            null
        }
    }

    private fun parseEntries(root: JSONObject, activeUin: Long): LoadedFile {
        val savedCounter = root.optInt("counter", 1).coerceAtLeast(1)
        val arr = root.optJSONArray("entries") ?: JSONArray()
        val list = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val messageId = o.optInt("message_id", 0)
            if (messageId <= 0) continue
            val peerUid = if (o.isNull("peer_uid")) "" else o.optString("peer_uid", "")
            val senderUin = o.optLong("sender_uin")
            val msgSeq = o.optLong("msg_seq")
            val seqConfirmed = if (o.has("seq_confirmed")) {
                o.optBoolean("seq_confirmed", false)
            } else {
                // 旧快照没有确认标记：入站消息带的是真 seq；自发消息可能是
                // sendStatus=2 之前的占位值，升级后先视为未确认，等 get_msg /
                // 历史返回成功记录时再 updateSeq。
                msgSeq != 0L && senderUin != 0L && senderUin != activeUin
            }
            list.add(
                Entry(
                    messageId,
                    o.optLong("msg_id"),
                    msgSeq,
                    o.optInt("chat_type"),
                    peerUid,
                    senderUin,
                    o.optLong("time"),
                    seqConfirmed
                )
            )
        }
        return LoadedFile(savedCounter, root.has("reserve"), list)
    }

    /**
     * [seqUnconfirmed]=true 表示 msgSeq 是发送时的占位值(服务端还没分配,连发几条会共用同一个,
     * 还可能恰好等于更早某条消息的真 seq)。占位值只在 bySeq 里该键空着时才占位,不覆盖已有映射 ——
     * 否则那条更早消息的 seq 反查(回复解析等)会被抢走;真 seq 之后由 [updateSeq] 补写。
     */
    @Synchronized
    fun assign(
        msgId: Long,
        msgSeq: Long,
        chatType: Int,
        peerUid: String,
        senderUin: Long,
        time: Long,
        seqUnconfirmed: Boolean = false
    ): Entry = assignLocked(msgId, msgSeq, chatType, peerUid, senderUin, time, seqUnconfirmed)

    /**
     * 发送或解码消息时在 MsgIdStore 的锁内校验账号代际，旧账号的迟到记录
     * 不写缓存。与 [onSessionLost]/[switchAccount] 的清空互斥；不在这里等任何内核回调。
     */
    @Synchronized
    fun assignForEpoch(
        msgId: Long,
        msgSeq: Long,
        chatType: Int,
        peerUid: String,
        senderUin: Long,
        time: Long,
        seqUnconfirmed: Boolean = false,
        expectedEpoch: Long
    ): Entry? {
        if (!KernelGate.isEpochCurrent(expectedEpoch)) return null
        return assignLocked(msgId, msgSeq, chatType, peerUid, senderUin, time, seqUnconfirmed)
    }

    private fun assignLocked(
        msgId: Long,
        msgSeq: Long,
        chatType: Int,
        peerUid: String,
        senderUin: Long,
        time: Long,
        seqUnconfirmed: Boolean
    ): Entry {
        if (msgId != 0L) {
            byMsgId[msgId]?.let { existing ->
                val incomingConfirmed = !seqUnconfirmed && msgSeq != 0L
                val newSeq = when {
                    existing.msgSeq == 0L -> msgSeq
                    // 占位 seq 不能挡住服务端确认后的真 seq（即使两者恰好不同）。
                    !existing.seqConfirmed && incomingConfirmed -> msgSeq
                    else -> existing.msgSeq
                }
                val newChatType = if (existing.chatType == 0 && chatType != 0) chatType else existing.chatType
                val newPeerUid = if (existing.peerUid.isEmpty() && peerUid.isNotEmpty()) peerUid else existing.peerUid
                val newSenderUin = if (existing.senderUin == 0L && senderUin != 0L) senderUin else existing.senderUin
                val newTime = if (existing.time == 0L && time != 0L) time else existing.time
                val newConfirmed = existing.seqConfirmed || incomingConfirmed
                if (newSeq == existing.msgSeq &&
                    newChatType == existing.chatType &&
                    newPeerUid == existing.peerUid &&
                    newSenderUin == existing.senderUin &&
                    newTime == existing.time &&
                    newConfirmed == existing.seqConfirmed
                ) {
                    return existing
                }
                val updated = Entry(
                    existing.messageId,
                    existing.msgId,
                    newSeq,
                    newChatType,
                    newPeerUid,
                    newSenderUin,
                    newTime,
                    newConfirmed
                )
                byMessageId[updated.messageId] = updated
                byMsgId[updated.msgId] = updated
                if (existing.msgSeq != 0L) {
                    val oldSk = SeqKey(existing.chatType, existing.peerUid, existing.msgSeq)
                    if (bySeq[oldSk] === existing) bySeq.remove(oldSk)
                }
                if (updated.msgSeq != 0L) {
                    indexSeqLocked(updated, seqUnconfirmed)
                }
                markDirtyLocked(updated)
                return updated
            }
        }
        val e = Entry(
            nextId(), msgId, msgSeq, chatType, peerUid, senderUin, time,
            seqConfirmed = !seqUnconfirmed && msgSeq != 0L
        )
        put(e, seqIfAbsent = seqUnconfirmed)
        markDirtyLocked(e)
        return e
    }

    /**
     * 用服务端确认后的 msgSeq 覆盖已登记的 seq。
     *
     * 自己发的消息在 `onAddSendMsg` 时 seq 还是占位值(连续几条发送共用同一个),
     * 收到 sendStatus=2 的更新时直接修正 [bySeq]，无需等到下一次完整解码。
     */
    @Synchronized
    fun updateSeq(msgId: Long, msgSeq: Long, expectedEpoch: Long? = null): Boolean {
        if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return false
        if (msgId == 0L || msgSeq == 0L) return false
        val existing = byMsgId[msgId] ?: return false
        if (existing.msgSeq == msgSeq && existing.seqConfirmed) return false
        val updated = Entry(
            existing.messageId,
            existing.msgId,
            msgSeq,
            existing.chatType,
            existing.peerUid,
            existing.senderUin,
            existing.time,
            true
        )
        byMessageId[updated.messageId] = updated
        byMsgId[updated.msgId] = updated
        if (existing.msgSeq != 0L && existing.msgSeq != updated.msgSeq) {
            val oldSk = SeqKey(existing.chatType, existing.peerUid, existing.msgSeq)
            if (bySeq[oldSk] === existing) bySeq.remove(oldSk)
        }
        bySeq[SeqKey(updated.chatType, updated.peerUid, updated.msgSeq)] = updated
        markDirtyLocked(updated)
        return true
    }

    @Synchronized
    fun byMessageId(messageId: Int): Entry? = byMessageId[messageId]

    @Synchronized
    fun byMsgId(msgId: Long): Entry? = if (msgId == 0L) null else byMsgId[msgId]

    @Synchronized
    fun bySeq(chatType: Int, peerUid: String, msgSeq: Long): Entry? =
        if (msgSeq == 0L) null else bySeq[SeqKey(chatType, peerUid, msgSeq)]

    @Synchronized
    fun size(): Int = byMessageId.size

    private fun indexSeqLocked(e: Entry, ifAbsent: Boolean) {
        val sk = SeqKey(e.chatType, e.peerUid, e.msgSeq)
        if (ifAbsent) {
            val cur = bySeq[sk]
            if (cur != null && cur.msgId != e.msgId) return
        }
        bySeq[sk] = e
    }

    private fun put(e: Entry, bumpCounter: Boolean = true, seqIfAbsent: Boolean = false) {
        byMessageId[e.messageId] = e
        if (e.msgId != 0L) byMsgId[e.msgId] = e
        if (e.msgSeq != 0L) indexSeqLocked(e, seqIfAbsent)
        if (bumpCounter && e.messageId >= counter) counter = MsgIdCounter.next(e.messageId)
        while (byMessageId.size > CAP) {
            val it = byMessageId.entries.iterator()
            if (!it.hasNext()) break
            val oldest = it.next().value
            it.remove()
            if (oldest.msgId != 0L && byMsgId[oldest.msgId] === oldest) byMsgId.remove(oldest.msgId)
            if (oldest.msgSeq != 0L) {
                val sk = SeqKey(oldest.chatType, oldest.peerUid, oldest.msgSeq)
                if (bySeq[sk] === oldest) bySeq.remove(sk)
            }
        }
    }

    private fun nextId(): Int {
        while (byMessageId.containsKey(counter) || counter <= 0) {
            counter = MsgIdCounter.next(counter)
        }
        val id = counter
        counter = MsgIdCounter.next(counter)
        return id
    }

    private fun markDirtyLocked(entry: Entry) {
        revision++
        dirty++
        if (file == null) return
        if (baseId != null) {
            changes[entry.messageId] = entry
            if (changes.size > DELTA_LIMIT) {
                changes.clear()
                baseId = null
            }
        }
        if (dirty >= 50) {
            resaveNeeded = true
            startDrainLocked()
        } else if (!flushScheduled) {
            // 攒不满 50 条也要在几秒内落盘;同一时间只挂一个定时任务,不随消息量放大
            flushScheduled = true
            ioExecutor.schedule({ onFlushTimer() }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun startDrainLocked() {
        if (!saveRunning) {
            saveRunning = true
            ioExecutor.execute { drainSaves() }
        }
    }

    private fun onFlushTimer() {
        synchronized(this) {
            flushScheduled = false
            if (file == null || (dirty <= 0 && !resaveNeeded)) return
            // 正在写的那一轮 drainSaves 会在循环里看到 dirty>0 再写一次,不用另起
            if (saveRunning) return
            saveRunning = true
        }
        drainSaves()
    }

    private fun drainSaves() {
        // 先取 IO 锁再捕获快照，避免切号或显式 save 越过在途增量。
        while (true) {
            synchronized(saveLock) {
                val snap = synchronized(this) {
                    val target = file
                    if (target == null || (!resaveNeeded && dirty == 0)) {
                        saveRunning = false
                        return
                    }
                    resaveNeeded = false
                    dirty = 0
                    Performance.capture.measure { nextSave(target) }
                }
                if (!writeSnapshot(snap)) {
                    synchronized(this) {
                        baseId = null
                        changes.clear()
                        resaveNeeded = true
                        saveRunning = false
                        if (!flushScheduled) {
                            flushScheduled = true
                            ioExecutor.schedule({ onFlushTimer() }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
                        }
                    }
                    return
                }
            }
        }
    }

    private fun nextSave(target: File): SaveSnap {
        val id = baseId
        return if (id != null && changes.isNotEmpty()) {
            SaveSnap(target, revision, counter, ArrayList(changes.values), id)
        } else {
            // saveLock 串行化落盘。首次全量写入时即开始积累下一轮增量，
            // 写失败由 drainSaves 丢弃临时代号并重新全量保存。
            val staging = UUID.randomUUID().toString()
            changes.clear()
            baseId = staging
            SaveSnap(target, revision, counter, ArrayList(byMessageId.values), stagingId = staging)
        }
    }

    fun save() {
        synchronized(saveLock) {
            val snap = synchronized(this) {
                val target = file ?: return
                SaveSnap(target, revision, counter, ArrayList(byMessageId.values))
            }
            if (writeSnapshot(snap)) synchronized(this) {
                if (revision == snap.rev) {
                    dirty = 0
                    resaveNeeded = false
                }
            }
        }
    }

    internal fun writePayload(out: OutputStream, entries: List<Entry>, counter: Int, checkpoint: String? = null) {
        // 每轮最多一万条。复用字符块并直接写 UTF-8，避免同时保留 JSON 对象树、整份字符串和字节数组。
        // 只 flush，调用方还需在同一个文件描述符上执行 sync。
        val writer = out.writer(Charsets.UTF_8)
        val blockSize = if (entries.size < 32) 2048 else 16 * 1024
        val buf = StringBuilder(blockSize)
        val chars = CharArray(blockSize)
        fun drain() {
            var start = 0
            while (start < buf.length) {
                val end = minOf(start + chars.size, buf.length)
                buf.toCharArray(chars, 0, start, end)
                writer.write(chars, 0, end - start)
                start = end
            }
            buf.setLength(0)
        }
        // 保留旧格式的预留号段，强杀重启后不会复用还没落盘的号。
        buf.append('{')
        if (checkpoint != null) buf.append("\"checkpoint\":").append(JSONObject.quote(checkpoint)).append(',')
        buf.append("\"counter\":").append(MsgIdCounter.advance(counter, MsgIdCounter.RESERVE))
            .append(",\"reserve\":").append(MsgIdCounter.RESERVE).append(",\"entries\":[")
        for ((index, e) in entries.withIndex()) {
            if (index != 0) buf.append(',')
            buf.append("{\"message_id\":").append(e.messageId)
                .append(",\"msg_id\":").append(e.msgId)
                .append(",\"msg_seq\":").append(e.msgSeq)
                .append(",\"chat_type\":").append(e.chatType)
                .append(",\"peer_uid\":")
            // 常见的群号和 uid 无需额外的转义字符串。其余输入交给 JSON 库。
            if (e.peerUid.all { it in ' '..'~' && it != '"' && it != '\\' }) {
                buf.append('"').append(e.peerUid).append('"')
            } else {
                buf.append(JSONObject.quote(e.peerUid))
            }
            buf.append(",\"sender_uin\":").append(e.senderUin)
                .append(",\"time\":").append(e.time)
                .append(",\"seq_confirmed\":").append(e.seqConfirmed).append('}')
            if (buf.length >= chars.size - 256) drain()
        }
        buf.append("]}")
        drain()
        writer.flush()
    }

    private fun writeSnapshot(snap: SaveSnap): Boolean {
        Performance.saving = true
        val start = System.nanoTime()
        try {
            return persist(snap)
        } finally {
            val end = System.nanoTime()
            Performance.lastSaveEnd = end
            Performance.saving = false
            Performance.snapshot.record(end - start)
            (if (snap.baseId == null) Performance.full else Performance.delta).record(end - start)
        }
    }

    // 保留流式编码，按一次保存累计实际 write 调用的时间。
    internal class TimedOutput(private val out: OutputStream) : OutputStream() {
        var nanos = 0L
            private set
        override fun write(b: Int) {
            val start = System.nanoTime()
            out.write(b)
            nanos += System.nanoTime() - start
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            val start = System.nanoTime()
            out.write(b, off, len)
            nanos += System.nanoTime() - start
        }
        override fun flush() = out.flush()
    }

    private fun persist(snap: SaveSnap): Boolean {
        val full = snap.baseId == null
        val f = if (full) snap.targetFile else deltaFile(snap.targetFile)
        val path = snap.targetFile.absolutePath
        synchronized(saveLock) {
            val prevRev = lastWrittenRevByPath[path] ?: -1L
            if (snap.rev < prevRev) return true
            if (snap.stagingId == null && snap.rev == prevRev && f.isFile && (!full || !deltaFile(f).exists())) return true
            var tmp: File? = null
            try {
                val checkpoint = snap.baseId ?: snap.stagingId ?: UUID.randomUUID().toString()
                val parent = f.parentFile
                if (parent != null && !parent.isDirectory) parent.mkdirs()
                val tempFile = File.createTempFile(f.name + ".", ".tmp", parent)
                tmp = tempFile
                FileOutputStream(tempFile).use { fos ->
                    val timed = TimedOutput(fos)
                    val start = System.nanoTime()
                    writePayload(timed, snap.entries, snap.curCounter, checkpoint)
                    Performance.encode.record(System.nanoTime() - start - timed.nanos)
                    Performance.write.record(timed.nanos)
                    Performance.sync.measure { fos.fd.sync() }
                }
                if (!Performance.replace.measure { tempFile.renameTo(f) }) {
                    writeErrors.incrementAndGet()
                    PicoLog.w("msgid store atomic rename failed: " + f.absolutePath)
                    return false
                }
                writtenBytes.addAndGet(f.length())
                if (full) {
                    fullWrites.incrementAndGet()
                    // 先提交快照再删旧增量；被强杀时旧增量的 checkpoint 已经不匹配。
                    deltaFile(f).delete()
                    synchronized(this) {
                        if (file == f && snap.stagingId == null) {
                            changes.clear()
                            baseId = if (revision == snap.rev) checkpoint else null
                        }
                    }
                } else {
                    deltaWrites.incrementAndGet()
                }
                lastWrittenRevByPath[path] = snap.rev
                return true
            } catch (t: Throwable) {
                writeErrors.incrementAndGet()
                PicoLog.w("msgid store save failed", t)
                return false
            } finally {
                tmp?.delete()
            }
        }
    }
}

/**
 * message_id 计数器的纯算术,单独拎出来便于单测。message_id 是 int32 正数,范围 [1, Int.MAX_VALUE],
 * 到顶回绕到 1(0 和负数不发:上游普遍把 0 当"无效",负数在部分框架里会被当错误码)。
 */
internal object MsgIdCounter {

    /**
     * 落盘时在 counter 上预留的余量。只要两次成功落盘之间发出的号不超过它,强杀后就不会复用。
     * 定时落盘 5s 一次、攒满 50 条立即落,正常远到不了;int32 空间约 21 亿,每次重启多跳 1000 无所谓。
     */
    const val RESERVE = 1000

    fun next(c: Int): Int = if (c <= 0 || c >= Int.MAX_VALUE) 1 else c + 1

    /** c 往后跳 n 个号,越过 Int.MAX_VALUE 回绕到 [1, ...]。 */
    fun advance(c: Int, n: Int): Int {
        val base = if (c <= 0) 1L else c.toLong()
        val span = Int.MAX_VALUE.toLong() // 合法号的个数
        val v = (base - 1 + n.coerceAtLeast(0)) % span + 1
        return v.toInt()
    }
}

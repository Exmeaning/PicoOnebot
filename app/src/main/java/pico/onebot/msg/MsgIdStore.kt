package pico.onebot.msg

import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import java.io.File
import java.io.FileOutputStream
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
        val entries: List<Entry>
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
    private val bySeq = HashMap<String, Entry>()

    private fun seqKey(chatType: Int, peerUid: String, msgSeq: Long): String =
        chatType.toString() + ":" + peerUid + ":" + msgSeq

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
        val parsed = sourceFile?.let { synchronized(saveLock) { readEntriesFromFile(it, uin) } }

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
    fun onSessionLost() {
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
        byMessageId.clear()
        byMsgId.clear()
        bySeq.clear()
        counter = 1
        dirty = 0
        resaveNeeded = false
    }

    private fun captureDirtySnapLocked(): SaveSnap? {
        val target = file ?: return null
        if (dirty <= 0 && !resaveNeeded) return null
        resaveNeeded = false
        dirty = 0
        return SaveSnap(target, revision, counter, ArrayList(byMessageId.values))
    }

    /** @param reserved 文件是新格式,counter 已含落盘时的预留段 */
    private class LoadedFile(val counter: Int, val reserved: Boolean, val entries: List<Entry>)

    private fun readEntriesFromFile(f: File, activeUin: Long): LoadedFile? {
        if (!f.isFile) return null
        return try {
            val root = JSONObject(f.readText())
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
            LoadedFile(savedCounter, root.has("reserve"), list)
        } catch (t: Throwable) {
            PicoLog.w("msgid store load failed (${f.name})", t)
            null
        }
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
     * 解码历史/get_msg 时专用：在 MsgIdStore 的锁内再校验账号代际，旧账号的迟到记录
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
                    val oldSk = seqKey(existing.chatType, existing.peerUid, existing.msgSeq)
                    if (bySeq[oldSk] === existing) bySeq.remove(oldSk)
                }
                if (updated.msgSeq != 0L) {
                    indexSeqLocked(updated, seqUnconfirmed)
                }
                markDirtyLocked()
                return updated
            }
        }
        val e = Entry(
            nextId(), msgId, msgSeq, chatType, peerUid, senderUin, time,
            seqConfirmed = !seqUnconfirmed && msgSeq != 0L
        )
        put(e, seqIfAbsent = seqUnconfirmed)
        markDirtyLocked()
        return e
    }

    /**
     * 用服务端确认后的 msgSeq 覆盖已登记的 seq。
     *
     * 自己发的消息在 `onAddSendMsg` 时 seq 还是占位值(连续几条发送共用同一个),
     * 服务端分配的真 seq 要等 sendStatus=成功 的那次更新才带回来。[assign] 只补 0 值,
     * 不会纠正占位值 —— 结果别人回复机器人的消息时按真 seq 查 [bySeq] 查不到。
     * 只应在确认过的记录(sendStatus=2)上调用。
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
            if (msgSeq != 0L) msgSeq else existing.msgSeq,
            existing.chatType,
            existing.peerUid,
            existing.senderUin,
            existing.time,
            true
        )
        byMessageId[updated.messageId] = updated
        byMsgId[updated.msgId] = updated
        if (existing.msgSeq != 0L && existing.msgSeq != updated.msgSeq) {
            val oldSk = seqKey(existing.chatType, existing.peerUid, existing.msgSeq)
            if (bySeq[oldSk] === existing) bySeq.remove(oldSk)
        }
        bySeq[seqKey(updated.chatType, updated.peerUid, updated.msgSeq)] = updated
        markDirtyLocked()
        return true
    }

    @Synchronized
    fun byMessageId(messageId: Int): Entry? = byMessageId[messageId]

    @Synchronized
    fun byMsgId(msgId: Long): Entry? = if (msgId == 0L) null else byMsgId[msgId]

    @Synchronized
    fun bySeq(chatType: Int, peerUid: String, msgSeq: Long): Entry? =
        if (msgSeq == 0L) null else bySeq[seqKey(chatType, peerUid, msgSeq)]

    @Synchronized
    fun size(): Int = byMessageId.size

    private fun indexSeqLocked(e: Entry, ifAbsent: Boolean) {
        val sk = seqKey(e.chatType, e.peerUid, e.msgSeq)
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
                val sk = seqKey(oldest.chatType, oldest.peerUid, oldest.msgSeq)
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

    private fun markDirtyLocked() {
        revision++
        dirty++
        if (file == null) return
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
        var completedNormally = false
        try {
            while (true) {
                val snap: SaveSnap? = synchronized(this) {
                    val target = file
                    if (target == null || (!resaveNeeded && dirty == 0)) {
                        saveRunning = false
                        completedNormally = true
                        null
                    } else {
                        resaveNeeded = false
                        dirty = 0
                        SaveSnap(target, revision, counter, ArrayList(byMessageId.values))
                    }
                }
                if (snap == null) return
                writeSnapshot(snap)
            }
        } finally {
            if (!completedNormally) {
                synchronized(this) { saveRunning = false }
            }
        }
    }

    fun save() {
        val snap = synchronized(this) {
            val target = file ?: return
            resaveNeeded = false
            dirty = 0
            SaveSnap(target, revision, counter, ArrayList(byMessageId.values))
        }
        writeSnapshot(snap)
    }

    private fun writeSnapshot(snap: SaveSnap): Boolean {
        val f = snap.targetFile
        val path = f.absolutePath
        synchronized(saveLock) {
            val prevRev = lastWrittenRevByPath[path] ?: -1L
            if (snap.rev < prevRev) return true
            if (snap.rev == prevRev && f.isFile) return true
            var tmp: File? = null
            try {
                val arr = JSONArray()
                for (e in snap.entries) arr.put(e.toJson())
                // counter 写"当前值 + 预留段":两次落盘之间发出的号(定时落盘下最多几秒的量)
                // 都落在预留段里,强杀后从文件里的 counter 往后发,一定不会和重启前发出的号重复。
                // reserve 字段同时标记"这是已含预留段的新格式"。
                val payload = JSONObject()
                    .put("counter", MsgIdCounter.advance(snap.curCounter, MsgIdCounter.RESERVE))
                    .put("reserve", MsgIdCounter.RESERVE)
                    .put("entries", arr)
                    .toString()
                val parent = f.parentFile
                if (parent != null && !parent.isDirectory) parent.mkdirs()
                val tempFile = File.createTempFile(f.name + ".", ".tmp", parent)
                tmp = tempFile
                FileOutputStream(tempFile).use { fos ->
                    fos.write(payload.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Throwable) {
                    }
                }
                if (!tempFile.renameTo(f)) {
                    PicoLog.w("msgid store atomic rename failed: " + f.absolutePath)
                    return false
                }
                lastWrittenRevByPath[path] = snap.rev
                return true
            } catch (t: Throwable) {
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

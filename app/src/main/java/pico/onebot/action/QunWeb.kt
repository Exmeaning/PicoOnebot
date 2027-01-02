package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.kernel.KernelGate
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * QQ 群网页 CGI 的最小客户端。
 *
 * cookies 由账号运行时里的 TicketManager 和 ITicketRuntimeService 拼出来，不走
 * forceFetchClientKey（该接口在 watch QQ 上会 native crash）；bkn 则按网页标准
 * 从 skey 计算。当前包含 pan 群文件列表/搜索、群荣誉 Web API 等只读接口。
 */
internal object QunWeb {

    private const val MAX_JSON_CHARS = 4 * 1024 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val QQ_HOST_NAME = Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+qq\\.com$")

    data class Credentials(val cookies: String, val bkn: String, val pskey: String)

    internal fun isAllowedDomain(domain: String): Boolean =
        domain == "qq.com" || QQ_HOST_NAME.matches(domain)

    internal fun isQzoneDomain(domain: String): Boolean =
        domain == "qzone.qq.com" || domain.endsWith(".qzone.qq.com")

    fun credentials(domain: String, epoch: Long): Credentials {
        if (!isAllowedDomain(domain)) throw IllegalStateException("域名不允许")
        if (!KernelGate.isEpochCurrent(epoch)) throw IllegalStateException("会话已切换")
        val runtime = mqq.app.MobileQQ.sMobileQQ?.peekAppRuntime()
            ?: throw IllegalStateException("AppRuntime 未就绪")
        if (!runtime.isLogin) throw IllegalStateException("账号未登录")
        val manager = runtime.getManager(2) as? mqq.manager.TicketManager
            ?: throw IllegalStateException("拿不到 TicketManager")
        val selfUinValue = KernelGate.selfUin()
        if (selfUinValue <= 0L) throw IllegalStateException("当前账号 UIN 无效")
        val selfUin = selfUinValue.toString()
        val accounts = listOfNotNull(runtime.currentUin, runtime.account)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val account = accounts.firstOrNull { it == selfUin }
            ?: throw IllegalStateException("AppRuntime 当前账号与 KernelGate 不一致")
        val skey = runCatching { manager.getSkey(account) }.getOrNull().orEmpty()
        val realSkey = runCatching { manager.getRealSkey(account) }.getOrNull().orEmpty()
        if (!KernelGate.isEpochCurrent(epoch)) throw IllegalStateException("会话已切换")
        val chosen = skey.ifBlank { realSkey }
        val pskey = localPskey(runtime, account, domain)
        if (!KernelGate.isEpochCurrent(epoch)) throw IllegalStateException("会话已切换")
        if (chosen.isBlank() && pskey.isBlank()) throw IllegalStateException("skey 与 pskey 均为空")

        val jar = LinkedHashMap<String, String>()
        jar["uin"] = "o$account"
        jar["p_uin"] = "o$account"
        if (chosen.isNotBlank()) jar["skey"] = chosen
        if (pskey.isNotBlank()) jar["p_skey"] = pskey
        val bknKey = when {
            isQzoneDomain(domain) && pskey.isNotBlank() -> pskey
            chosen.isNotBlank() -> chosen
            pskey.isNotBlank() -> pskey
            else -> throw IllegalStateException("skey 为空，无法计算 bkn")
        }
        return Credentials(
            jar.entries.joinToString("; ") { "${it.key}=${it.value}" },
            bkn(bknKey),
            pskey
        )
    }

    /** 只读群文件列表；返回 OneBot 习惯的 `{files:[...], folders:[...]}`。 */
    fun groupFiles(groupId: Long, folderId: String, startIndex: Int, count: Int, epoch: Long): JSONObject {
        val credentials = credentials("qun.qq.com", epoch)
        val query = URLEncoder.encode(folderId, "UTF-8")
        val url = "https://pan.qun.qq.com/cgi-bin/group_file/get_file_list?" +
            "gc=$groupId&bkn=${credentials.bkn}&folder_id=$query" +
            "&start_index=$startIndex&cnt=$count&filter_code=0" +
            "&show_onlinedoc_folder=1&src=qpan"
        val json = httpGetJson(
            url,
            credentials.cookies,
            "https://pan.qun.qq.com/clt_filetab/groupShareClientNew.html?gid=$groupId"
        )
        val ec = json.optInt("ec", -1)
        if (ec != 0) {
            throw IllegalStateException("pan 群文件列表失败 ec=$ec: ${json.optString("em", "")}")
        }
        return mapGroupFiles(json.optJSONArray("file_list") ?: JSONArray())
    }

    /** 群文件搜索（Web 只读）；返回 files/total/is_end。 */
    fun searchGroupFiles(groupId: Long, keyword: String, count: Int, epoch: Long): JSONObject {
        val credentials = credentials("qun.qq.com", epoch)
        val keywordQuery = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://pan.qun.qq.com/cgi-bin/group_file/search_file?" +
            "key_word=$keywordQuery&search_type=0&app_id=4&count=$count&src=qpan" +
            "&gc=$groupId&bkn=${credentials.bkn}"
        val json = httpGetJson(
            url,
            credentials.cookies,
            "https://pan.qun.qq.com/clt_filetab/groupShareClientNew.html?gid=$groupId"
        )
        val ec = json.optInt("ec", -1)
        if (ec != 0) throw IllegalStateException("pan 群文件搜索失败 ec=$ec: ${json.optString("em", "")}")
        val mapped = mapGroupFiles(json.optJSONArray("file_list") ?: JSONArray())
        return JSONObject()
            .put("files", mapped.getJSONArray("files"))
            .put("total", json.optInt("total", 0))
            .put("is_end", json.optBoolean("is_end", true))
    }

    /**
     * 群荣誉 Web 实现（napcat get_group_honor_info 的 Web 路线）。
     *
     * qunapp/honor_get 返回当前龙王/快乐源泉/连续聊天荣誉；continuous_type
     * 2=群聊之火，3=群聊炽焰，5=冒尖小春笋。旧 honorlist 页面的
     * window.__INITIAL_STATE__ 已经不存在，因此不能直接照搬那套解析。
     */
    fun groupHonorInfo(groupId: Long, type: String, epoch: Long): JSONObject {
        val credentials = credentials("qun.qq.com", epoch)
        val referer = "https://qun.qq.com/interactive/qunhonor?gc=$groupId"
        val json = httpGetJson(
            "https://qun.qq.com/cgi-bin/qunapp/honor_get?gc=$groupId&bkn=${credentials.bkn}",
            credentials.cookies,
            referer
        )
        val code = if (json.has("retcode")) json.optInt("retcode", -1) else json.optInt("cgicode", -1)
        if (code != 0) throw IllegalStateException("qunapp/honor_get 失败 code=$code: ${json.optString("msg", "")}")
        val data = json.optJSONObject("data") ?: JSONObject()
        val names = if (honorNeedsNames(type, data)) groupMemberNames(groupId, credentials) else emptyMap()
        return buildHonorInfo(groupId, type, data, names)
    }

    internal fun honorTypeOf(type: String): String =
        type.trim().lowercase(Locale.ROOT).ifEmpty { "all" }

    /** 只有目标 type 确实存在 uin > 0 的荣誉项时才值得多发一次成员列表请求。 */
    internal fun honorNeedsNames(type: String, data: JSONObject): Boolean {
        val which = honorTypeOf(type)
        val all = which == "all"
        fun hasUin(raw: JSONObject?): Boolean = raw != null && raw.optLong("uin", 0L) > 0L
        if ((all || which == "talkative") && hasUin(data.optJSONObject("current_talkative"))) return true
        if ((all || which == "emotion") && hasUin(data.optJSONObject("current_emotion"))) return true
        val wanted = when (which) {
            "performer" -> setOf(2)
            "legend" -> setOf(3)
            "strong_newbie" -> setOf(5)
            "all" -> setOf(2, 3, 5)
            else -> emptySet()
        }
        if (wanted.isEmpty()) return false
        val continuous = data.optJSONArray("current_continuous") ?: return false
        for (i in 0 until continuous.length()) {
            val raw = continuous.optJSONObject(i) ?: continue
            if (raw.optInt("continuous_type", 0) in wanted && hasUin(raw)) return true
        }
        return false
    }

    internal fun buildHonorInfo(
        groupId: Long,
        type: String,
        data: JSONObject,
        names: Map<Long, String>
    ): JSONObject {
        fun mapped(raw: JSONObject?): JSONObject? {
            if (raw == null) return null
            val uin = raw.optLong("uin", 0L)
            if (uin <= 0L) return null
            return JSONObject()
                .put("user_id", uin)
                .put("nickname", names[uin] ?: "")
                .put("avatar", raw.optString("avatar", ""))
                .put("description", "")
                .put("day_count", raw.optInt("day_count", 0))
        }
        val which = honorTypeOf(type)
        val all = which == "all"
        val wantTalkative = all || which == "talkative"
        val wantPerformer = all || which == "performer"
        val wantLegend = all || which == "legend"
        val wantEmotion = all || which == "emotion"
        val wantNewbie = all || which == "strong_newbie"

        val talkative = if (wantTalkative) mapped(data.optJSONObject("current_talkative")) else null
        val talkativeList = JSONArray()
        if (talkative != null) talkativeList.put(talkative)
        val performer = JSONArray()
        val legend = JSONArray()
        val newbie = JSONArray()
        val continuous = data.optJSONArray("current_continuous") ?: JSONArray()
        for (i in 0 until continuous.length()) {
            val raw = continuous.optJSONObject(i) ?: continue
            val target = when (raw.optInt("continuous_type", 0)) {
                2 -> if (wantPerformer) performer else null
                3 -> if (wantLegend) legend else null
                5 -> if (wantNewbie) newbie else null
                else -> null
            } ?: continue
            target.put(mapped(raw) ?: continue)
        }
        val emotion = if (wantEmotion) mapped(data.optJSONObject("current_emotion")) else null
        val emotionList = JSONArray()
        if (emotion != null) emotionList.put(emotion)
        return JSONObject()
            .put("group_id", groupId)
            .put("current_talkative", talkative ?: JSONObject.NULL)
            .put("talkative_list", honorListOrEmpty(wantTalkative, talkativeList))
            .put("performer_list", honorListOrEmpty(wantPerformer, performer))
            .put("legend_list", honorListOrEmpty(wantLegend, legend))
            .put("emotion_list", honorListOrEmpty(wantEmotion, emotionList))
            .put("strong_newbie_list", honorListOrEmpty(wantNewbie, newbie))
    }

    private fun honorListOrEmpty(wanted: Boolean, list: JSONArray): JSONArray =
        if (wanted) list else JSONArray()

    private fun groupMemberNames(groupId: Long, credentials: Credentials): Map<Long, String> {
        val out = HashMap<Long, String>()
        try {
            val json = httpGetJson(
                "https://qun.qq.com/cgi-bin/qun_info/get_group_members_lite?gc=$groupId&bkn=${credentials.bkn}",
                credentials.cookies,
                "https://qun.qq.com/interactive/qunhonor?gc=$groupId"
            )
            if (json.optInt("ec", -1) != 0) return out
            val mems = json.optJSONArray("mems") ?: return out
            for (i in 0 until mems.length()) {
                val m = mems.optJSONObject(i) ?: continue
                val uin = m.optLong("u", 0L)
                if (uin > 0L) out[uin] = m.optString("n", "")
            }
        } catch (_: Throwable) {
            // 昵称只是增强信息；成员列表拿不到时仍返回荣誉 UID/头像。
        }
        return out
    }

    fun bkn(key: String): String {
        var hash = 5381
        for (ch in key) hash += (hash shl 5) + ch.code
        return (hash and 0x7fffffff).toString()
    }

    internal fun mapGroupFiles(list: JSONArray): JSONObject {
        val files = JSONArray()
        val folders = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val type = item.optInt("type", 0)
            val id = item.optString("id", "")
            val name = item.optString("name", "")
            if (type == 2) {
                folders.put(
                    JSONObject()
                        .put("folder_id", id)
                        .put("folder_name", name)
                        .put("total_file_count", item.optInt("total_file_count", item.optInt("file_count", 0)))
                        .put("create_time", item.optLong("create_time", 0L))
                        .put("creator_name", item.optString("creator_name", ""))
                        // Stapxs 的 Lagrange 映射目前读取 create_name（历史拼写）
                        .put("create_name", item.optString("creator_name", ""))
                )
            } else {
                val busId = item.optInt("bus_id", 0)
                files.put(
                    JSONObject()
                        .put("file_id", id)
                        .put("file_name", name)
                        .put("file_size", item.optLong("size", 0L))
                        .put("download_times", item.optLong("download_times", 0L))
                        .put("dead_time", item.optLong("dead_time", 0L))
                        .put("upload_time", item.optLong("modify_time", 0L))
                        .put("modify_time", item.optLong("modify_time", 0L))
                        .put("uploader_name", item.optString("owner_name", "")
                            .ifBlank { item.optString("uin_name", "") })
                        .put("bus_id", busId)
                        .put("busid", busId)
                )
            }
        }
        return JSONObject().put("files", files).put("folders", folders)
    }

    private fun localPskey(runtime: mqq.app.AppRuntime, account: String, domain: String): String {
        val serviceClass = Class.forName("com.tencent.qqnt.account.login.api.ITicketRuntimeService")
        val getService = runtime.javaClass.getMethod("getRuntimeService", Class::class.java, String::class.java)
        val service = getService.invoke(runtime, serviceClass, "")
            ?: throw IllegalStateException("拿不到 ITicketRuntimeService")
        val localPskey = serviceClass.getMethod("getLocalPskey", String::class.java, String::class.java)
        return (localPskey.invoke(service, account, domain) as? String).orEmpty()
    }

    private fun httpGetJson(url: String, cookies: String, referer: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Cookie", cookies)
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Referer", referer)
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val out = StringBuilder()
                val buf = CharArray(8192)
                var total = 0
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_JSON_CHARS) throw IllegalStateException("响应体超过大小上限")
                    out.append(buf, 0, n)
                }
                out.toString()
            }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }
}

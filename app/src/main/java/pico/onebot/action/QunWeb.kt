package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * QQ 群网页 CGI 的最小客户端。
 *
 * cookies 由账号运行时里的 TicketManager 和 ITicketRuntimeService 拼出来，不走
 * forceFetchClientKey（该接口在 watch QQ 上会 native crash）；bkn 则按网页标准
 * 从 skey 计算。目前只实现了经过实机验证的 pan 群文件列表接口。
 */
internal object QunWeb {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    data class Credentials(val cookies: String, val bkn: String, val pskey: String)

    fun credentials(domain: String): Credentials {
        val runtime = mqq.app.MobileQQ.sMobileQQ?.peekAppRuntime()
            ?: throw IllegalStateException("AppRuntime 未就绪")
        val manager = runtime.getManager(2) as? mqq.manager.TicketManager
            ?: throw IllegalStateException("拿不到 TicketManager")
        val accounts = listOf(runtime.currentUin, runtime.account)
            .filter { it.isNotBlank() }.distinct()
        var skey = ""
        var realSkey = ""
        for (account in accounts) {
            if (skey.isBlank()) skey = runCatching { manager.getSkey(account) }.getOrNull() ?: ""
            if (realSkey.isBlank()) realSkey = runCatching { manager.getRealSkey(account) }.getOrNull() ?: ""
        }
        val chosen = skey.ifBlank { realSkey }
        val pskey = localPskey(runtime, domain)
        if (chosen.isBlank() && pskey.isBlank()) throw IllegalStateException("skey 与 pskey 均为空")

        val jar = LinkedHashMap<String, String>()
        jar["uin"] = "o${runtime.currentUin}"
        jar["p_uin"] = "o${runtime.currentUin}"
        if (chosen.isNotBlank()) jar["skey"] = chosen
        if (pskey.isNotBlank()) jar["p_skey"] = pskey
        val bknKey = if (domain.contains("qzone.qq.com") && pskey.isNotBlank()) pskey else chosen
        return Credentials(
            jar.entries.joinToString("; ") { "${it.key}=${it.value}" },
            bkn(bknKey),
            pskey
        )
    }

    /** 只读群文件列表；返回 OneBot 习惯的 `{files:[...], folders:[...]}`。 */
    fun groupFiles(groupId: Long, folderId: String, startIndex: Int, count: Int): JSONObject {
        val credentials = credentials("qun.qq.com")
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
                        .put("create_name", item.optString("creator_name", ""))
                )
            } else {
                files.put(
                    JSONObject()
                        .put("file_id", id)
                        .put("file_name", name)
                        .put("file_size", item.optLong("size", 0L))
                        .put("download_times", item.optLong("download_times", 0L))
                        .put("dead_time", item.optLong("dead_time", 0L))
                        .put("upload_time", item.optLong("modify_time", 0L))
                        .put("uploader_name", item.optString("owner_name", ""))
                        .put("bus_id", item.optInt("bus_id", 0))
                )
            }
        }
        return JSONObject().put("files", files).put("folders", folders)
    }

    private fun localPskey(runtime: mqq.app.AppRuntime, domain: String): String {
        val serviceClass = Class.forName("com.tencent.qqnt.account.login.api.ITicketRuntimeService")
        val getService = runtime.javaClass.getMethod("getRuntimeService", Class::class.java, String::class.java)
        val service = getService.invoke(runtime, serviceClass, "")
            ?: throw IllegalStateException("拿不到 ITicketRuntimeService")
        val localPskey = serviceClass.getMethod("getLocalPskey", String::class.java, String::class.java)
        val accounts = listOf(runtime.currentUin, runtime.account)
            .filter { it.isNotBlank() }.distinct()
        for (account in accounts) {
            val key = localPskey.invoke(service, account, domain) as? String
            if (!key.isNullOrBlank()) return key
        }
        return ""
    }

    private fun httpGetJson(url: String, cookies: String, referer: String): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cookie", cookies)
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Referer", referer)
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }
}

package com.chinai3.android.agent

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Android 端余额 / 额度查询，与桌面端 Quota 保持同样的厂商适配：
 *  - DeepSeek: GET /user/balance
 *  - Moonshot: GET /users/me/balance
 *  - OpenRouter: GET /api/v1/credits
 *  - OpenAI: /dashboard/billing/credit_grants 等
 * 查不到时返回可读说明，不再让前端收到 HTTP 404 "not found"。
 */
object Quota {
    data class Item(val label: String, val value: String)
    data class Result(
        val ok: Boolean,
        val provider: String,
        val message: String,
        val items: List<Item> = emptyList(),
        val available: Double? = null,
        val currency: String = "",
    )

    private data class Candidate(val url: String)

    fun fetch(baseUrl: String, apiKey: String, model: String): Result {
        val base = baseUrl.trim().trimEnd('/')
        if (apiKey.isBlank()) return Result(false, "", "还没有配置 API Key")
        if (base.isBlank()) return Result(false, "", "还没有配置接口地址")
        if (base.contains("4sapi.org", true)) {
            return Result(false, "4sapi",
                "4sAPI 中转站不提供统一余额查询接口，请以中转站后台为准；非 DeepSeek 接口不启用余额停止线，请求照常发送。")
        }
        val lower = (base + " " + model).lowercase()
        val provider = when {
            lower.contains("deepseek") -> "deepseek"
            lower.contains("moonshot") -> "moonshot"
            lower.contains("openrouter") -> "openrouter"
            lower.contains("openai") -> "openai"
            else -> ""
        }
        val candidates = when (provider) {
            "deepseek" -> listOf(endpoint(base, "/user/balance"), endpoint(base, "/v1/user/balance"))
            "moonshot" -> listOf(endpoint(base, "/users/me/balance"), endpoint(base, "/v1/users/me/balance"))
            "openrouter" -> listOf("https://openrouter.ai/api/v1/credits", endpoint(base, "/credits"))
            "openai" -> listOf(
                endpoint(base, "/dashboard/billing/credit_grants"),
                endpoint(base, "/v1/dashboard/billing/credit_grants"),
            )
            else -> listOf(
                endpoint(base, "/user/balance"),
                endpoint(base, "/v1/user/balance"),
                endpoint(base, "/credits"),
                endpoint(base, "/dashboard/billing/credit_grants"),
            )
        }.distinct()
        var lastError = ""
        for (url in candidates) {
            val r = runCatching { request(url, apiKey) }.getOrElse {
                lastError = it.message ?: it.toString()
                continue
            }
            val (code, body) = r
            if (code !in 200..299) {
                lastError = "HTTP $code：" + body.replace("\n", " ").take(180)
                continue
            }
            val parsed = parse(provider, body)
            if (parsed.ok) return parsed.copy(provider = provider)
            lastError = parsed.message
        }
        return Result(
            false,
            provider,
            "没有取到额度。厂商可能不提供余额接口，或当前 Key 没有账单权限。" +
                if (lastError.isNotBlank()) "（$lastError）" else "",
        )
    }

    private fun endpoint(base: String, path: String): String {
        val b = base.trimEnd('/')
        val p = path.trimStart('/')
        return if (b.endsWith("/v1") && p.startsWith("v1/")) b + "/" + p.removePrefix("v1/") else b + "/" + p
    }

    private fun request(url: String, key: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Aaim-Android/1.0.96")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(provider: String, body: String): Result {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return Result(false, provider, "返回内容不是 JSON")
        val items = mutableListOf<Item>()
        var available: Double? = null
        var currency = ""
        fun add(label: String, value: String?) {
            if (!value.isNullOrBlank()) items.add(Item(label, value))
        }
        fun field(o: JSONObject, k: String): String? {
            if (!o.has(k) || o.isNull(k)) return null
            return o.opt(k)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        }

        // DeepSeek: balance_infos[{currency,total_balance,granted_balance,topped_up_balance}]
        root.optJSONArray("balance_infos")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cur = o.optString("currency", "")
                val suffix = if (cur.isBlank()) "" else " · $cur"
                add("总余额$suffix", field(o, "total_balance"))
                add("赠送余额$suffix", field(o, "granted_balance"))
                add("充值余额$suffix", field(o, "topped_up_balance"))
                if (available == null) {
                    field(o, "total_balance")?.toDoubleOrNull()?.let {
                        available = it
                        currency = cur
                    }
                }
            }
        }

        // OpenRouter / Moonshot / 通用 data {...}
        root.optJSONObject("data")?.let { d ->
            add("总额度", field(d, "total_credits") ?: field(d, "available_balance"))
            add("已用", field(d, "total_usage") ?: field(d, "used_balance"))
            add("可用余额", field(d, "available_balance") ?: field(d, "balance"))
            add("现金余额", field(d, "cash_balance"))
            add("赠送余额", field(d, "voucher_balance"))
            if (available == null) {
                (field(d, "available_balance") ?: field(d, "balance") ?: field(d, "cash_balance"))
                    ?.toDoubleOrNull()?.let { available = it }
                if (available == null) {
                    val total = field(d, "total_credits")?.toDoubleOrNull()
                    val used = field(d, "total_usage")?.toDoubleOrNull()
                    if (total != null && used != null) available = total - used
                }
            }
        }

        // OpenAI 旧版 credit_grants / 通用字段
        add("总额度", field(root, "total_granted") ?: field(root, "total_credits"))
        add("已用", field(root, "total_used") ?: field(root, "total_usage"))
        add("可用额度", field(root, "total_available") ?: field(root, "available_balance"))
        add("余额", field(root, "balance"))
        if (available == null) {
            (field(root, "total_available") ?: field(root, "available_balance") ?: field(root, "balance"))
                ?.toDoubleOrNull()?.let { available = it }
        }

        if (items.isEmpty()) {
            val skip = setOf("code", "message", "msg", "success")
            for (k in root.keys()) {
                if (k in skip) continue
                val v = field(root, k) ?: continue
                if (v.toDoubleOrNull() != null) add(k, v)
                if (items.size >= 8) break
            }
        }
        if (items.isEmpty()) {
            val msg = field(root, "message") ?: field(root, "msg") ?: "接口返回了数据，但没有识别到余额字段"
            return Result(false, provider, msg)
        }
        val unavailable = root.has("is_available") && !root.optBoolean("is_available", true)
        if (currency.isBlank()) {
            currency = when (provider) {
                "deepseek", "moonshot" -> "CNY"
                "openrouter", "openai" -> "USD"
                else -> ""
            }
        }
        return Result(
            true,
            provider,
            if (unavailable) "账户当前不可用" else "查询成功",
            items,
            available,
            currency,
        )
    }
}

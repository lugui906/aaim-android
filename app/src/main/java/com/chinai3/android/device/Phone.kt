package com.chinai3.android.device

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import java.net.URLEncoder

/**
 * 电话 — dial or call.
 *
 * Two levels on purpose:
 *  - `dial` opens the dialer with the number filled in. No permission, and the
 *    user still presses the call button, so a misheard number cannot place a
 *    call on its own.
 *  - `call` places the call directly, which needs CALL_PHONE. The agent is told
 *    to use it only when the user clearly asked to place the call, because it
 *    cannot be undone.
 */
class Phone(private val ctx: Context) {

    private fun cleaned(number: String): String =
        number.trim().replace(Regex("[\\s\\-()（）]"), "")

    private fun isPlausible(n: String): Boolean =
        n.length in 3..20 && n.any { it.isDigit() }

    /** Opens the dialer. Safe: the user still has to press call. */
    fun dial(number: String): String {
        val n = cleaned(number)
        if (!isPlausible(n)) return "ERROR: 号码看起来不对：$number"
        return try {
            ctx.startActivity(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(n)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "已在拨号盘填入 $n，请用户按下拨号键"
        } catch (t: Throwable) {
            "ERROR: 打不开拨号盘：${t.message}"
        }
    }

    fun canCall(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

    /** Places the call directly. Requires CALL_PHONE. */
    fun call(number: String): String {
        val n = cleaned(number)
        if (!isPlausible(n)) return "ERROR: 号码看起来不对：$number"
        if (!canCall()) {
            return "ERROR: 没有拨号权限（CALL_PHONE）。请让用户到「设置 → 权限与设备」里授予，" +
                "或改用 dial 让用户自己按拨号键。"
        }
        return try {
            ctx.startActivity(
                Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(n)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "正在拨打 $n"
        } catch (t: Throwable) {
            "ERROR: 拨号失败：${t.message}"
        }
    }

    /**
     * Looks a contact up by name and returns matching numbers, so the agent can
     * resolve "打给张三" instead of demanding a number.
     */
    fun findNumber(name: String): String {
        val want = name.trim()
        if (want.isEmpty()) return "ERROR: 姓名不能为空"
        val out = ArrayList<String>()
        runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                ),
                null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC",
            )?.use { c ->
                val iName = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val iNum = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext() && out.size < 10) {
                    val n = c.getString(iName).orEmpty()
                    if (n.contains(want, ignoreCase = true)) {
                        out.add("$n  ${c.getString(iNum).orEmpty()}")
                    }
                }
            }
        }.onFailure { return "ERROR: 读通讯录失败：${it.message}（可能需要通讯录权限）" }

        return if (out.isEmpty()) "没找到叫「$want」的联系人"
        else "找到 ${out.size} 个：\n" + out.joinToString("\n")
    }

    /** Opens the system contact picker for a name the agent could not resolve. */
    fun openContacts(): String = try {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        "已打开通讯录"
    } catch (t: Throwable) {
        "ERROR: 打不开通讯录：${t.message}"
    }

    /** Kept for callers that want a tel: URI. */
    fun telUri(number: String): String = "tel:" + URLEncoder.encode(cleaned(number), "UTF-8")
}

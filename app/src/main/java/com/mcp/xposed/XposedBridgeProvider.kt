package com.mcp.xposed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * Xposed 通道在**主 App 进程**的入口：官方 DeepSeek App 进程里的模块通过
 * `contentResolver.call()` 把屏幕文本送进来，把「写回输入框」的指令带回去。
 *
 * 为什么用 ContentProvider 而不是 Socket / 广播：
 *  - 系统会在首次 call 时按需拉起主 App 进程，**不要求主 App 常驻后台**；
 *  - `call()` 是同步的，天然适合「解析文本 → 执行工具 → 返回结果」这一来一回；
 *  - 不需要额外权限弹窗，uid 校验足够（见 [callerAllowed]）。
 *
 * 不用 signature 权限：调用方是官方 DeepSeek App，与主 App 签名不同，
 * signature 权限会直接把合法调用挡掉。改用「调用 uid 对应的包名必须是
 * `com.deepseek.chat`（或主 App 自己）」这道闸门。
 */
class XposedBridgeProvider : ContentProvider() {

    private lateinit var engine: XposedChannelEngine

    override fun onCreate(): Boolean {
        engine = XposedChannelEngine(requireNotNull(context).applicationContext)
        // 组合根刻意留到首次 call 才初始化：Provider 可能被系统在后台拉起，
        // 此时做 Keystore / 技能扫描 / 工具注册会白白拖慢目标进程启动。
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (!callerAllowed()) {
            Log.w(TAG, "拒绝非目标进程调用 uid=${Binder.getCallingUid()}")
            return Bundle().apply {
                putString(XposedChannelContract.KEY_ACTION, XposedChannelContract.ACTION_STOP)
                putString(XposedChannelContract.KEY_REASON, "caller_not_allowed")
            }
        }
        return engine.handle(method, extras)
    }

    private fun callerAllowed(): Boolean {
        val ctx = context ?: return false
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val packages = runCatching { ctx.packageManager.getPackagesForUid(uid) }.getOrNull()
        return packages?.any { it == XposedChannelContract.TARGET_PACKAGE } == true
    }

    // 本 Provider 只实现 call()：读屏文本与指令都走 Bundle，不映射到表。
    // 其余 CRUD 返回空结果而不是抛异常——系统探测 Provider 时不应把目标进程打挂。
    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun getType(uri: Uri): String? = null

    private companion object {
        const val TAG = "XPOSED_BRIDGE"
    }
}

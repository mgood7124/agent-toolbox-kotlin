package com.mcp

import android.content.Context

/**
 * root 命令执行授权。
 *
 * `run_root` 拥有完整 root 权限：可读整个 `/data`、改系统文件、访问其它 App 的私有目录。
 * 此前它唯一的约束是工具描述里的一句「高危，请谨慎」——那是给模型看的建议，不是给用户的闸门，
 * 模型看不到也没义务遵守。本对象把约束落到**用户**这一侧：
 *
 *  - 默认**每次弹窗确认**（[isAllowAllEnabled] 缺省 false），弹窗里必须填执行注解；
 *  - 用户可在设置页开「允许所有 root 命令」，此后免确认（[setAllowAllEnabled] 持久化）；
 *  - 拒绝时工具返回明确的可读错误，让模型知道是被拒而不是环境坏了。
 *
 * 为什么注解必填：它同时服务两侧。**用户**借此在批准前看清模型到底想干什么（命令原文已在弹窗里，
 * 注解补的是「为什么」）；**模型**拿到自己的原话被回显，会倾向于收敛后续请求的措辞。
 * 更实际的作用是事后可追溯——每次授权都留下「谁、在哪次会话、为什么、执行了什么」的记录。
 *
 * 授权粒度是**单条命令一次**，不记忆命令前缀：记住 `ls /data` 的授权等于给了 `rm -rf /data` 的授权，
 * 而用户批准时看到的是前者。要长期放行某类命令，用户应开「允许所有」这个显式开关。
 */
object RootCommandAuth {

    private const val PREFS_NAME = "root_command_auth"
    private const val KEY_ALLOW_ALL = "allow_all"

    /**
     * 授权等待**没有超时**——刻意如此，这里记下理由以免日后有人「补回」一个超时。
     *
     * 早期版本是 180 秒自动拒绝，但那是错的：root 命令代价高，用户要读命令原文、
     * 想清楚再决定，到点替他拒绝等于「用户还没想清楚就被系统否了」。
     * 等待时长已由 [com.mcp.ptc.UserInputClock] 从**弹窗发出那一刻**起算并从工具超时预算里扣除，
     * 所以用户想多久都行，run_code 不会自己先到点超时——不需要这层保护。
     *
     * 想中止随时可以点停止（闸门分片轮询抛 PtcCancelledException 终止程序），
     * 会话被删除或用户点停止时挂起也会被闸门 cancelFor 撤掉。
     */
    const val NO_TIMEOUT_NOTE: String =
        "授权等待无超时：等待时长不计入工具超时预算，用户可随时点停止中止。"

    /** 拒绝时回给模型的标准文案。三个出口（显式拒绝 / 无 UI 场景 / 命令缺失）共用它，避免各写一份措辞。 */
    const val DENIED_TEXT: String =
        "用户未授权执行该 root 命令：run_root 拥有完整 root 权限（可读写 /data 全部 App 数据与系统文件），" +
            "默认每次执行都需用户在弹窗中确认（弹窗里会显示你给出的执行理由），本次用户选择拒绝，因此未执行。" +
            "请如实告知用户这项操作被拒绝，不要重试同一条命令，也不要改用其它工具绕过（如在 PRoot 里 " +
            "假装能读 /data）——那是欺骗用户。若用户确实需要长期执行此类命令，可让其在设置页开启" +
            "「允许所有 root 命令」。"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 是否已开启「允许所有 root 命令」。默认 **false**（逐次确认）。
     *
     * 缺省 false 是刻意的：这是一个**放宽**安全边界的开关，缺省若为 true 就等于默认关闭了确认，
     * 相当于把新增的安全机制反向作废。
     */
    fun isAllowAllEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ALLOW_ALL, false)

    /** 保存「允许所有 root 命令」开关（持久化，重启后仍生效）。 */
    fun setAllowAllEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALLOW_ALL, enabled).apply()
    }
}

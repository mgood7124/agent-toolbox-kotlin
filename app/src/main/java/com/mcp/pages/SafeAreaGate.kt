package com.mcp.pages

import org.json.JSONObject

/**
 * 进程级的「当前安全区避让量」快照。
 *
 * 为什么需要它：
 *  - 每个 WebView（聊天页、自定义页面）都各自持有一份 inset，但桥是 `@JavascriptInterface`
 *    对象，拿不到视图；
 *  - 页面问「让开系统栏多少」的时候，答案只取决于**当前显示的那块屏幕**，
 *    与是哪个页面在问无关。
 *
 * 所以由持有视图的一方（Tabs / CustomPageFragment）在拿到真实 inset 时写入，
 * 桥只读。读不到就回全 0 —— **不要返回 null**：页面 JSON.parse 失败会静默放弃避让，
 * 那比拿到 0 更难查（这条在安全区那轮踩过）。
 *
 * 单位一律是**物理像素**（与 WindowInsets 一致），折算成 CSS px 是页面的事。
 */
object SafeAreaGate {

    @Volatile
    private var snapshot: String? = null

    /** 写入一份新的避让量。传 null 表示清空（回到全 0）。 */
    fun update(top: Int, bottom: Int, left: Int, right: Int, source: String = "insets") {
        snapshot = JSONObject()
            .put("top", top)
            .put("bottom", bottom)
            .put("left", left)
            .put("right", right)
            .put("source", source)
            .toString()
    }

    fun clear() { snapshot = null }

    /** 当前快照；从没写过就是全 0（而不是 null）。 */
    fun current(): JSONObject? = try {
        snapshot?.let { JSONObject(it) }
    } catch (e: Exception) {
        null
    }

    /** 便捷：直接给页面/桥用的 JSON 字符串。 */
    fun currentJson(): String = snapshot ?: JSONObject()
        .put("top", 0).put("bottom", 0).put("left", 0).put("right", 0)
        .put("source", "none").toString()
}

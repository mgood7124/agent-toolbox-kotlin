package com.mcp

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

/**
 * 「后台会话在等 ask_user → 抖动导航入口」的契约回归测试（读源码做断言）。
 *
 * 这条链路横跨 ChatBridge（等待态判定）→ SessionFragment（目标选择）→ MainActivity
 * （底栏入口 / 切页重算），任何一环漏掉都会退化成「Agent 卡住但看不出在等我」，
 * 而且**不会崩、只会静默不提示**，靠点测很容易漏。这里把接线点逐条钉死。
 */
class NavAttentionShakeContractTest {

    private fun src(rel: String): String {
        val candidates = listOf(File(rel), File("../" + rel), File("../app/" + rel))
        val f = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码 " + rel + "（尝试过: " + candidates.joinToString { it.path } + "）")
        return f.readText().replace("\r\n", "\n")
    }

    private val bridge by lazy { src("src/main/java/com/mcp/ChatBridge.kt") }
    private val fragment by lazy { src("src/main/java/com/mcp/Tabs.kt") }
    private val activity by lazy { src("src/main/java/com/mcp/MainActivity.kt") }

    @Test
    fun `等待态判定必须排除当前会话`() {
        assertTrue(
            "必须提供 hasAwaitingUserInputExcept：正在显示的会话弹窗就在眼前，再提示是打扰",
            bridge.contains("internal fun hasAwaitingUserInputExcept(excludeSid: String?)"),
        );
        assertTrue(
            "必须按 sid 排除（而不是无条件判有无等待态）",
            // 排除的写法有两种等价形态（`sid != excludeSid && …` 与 `if (sid == excludeSid) return@any false`），
            // 只认前者会在重构时误报。这里只守**语义**：先判 sid、再判等待态，顺序不能反——
            // 反了就成了「排除逻辑存在但不生效」。
            Pattern.compile("(sid != excludeSid|if \\(sid == excludeSid\\) return@any false)").matcher(bridge).find(),
        );
    }

    @Test
    fun `会话页在四个时机重算提示`() {
        assertTrue("会话页必须提供 refreshNavAttention", fragment.contains("fun refreshNavAttention()"));
        // 提问出现 / 回答完成 → 同一回调（onAwaitUserInputChange 两种情况都会触发）
        assertTrue(
            "ask_user 等待态变化必须触发重算",
            fragment.contains("onAwaitUserInputChange = { sid -> runOnUi { refreshSessionList(sid); refreshNavAttention() } }"),
        );
        // 切到那个会话 → 提示对该用户已无意义（弹窗会直接出现在眼前）
        assertTrue(
            "openWindow 切会话后必须重算",
            Regex("currentSessionId = session[.]id[\\s\\S]{0,200}refreshNavAttention[(][)]").containsMatchIn(fragment),
        );
        // 图标实例会被替换（换导航模式），旧目标必须重新选，否则对着废弃 Drawable 空抖
        assertTrue(
            "applyListNavigationIcon 换图标后必须重选目标",
            Regex("applyListNavigationIcon[(][)] \\{[\\s\\S]{0,2000}refreshNavAttention[(][)]").containsMatchIn(fragment),
        );
        // 视图销毁必须停：ValueAnimator 持有目标 Drawable，不停就是泄漏 + 无效 invalidate
        assertTrue(
            "onDestroyView 必须停掉抖动",
            Regex("onDestroyView[(][)][\\s\\S]{0,900}NavAttentionShake[.]setActive[(]false[)]").containsMatchIn(fragment),
        );
    }

    @Test
    fun `只抖当前可见的入口`() {
        // Fragment 用 show/hide 切标签页，布局 visibility 不变 —— 必须用 isVisible
        assertTrue(
            "判定可见性必须用 Fragment.isVisible（show/hive 不改布局 visibility）",
            fragment.contains("val pageVisible = isVisible"),
        );
        assertTrue(
            "目标为空时不得抖动（抽屉模式下用户停在设置页时底栏是 GONE，无处可抖）",
            fragment.contains("NavAttentionShake.setActive(need && target != null)"),
        );
        assertTrue(
            "抽屉模式下底栏入口必须返回 null（底栏 GONE，抖它没意义）",
            activity.contains("if (!::bottomNav.isInitialized || navMode == NAV_DRAWER) return null"),
        );
    }

    @Test
    fun `切页与换导航模式都要重算`() {
        assertTrue(
            "switchToTab 后必须重算（当前可见入口变了）",
            Regex("fun switchToTab[\\s\\S]{0,6000}refreshNavAttentionOfSessionTab[(][)]").containsMatchIn(activity),
        );
        assertTrue(
            "applyNavMode 后必须重算（底栏「会话」标签 ↔ 顶栏汉堡/返回箭头）",
            Regex("fun applyNavMode[\\s\\S]{0,6000}refreshNavAttentionOfSessionTab[(][)]").containsMatchIn(activity),
        );
    }
}

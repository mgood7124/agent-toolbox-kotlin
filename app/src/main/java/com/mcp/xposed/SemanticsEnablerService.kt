package com.mcp.xposed

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * 「语义树增强」用的**无事件最小无障碍服务**。
 *
 * 为什么需要它：新版 Jetpack Compose（DeepSeek 2.7.5 所带版本）在系统里
 * **没有任何启用的无障碍服务时根本不构建语义树**——`SemanticsOwner.rootSemanticsNode`
 * 恒为 null，Xposed 通道的语义树读屏与面板几何实测全部失效（快照实证：
 * `ownerOk=1 rootOk=0`）。本服务被启用后（root `settings put secure
 * enabled_accessibility_services` 一条命令，见 [SemanticsBoost]），Compose
 * 检测到「有无障碍服务在用」就开始维护语义树，语义树读屏、输入面板容器
 * 实测、按钮行锚点全部变为可用。
 *
 * 设计约束：本服务**不监听、不消费任何事件**（onAccessibilityEvent 空实现、
 * canRetrieveWindowContent=false），零功能、零性能影响——它的唯一作用是
 * 让系统把「无障碍已启用」标志点亮。
 */
class SemanticsEnablerService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}

package com.mcp
    
    import android.view.View
    import androidx.dynamicanimation.animation.DynamicAnimation
    import androidx.dynamicanimation.animation.SpringAnimation
    import androidx.dynamicanimation.animation.SpringForce
    
    /**
     * Material 3 Expressive 动效系统的 View 层实现。
     *
     * 为什么要有这个文件：项目里所有 View 动画此前都是 `animate().setDuration(150).start()`
     * 这类「缓动曲线 + 固定时长」模型，而 M3 Expressive 已经把它换成了**弹簧物理**。
     * 两套模型不是审美差异，行为上就有三处本质区别：
     *
     *  1. 时长不再由调用方决定，而是由 stiffness（刚度）/ damping（阻尼）推出来。
     *     同一组参数在不同位移距离上给出不同时长 —— 这正是「自然」的来源：
     *     短距离快、长距离慢，而 tween 模型不管走多远都是 150ms。
     *  2. 弹簧会**过冲**再回位（damping < 1 时）。旋转箭头折叠、按钮按下回弹
     *     都靠这个过冲表达「有生命力」；tween 到终点就死了。
     *  3. 中途被打断时，弹簧**保留当前速度**继续解算。tween 被 cancel 后速度归零，
     *     连续点击会看到明显的「卡顿—重启」。
     *
     * 数值来源：androidx.compose.material3.tokens.ExpressiveMotionTokens（v0_14_0），
     * 与 m3.material.io 的 specs 表一一对应。把这 6 个 token 抄成常量，是因为
     * Views/MDC 这一侧至今没有公开的 spring API（只有 Compose 有 MotionScheme）。
     *
     * 用法约定（与 M3 的语义一致）：
     *  - **spatial**：屏幕上会移动/形变的东西 —— x/y、旋转、缩放、圆角。
     *    这类动画允许过冲，因为「弹一下」表达的是物理感。
     *  - **effects**：颜色、透明度这类不移动的属性。阻尼恒为 1.0（无过冲）——
     *    透明度过冲到负数或超过 1 会闪，颜色过冲会串色。刚度刻意远高于 spatial，
     *    因为颜色变化该在视觉上「立刻跟上」，不能等。
     *  - **fast / default / slow** 是速度档，不是重要程度档。多数动效用 default，
     *    小元素（图标、勾选）用 fast，全屏转场用 slow。
     *
     * ⚠️ 别把 spatial 弹簧用在**透明度**上：damping 0.8 会让 alpha 冲到 1.05 再回落，
     * Android 把它夹到 1.0，于是「先闪一下再稳住」。要同时动位置和透明度，
     * 位置用 spatial、透明度用 effects，分开调用。
     */
    object MotionSpring {
    
        // ── token 值（ExpressiveMotionTokens v0_14_0）────────────────────────
    
        /** 默认速度 · 位移类：0.8 / 380。最常用的一档，轻微过冲后稳住。 */
        const val DEFAULT_SPATIAL_DAMPING = 0.8f
        const val DEFAULT_SPATIAL_STIFFNESS = 380f
    
        /** 快速速度 · 位移类：0.6 / 800。阻尼更低 = 回弹更明显，适合小元素的「啪」一下。 */
        const val FAST_SPATIAL_DAMPING = 0.6f
        const val FAST_SPATIAL_STIFFNESS = 800f
    
        /** 慢速速度 · 位移类：0.8 / 200。大跨度移动（整块内容换位）用。 */
        const val SLOW_SPATIAL_DAMPING = 0.8f
        const val SLOW_SPATIAL_STIFFNESS = 200f
    
        /** 默认速度 · 效果类：1.0 / 1600。无过冲，颜色与透明度专用。 */
        const val DEFAULT_EFFECTS_DAMPING = 1.0f
        const val DEFAULT_EFFECTS_STIFFNESS = 1600f
    
        /** 快速速度 · 效果类：1.0 / 3800。 */
        const val FAST_EFFECTS_DAMPING = 1.0f
        const val FAST_EFFECTS_STIFFNESS = 3800f
    
        /** 慢速速度 · 效果类：1.0 / 800。 */
        const val SLOW_EFFECTS_DAMPING = 1.0f
        const val SLOW_EFFECTS_STIFFNESS = 800f
    
        /**
         * Standard 方案的 spatial 参数：0.9 / 700。
         *
         * 阻尼 0.9 几乎不过冲、刚度 700 收得快 —— 这就是「工具型产品」该有的手感。
         * 本 App 是工具箱 / IDE 类产品，**默认该用这一档而不是 expressive**：
         * 界面里到处弹跳会把注意力从内容上拽走。
         *
         * 想切 expressive，把 [spatialSpring] 的 standard 传 false 即可（默认已是 false，
         * 需要时显式指定）—— 但别全局改，按交互类型局部选择更有意义。
         */
        const val STANDARD_SPATIAL_DAMPING = 0.9f
        const val STANDARD_SPATIAL_STIFFNESS = 700f
    
        // ── 登记表 ──────────────────────────────────────────────────────
    
        /**
         * 正在进行中的弹簧，按 View + 属性登记。
         *
         * 为什么必须自己维护：SpringAnimation 没有公开的「按 target 反查」接口，
         * 而同一个 View 的同一个属性上如果同时有两条弹簧在跑，它们会各自解算、
         * 逐帧互相覆盖 —— 表现出来就是抖动或跳变（连点折叠按钮时最明显）。
         * 自己记一份，开新动画前先把旧的停掉，语义就干净了。
         *
         * WeakHashMap：列表回收 / 页面销毁时 View 被回收，这里的条目自动消失，
         * 不需要额外清理代码（也就不会因为忘记清理而泄漏整棵 View 树）。
         */
        private val running =
            java.util.WeakHashMap<View, MutableMap<DynamicAnimation.ViewProperty, SpringAnimation>>()
    
        // ── 动画入口 ────────────────────────────────────────────────────
    
        /**
         * 旋转到目标角度（折叠箭头、展开指示器）。
         *
         * 用 [Speed.FAST]：箭头是小元素，走 default 会显得拖沓。
         * 关键收益是**打断**——连点折叠按钮时，弹簧会从当前角速度接着跑，
         * 而 `animate().rotation(..).setDuration(150)` 每次都从零速重启，看着一顿一顿的。
         */
        fun rotateTo(view: View, degrees: Float, speed: Speed = Speed.FAST): SpringAnimation {
            val anim = springAnimation(view, SpringAnimation.ROTATION, degrees, spatialSpring(speed))
            track(view, SpringAnimation.ROTATION, anim)
            anim.start()
            return anim
        }
    
        /** 缩放到目标比例（按压回弹、卡片展开）。 */
        fun scaleTo(view: View, scale: Float, speed: Speed = Speed.FAST): SpringAnimation {
            // X/Y 两轴同步启动：弹簧参数一致，解算轨迹就一致，不会出现「一边先到」。
            val sx = springAnimation(view, SpringAnimation.SCALE_X, scale, spatialSpring(speed))
            val sy = springAnimation(view, SpringAnimation.SCALE_Y, scale, spatialSpring(speed))
            track(view, SpringAnimation.SCALE_X, sx)
            track(view, SpringAnimation.SCALE_Y, sy)
            sx.start()
            sy.start()
            return sx
        }
    
        /** 平移到目标位置（像素）。只传一个轴就只动那一轴。 */
        fun translateTo(view: View, x: Float? = null, y: Float? = null, speed: Speed = Speed.DEFAULT) {
            if (x != null) {
                val a = springAnimation(view, SpringAnimation.TRANSLATION_X, x, spatialSpring(speed))
                track(view, SpringAnimation.TRANSLATION_X, a)
                a.start()
            }
            if (y != null) {
                val a = springAnimation(view, SpringAnimation.TRANSLATION_Y, y, spatialSpring(speed))
                track(view, SpringAnimation.TRANSLATION_Y, a)
                a.start()
            }
        }
    
        /**
         * 淡入 / 淡出（目标值 0f..1f）。
         *
         * 走 effects 弹簧：阻尼 1.0 保证不冲过 [0,1]，否则会出现
         * 「闪一下全白再稳定」—— alpha 被夹值后的视觉效果比 tween 还差。
         */
        fun fadeTo(view: View, alpha: Float, speed: Speed = Speed.FAST): SpringAnimation {
            val anim = springAnimation(view, SpringAnimation.ALPHA, alpha, effectsSpring(speed))
            track(view, SpringAnimation.ALPHA, anim)
            anim.start()
            return anim
        }
    
        /** 立即停止某个属性上的弹簧（切页面 / 列表回收时必须调）。 */
        fun cancel(view: View, property: DynamicAnimation.ViewProperty) {
            val perView = synchronized(running) { running[view] } ?: return
            val anim = synchronized(running) { perView.remove(property) } ?: return
            // cancel 不回调 onAnimationEnd，登记表在这里就已经摘干净了。
            runCatching { anim.cancel() }
        }
    
        /** 停止该 View 上的全部弹簧（列表 item 被回收时调用）。 */
        fun cancelAll(view: View) {
            val perView = synchronized(running) { running.remove(view) } ?: return
            for (anim in perView.values) runCatching { anim.cancel() }
        }
    
    // ── 弹簧构造 ────────────────────────────────────────────────────

    /**
     * 构造一条弹簧动画，**终止值必须写在 SpringForce 上**。
     *
     * ⚠️ 这里踩过一个必崩的坑，别改回去：
     *
     *     SpringAnimation(view, prop, target).setSpring(force)   // 崩
     *
     * 抛 `UnsupportedOperationException: Final position of the spring cannot be
     * greater than the max value`（SpringAnimation.sanityCheck，java:253）。
     *
     * 原因：三参数构造器把 target 写进**它自己新建的那个** SpringForce；
     * 紧接着 setSpring(force) 用外部对象整个替换掉 mSpring ——
     * 新对象的 finalPosition 还是默认的 Float.MAX_VALUE，
     * 而 sanityCheck 第一件事就是校验 finalPosition 落在该属性的 min/max 之间。
     * 于是「设过终止值」与「没设终止值」同时成立，必然崩在 start()。
     *
     * 正确顺序只有一个：先把 finalPosition 写进 force，再把 force 交给动画。
     */
    private fun springAnimation(
        view: View,
        property: DynamicAnimation.ViewProperty,
        target: Float,
        force: SpringForce,
    ): SpringAnimation {
        force.finalPosition = target
        return SpringAnimation(view, property).setSpring(force)
    }
    
        /** 位移类弹簧：带过冲，用于 x/y/rotation/scale。 */
        fun spatialSpring(speed: Speed = Speed.DEFAULT, standard: Boolean = false): SpringForce {
            val damping: Float
            val stiffness: Float
            if (standard) {
                damping = STANDARD_SPATIAL_DAMPING
                stiffness = STANDARD_SPATIAL_STIFFNESS
            } else {
                when (speed) {
                    Speed.FAST -> { damping = FAST_SPATIAL_DAMPING; stiffness = FAST_SPATIAL_STIFFNESS }
                    Speed.SLOW -> { damping = SLOW_SPATIAL_DAMPING; stiffness = SLOW_SPATIAL_STIFFNESS }
                    Speed.DEFAULT -> { damping = DEFAULT_SPATIAL_DAMPING; stiffness = DEFAULT_SPATIAL_STIFFNESS }
                }
            }
            return SpringForce().apply {
                dampingRatio = damping
                this.stiffness = stiffness
            }
        }
    
        /** 效果类弹簧：无过冲，用于 alpha / 颜色 / 阴影。 */
        fun effectsSpring(speed: Speed = Speed.DEFAULT): SpringForce {
            val damping: Float
            val stiffness: Float
            when (speed) {
                Speed.FAST -> { damping = FAST_EFFECTS_DAMPING; stiffness = FAST_EFFECTS_STIFFNESS }
                Speed.SLOW -> { damping = SLOW_EFFECTS_DAMPING; stiffness = SLOW_EFFECTS_STIFFNESS }
                Speed.DEFAULT -> { damping = DEFAULT_EFFECTS_DAMPING; stiffness = DEFAULT_EFFECTS_STIFFNESS }
            }
            return SpringForce().apply {
                dampingRatio = damping
                this.stiffness = stiffness
            }
        }
    
        /** 登记一条新弹簧，顺手停掉同属性的旧动画。 */
        private fun track(
            view: View,
            property: DynamicAnimation.ViewProperty,
            anim: SpringAnimation,
        ) {
            cancel(view, property)
            synchronized(running) {
                val perView = running[view] ?: HashMap<DynamicAnimation.ViewProperty, SpringAnimation>()
                perView[property] = anim
                running[view] = perView
            }
        }
    
        /** 速度档。与 token 名里的 fast/default/slow 一一对应。 */
        enum class Speed { FAST, DEFAULT, SLOW }
    }
    
package com.tgx.mediafilter

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class SettingsActivity : Activity() {

    // Hooked by MainHook when LSPosed module is active
    private fun isModuleActive(): Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val active = isModuleActive()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(20)
            setPadding(p, dp(28), p, dp(24))
            setBackgroundColor(Color.parseColor("#F8FAFC"))
        }

        val title = TextView(this).apply {
            text = "TGX 媒体筛选 (LSPosed 模块)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0F172A"))
        }
        root.addView(title)

        val statusCard = TextView(this).apply {
            text = if (active) {
                "模块状态：已激活（自检通过）\n请确认已在 LSPosed v2.2.2 中勾选「Telegram X」并重启 Telegram X。"
            } else {
                "使用提示：LSPosed 默认仅向作用域内的「Telegram X」注入，本设置页未注入属于正常现象。\n" +
                    "请确认已在 LSPosed v2.2.2 (7954) 中启用本模块并勾选「Telegram X (org.thunderdog.challegram)」，" +
                    "在 KernelSU v3.3.2 中确保未对 Telegram X 启用「卸载模块 / 隐藏 Root」阻断 Zygisk 注入，" +
                    "然后强行停止并重新打开 Telegram X。"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(if (active) Color.parseColor("#065F46") else Color.parseColor("#1E40AF"))
            val p = dp(14)
            setPadding(p, p, p, p)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(if (active) Color.parseColor("#D1FAE5") else Color.parseColor("#DBEAFE"))
            }
        }
        root.addView(
            statusCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(16)
            }
        )

        val guide = TextView(this).apply {
            text = """
                使用说明：
                1. 打开 Telegram X 任意群组或频道，进入顶部简介页的「Media / 媒体」或「Videos / 视频」标签页。
                2. 右下角会出现「筛选」悬浮胶囊按钮。
                3. 点击胶囊可选择：
                   • 显示类型：全部媒体 / 仅图片 / 仅视频
                   • 视频最小时长：快捷选项（15秒、30秒、1分钟、3分钟、5分钟、10分钟）或自定义「分 + 秒」
                   • 记住筛选条件：勾选后下次进入群组媒体页自动应用
                4. 当群组内存在大量短视频时，模块会自动向下翻页扫描；若连续 30 页仍无满足时长条件的视频，可在弹窗内点击「继续扫描更早消息」。

                注意：所有筛选偏好保存在 Telegram X 应用内部，不依赖跨进程文件读取，兼容 Android 17 / ColorOS（Realme GT5 Pro）。
            """.trimIndent()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(4).toFloat(), 1.15f)
            setTextColor(Color.parseColor("#334155"))
        }
        root.addView(guide)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}

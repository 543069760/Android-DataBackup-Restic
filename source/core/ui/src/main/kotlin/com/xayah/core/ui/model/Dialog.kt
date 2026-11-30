package com.xayah.core.ui.model

data class DialogRadioItem<T>(
    val enum: T? = null,
    val title: String,
    val desc: String? = null,
)

data class DialogCheckBoxItem<T>(
    val enum: T? = null,
    val title: String,
    val desc: String? = null,
)

/**
 * 对话框底部的一个动作按钮。
 *
 * [DialogState.openWithActions] 按列表顺序渲染，返回的 Int 即被点击按钮的下标（-1 = 点外部/返回键关闭）。
 * 用于需要两个以上动作的对话框（例如「更新日志 / 下载(CNB) / 下载(GitHub)」）。
 */
data class DialogAction(
    val text: String,
)

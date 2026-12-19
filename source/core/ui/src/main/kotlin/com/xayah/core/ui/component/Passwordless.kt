package com.xayah.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.xayah.core.ui.R
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import com.xayah.core.ui.token.SizeTokens
import kotlinx.coroutines.delay

/** 无密码仓库确认按钮的强制等待秒数：留空密码属于高风险操作，需要用户读完提示后才能继续。 */
const val PASSWORDLESS_CONFIRM_COUNTDOWN_SECONDS = 10

/**
 * 「不使用密码」的风险警示卡片。
 *
 * Rustic 用仓库密码派生密钥；留空密码等同于公开密码，任何拿到仓库访问权限的人
 * 都能解密读取、篡改或删除备份。只做醒目提示，不阻止用户继续。
 */
@Composable
fun PasswordlessRiskCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(
            containerColor = ThemedColorSchemeKeyTokens.YellowPrimaryContainer.value,
        ),
    ) {
        Column(
            modifier = Modifier.padding(SizeTokens.Level16),
            verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8),
        ) {
            Text(
                text = stringResource(id = R.string.passwordless_warning_title),
                style = MaterialTheme.typography.titleSmall,
                color = ThemedColorSchemeKeyTokens.YellowOnPrimaryContainer.value,
            )
            BodyMediumText(
                text = stringResource(id = R.string.passwordless_warning_message),
                color = ThemedColorSchemeKeyTokens.YellowOnPrimaryContainer.value,
            )
        }
    }
}

/**
 * 无密码操作前的强确认对话框。
 *
 * 「仍然继续」按钮在倒计时结束前保持禁用，并显示剩余秒数；取消按钮始终可用，
 * 让用户回去补设密码。倒计时使用 rememberSaveable，旋转屏幕不会重置等待。
 */
@Composable
fun PasswordlessConfirmDialog(
    countdownSeconds: Int = PASSWORDLESS_CONFIRM_COUNTDOWN_SECONDS,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
    title: String? = null,
    message: String? = null,
    dismissLabel: String? = null,
) {
    var remaining by rememberSaveable { mutableIntStateOf(countdownSeconds.coerceAtLeast(0)) }

    LaunchedEffect(Unit) {
        while (remaining > 0) {
            delay(1_000)
            remaining -= 1
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = title ?: stringResource(id = R.string.passwordless_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(SizeTokens.Level12)) {
                Text(text = message ?: stringResource(id = R.string.passwordless_dialog_message))
                if (remaining > 0) {
                    Text(
                        text = stringResource(id = R.string.passwordless_dialog_wait, remaining),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = remaining <= 0) {
                Text(
                    text = if (remaining > 0) {
                        stringResource(id = R.string.passwordless_dialog_confirm_countdown, remaining)
                    } else {
                        stringResource(id = R.string.passwordless_dialog_confirm)
                    }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = dismissLabel ?: stringResource(id = R.string.passwordless_dialog_back))
            }
        },
    )
}

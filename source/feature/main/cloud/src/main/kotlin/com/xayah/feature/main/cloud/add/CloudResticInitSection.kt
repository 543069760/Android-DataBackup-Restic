package com.xayah.feature.main.cloud.add

import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.xayah.core.ui.component.Clickable
import com.xayah.core.ui.component.PasswordlessConfirmDialog
import com.xayah.core.ui.component.PasswordlessRiskCard
import com.xayah.core.ui.component.Title
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.token.SizeTokens
import com.xayah.feature.main.cloud.R
import com.xayah.feature.main.cloud.SetupTextField

/** 八种云协议共用的 Restic 仓库初始化区：密码输入、风险提示、状态、按钮与无密码确认。 */
@OptIn(ExperimentalAnimationApi::class)
@Composable
fun CloudResticInitSection(
    password: String,
    onPasswordChange: (String) -> Unit,
    passwordVisible: Boolean,
    onPasswordVisibleChange: () -> Unit,
    isProcessing: Boolean,
    remote: String,
    isIdle: Boolean,
    isInitializing: Boolean,
    initStatus: String,
    onInitialize: () -> Unit,
) {
    var showPasswordlessConfirm by rememberSaveable { mutableStateOf(false) }
    val canOperate = isProcessing.not() && remote.isNotEmpty()
    val triggerInitialize = {
        if (password.isEmpty()) showPasswordlessConfirm = true else onInitialize()
    }

    Title(
        enabled = isProcessing.not(),
        title = stringResource(id = R.string.s3_restic_initialization)
    ) {
        SetupTextField(
            modifier = Modifier
                .fillMaxWidth()
                .paddingHorizontal(SizeTokens.Level24),
            enabled = isProcessing.not(),
            value = password,
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_key),
            trailingIcon = if (passwordVisible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
            onTrailingIconClick = onPasswordVisibleChange,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            onValueChange = onPasswordChange,
            label = stringResource(id = R.string.s3_restic_password)
        )
        if (password.isEmpty()) {
            PasswordlessRiskCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .paddingHorizontal(SizeTokens.Level24),
            )
        }
        Clickable(
            enabled = canOperate,
            title = stringResource(id = R.string.s3_restic_init_status),
            value = initStatus,
            onClick = { if (isIdle) triggerInitialize() }
        )
        Button(
            modifier = Modifier
                .fillMaxWidth()
                .paddingHorizontal(SizeTokens.Level24),
            enabled = canOperate && isInitializing.not(),
            onClick = triggerInitialize
        ) {
            if (isInitializing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(text = stringResource(id = R.string.s3_restic_initialize))
        }
        if (showPasswordlessConfirm) {
            PasswordlessConfirmDialog(
                onDismissRequest = { showPasswordlessConfirm = false },
                onConfirm = {
                    showPasswordlessConfirm = false
                    onInitialize()
                },
            )
        }
    }
}

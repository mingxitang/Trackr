package com.trackr.ui.screens.me

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.trackr.core.model.CustomSourceConfig

/** 显示内置数据源名称或自定义服务的主机名。 */
internal fun customSourceLabel(config: CustomSourceConfig): String {
    if (!config.isConfigured) return config.sourceType.displayName
    return config.normalizedBaseUrl
        .substringAfter("://")
        .substringBefore('/')
        .ifBlank { "已接入" }
}

/**
 * 「我的 → 数据源」：填用户自己部署的数据源服务地址与可选令牌。
 * 地址留空时使用选中的内置来源。
 */
@Composable
internal fun CustomSourceDialog(
    current: CustomSourceConfig,
    onSave: (CustomSourceConfig) -> Unit,
    onDismiss: () -> Unit
) {
    var baseUrl by rememberSaveable { mutableStateOf(current.baseUrl) }
    var token by rememberSaveable { mutableStateOf(current.token) }
    var useLenz by rememberSaveable { mutableStateOf(current.useLenz) }
    val candidate = CustomSourceConfig(baseUrl = baseUrl, token = token, useLenz = useLenz)
    val urlError = baseUrl.isNotBlank() && !candidate.isConfigured

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("数据源") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "填写 HTTPS 服务地址时使用自定义服务；地址留空时使用下方所选数据源。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = !useLenz, onClick = { useLenz = false }, enabled = baseUrl.isBlank())
                    Text("掌上公交")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = useLenz, onClick = { useLenz = true }, enabled = baseUrl.isBlank())
                    Text("朗斯掌上出行")
                }
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("服务地址") },
                    placeholder = { Text("https://example.com/trackr") },
                    singleLine = true,
                    isError = urlError,
                    supportingText = if (urlError) {
                        { Text("需为 https:// 开头的地址") }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("访问令牌（可选）") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(candidate) },
                enabled = baseUrl.isBlank() || candidate.isConfigured
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

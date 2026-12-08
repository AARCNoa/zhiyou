package com.AARCNoa.zhiyou.features.items.debug

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import com.AARCNoa.zhiyou.ui.content.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.AARCNoa.zhiyou.features.api.net.WePacketHelper
import com.AARCNoa.zhiyou.features.api.net.WeProtoData
import com.AARCNoa.zhiyou.features.core.ClickableFeature
import com.AARCNoa.zhiyou.features.core.Feature
import com.AARCNoa.zhiyou.ui.content.AlertDialogContent
import com.AARCNoa.zhiyou.ui.content.DefaultColumn
import com.AARCNoa.zhiyou.ui.content.TextButton
import com.AARCNoa.zhiyou.ui.utils.showComposeDialog
import com.AARCNoa.zhiyou.utils.WeLogger
import com.AARCNoa.zhiyou.utils.android.showToast

@Feature(name = "发包调试", categories = ["调试"], description = "发送自定义数据包到微信服务器")
object SendPacket : ClickableFeature() {
    private const val TAG = "SendPacket"

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var uri by remember { mutableStateOf("/cgi-bin/micromsg-bin/oplog") }
            var cmdIdStr by remember { mutableStateOf("681") }
            var funcIdStr by remember { mutableStateOf("0") }
            var routeIdStr by remember { mutableStateOf("0") }
            var jsonPayloadStr by remember { mutableStateOf("{}") }

            AlertDialogContent(
                title = { Text("发包调试") },
                text = {
                    DefaultColumn {
                        TextField(
                            value = uri, onValueChange = { uri = it },
                            label = { Text("CGI 路径 (str)") })
                        TextField(
                            value = cmdIdStr, onValueChange = { cmdIdStr = it },
                            label = { Text("cmdId (int)") })
                        TextField(
                            value = funcIdStr, onValueChange = { funcIdStr = it },
                            label = { Text("funcId (int)") })
                        TextField(
                            value = routeIdStr, onValueChange = { routeIdStr = it },
                            label = { Text("routeId (int)") })
                        TextField(
                            value = jsonPayloadStr,
                            onValueChange = { jsonPayloadStr = it },
                            label = { Text("JSON 载荷 (str)") })
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text("取消") }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val uri = uri.trim()
                        val cmdId = cmdIdStr.toIntOrNull()
                        val funcId = funcIdStr.toIntOrNull()
                        val routeId = routeIdStr.toIntOrNull()
                        val payload = jsonPayloadStr.trim()

                        if (uri.isEmpty()) {
                            showToast(context, "URI 不能为空")
                            return@TextButton
                        }

                        if (cmdId == null || funcId == null || routeId == null) {
                            showToast(context, "cmdId, funcId 和 routeId 必须为整数")
                            return@TextButton
                        }

                        WePacketHelper.sendCgi(
                            uri,
                            cmdId,
                            funcId,
                            routeId,
                            payload
                        ) {
                            onSuccess { byteArray ->
                                val json = byteArray
                                    ?.let { WeProtoData.fromBytes(it).toJsonObject().toString() }
                                    ?: "{}"
                                WeLogger.i(TAG, "success: $json")
                                showComposeDialog(context) {
                                    AlertDialogContent(
                                        title = { Text("发送成功, 响应结果:") },
                                        text = { Text("json: $json\n\nbyteArray: ${byteArray?.size ?: 0} 字节") },
                                        confirmButton = {
                                            TextButton(onClick = onDismiss) { Text("关闭") }
                                        }
                                    )
                                }
                            }
                            onFailure { type, code, msg ->
                                WeLogger.e(TAG, "失败: $type, $code, $msg")
                                showComposeDialog(context) {
                                    AlertDialogContent(
                                        title = { Text("发送失败, 响应结果:") },
                                        text = { Text("type: $type, code: $code, msg: $msg") },
                                        confirmButton = {
                                            TextButton(onClick = onDismiss) { Text("关闭") }
                                        }
                                    )
                                }
                            }
                        }
                        onDismiss()
                    }) { Text("确定") }
                })
        }
    }

    override val noSwitchWidget: Boolean
        get() = true
}

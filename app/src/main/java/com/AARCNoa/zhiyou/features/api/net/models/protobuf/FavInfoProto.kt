@file:OptIn(ExperimentalSerializationApi::class)

package com.AARCNoa.zhiyou.features.api.net.models.protobuf

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber

/**
 * 收藏项（FavItemInfo.field_favProto，微信 8.0.81 的 FavProto）里与语音相关的部分。
 *
 * 字段编号按 8.0.81 的 FavProto / FavDataItem 对齐：
 * - 1 聊天气泡信息；2 数据项列表（语音只有一项，按单个 message 解）
 * - 语音数据项：10 时长(ms)、16 dataFmt(扩展名 amr/silk/opus/speex)、17 文件 md5、
 *   19 文件大小(int64)、20 dataId（缓存文件名基 + 桶号来源）、21 源文件路径
 *
 * 字段都给了默认值：缺 md5 / size / dataId 的条目（拷贝失败、跨端同步未带）
 * 以前会让整个 decode 抛 MissingFieldException，被 runCatching 吞掉后什么都不弹。
 */
@Serializable
data class FavInfoProto(
    @ProtoNumber(1)
    val chatInfo: ChatInfoProto = ChatInfoProto(),

    @ProtoNumber(2)
    val voiceInfo: VoiceInfoProto = VoiceInfoProto()
) {

    @Serializable
    data class ChatInfoProto(
        @ProtoNumber(2)
        val senderId: String = ""
    )

    @Serializable
    data class VoiceInfoProto(
        @ProtoNumber(10)
        val duration: Int = 0,

        /** dataFmt：缓存文件扩展名（amr / silk / opus / speex）。 */
        @ProtoNumber(16)
        val fileCacheType: String = "",

        @ProtoNumber(17)
        val md5Checksum: String = "",

        /** 微信里是 int64。 */
        @ProtoNumber(19)
        val fileSize: Long = 0L,

        /** dataId：缓存文件名基，也是桶号（hashCode & 0xFF）的来源。 */
        @ProtoNumber(20)
        val fileCacheName: String = "",

        /** 源文件路径（聊天语音 / 收藏里录的语音），不是缓存路径，可能已被清理。 */
        @ProtoNumber(21)
        val filePath: String? = null
    )
}

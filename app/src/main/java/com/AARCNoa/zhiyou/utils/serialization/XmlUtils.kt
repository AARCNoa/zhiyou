package com.AARCNoa.zhiyou.utils.serialization

import java.util.concurrent.ConcurrentHashMap

object XmlUtils {

    /**
     * 按 attr/tag 名缓存编译结果。原先每次调用都 `Regex(pattern)`，实测单次匹配
     * 0.8~1.0µs 里大部分花在重复编译 pattern 上（缓存后 2.4x）。调用点的名字都是常量，
     * 缓存条目数有界。
     */
    private val attrPatterns = ConcurrentHashMap<String, Regex>()
    private val cdataTagPatterns = ConcurrentHashMap<String, Regex>()
    private val tagPatterns = ConcurrentHashMap<String, Regex>()

    /**
     * 从 XML 提取属性值 (e.g. appid="xxx")
     */
    fun extractXmlAttr(xml: String, attrName: String): String {
        runCatching {
            val pattern = attrPatterns.computeIfAbsent(attrName) { Regex("""$it="([^"]*)"""") }
            val match = pattern.find(xml)
            return match?.groupValues?.get(1) ?: ""
        }
        return ""
    }

    /**
     * 从 XML 提取标签内容 (e.g. <title>xxx</title>)
     */
    fun extractXmlTag(xml: String, tagName: String): String {
        runCatching {
            val cdataPattern = cdataTagPatterns.computeIfAbsent(tagName) {
                Regex("""<$it><!\[CDATA\[(.*?)]]></$it>""")
            }
            cdataPattern.find(xml)?.let {
                return it.groupValues[1]
            }
            val pattern = tagPatterns.computeIfAbsent(tagName) { Regex("""<$it>(.*?)</$it>""") }
            pattern.find(xml)?.let {
                return it.groupValues[1]
            }
        }
        return ""
    }
}

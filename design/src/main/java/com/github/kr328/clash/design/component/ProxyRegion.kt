package com.github.kr328.clash.design.component

import java.text.Collator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Country filter for the proxy panel. Matches the desktop proxy page:
 * a leading region emoji wins, otherwise the first Chinese keyword hit.
 * Keyword order is significant when one keyword contains another.
 */
object ProxyRegion {
    data class Option(val flag: String, val label: String)

    private data class Rule(val flag: String, val keywords: List<String>)

    private val RULES = listOf(
        Rule("🇭🇰", listOf("香港")),
        Rule("🇲🇴", listOf("澳门")),
        Rule("🇹🇼", listOf("台湾", "台北", "高雄", "台中", "台南")),
        Rule("🇨🇳", listOf("中国", "大陆", "回国", "上海", "北京", "广州", "深圳", "成都", "杭州")),
        Rule("🇯🇵", listOf("日本", "东京", "大阪", "名古屋", "京都", "福冈", "札幌", "横滨")),
        Rule("🇰🇷", listOf("韩国", "南韩", "首尔", "釜山")),
        Rule("🇲🇳", listOf("蒙古")),
        Rule("🇸🇬", listOf("新加坡", "狮城")),
        Rule("🇮🇩", listOf("印度尼西亚", "印尼", "雅加达", "巴厘岛")),
        Rule("🇲🇾", listOf("马来西亚", "吉隆坡")),
        Rule("🇹🇭", listOf("泰国", "曼谷")),
        Rule("🇻🇳", listOf("越南", "胡志明", "河内")),
        Rule("🇵🇭", listOf("菲律宾", "马尼拉")),
        Rule("🇰🇭", listOf("柬埔寨", "金边")),
        Rule("🇱🇦", listOf("老挝")),
        Rule("🇲🇲", listOf("缅甸")),
        Rule("🇮🇳", listOf("印度", "孟买", "新德里", "班加罗尔")),
        Rule("🇵🇰", listOf("巴基斯坦")),
        Rule("🇧🇩", listOf("孟加拉")),
        Rule("🇱🇰", listOf("斯里兰卡")),
        Rule("🇰🇿", listOf("哈萨克斯坦", "哈萨克")),
        Rule("🇦🇪", listOf("阿联酋", "迪拜", "阿布扎比")),
        Rule("🇸🇦", listOf("沙特")),
        Rule("🇶🇦", listOf("卡塔尔")),
        Rule("🇮🇱", listOf("以色列")),
        Rule("🇮🇷", listOf("伊朗")),
        Rule("🇹🇷", listOf("土耳其", "伊斯坦布尔")),
        Rule("🇧🇾", listOf("白俄罗斯")),
        Rule("🇷🇺", listOf("俄罗斯", "莫斯科", "圣彼得堡")),
        Rule("🇺🇦", listOf("乌克兰")),
        Rule("🇷🇴", listOf("罗马尼亚")),
        Rule("🇩🇪", listOf("德国", "法兰克福", "柏林", "慕尼黑", "汉堡")),
        Rule("🇫🇷", listOf("法国", "巴黎", "马赛")),
        Rule("🇬🇧", listOf("英国", "伦敦", "曼彻斯特")),
        Rule("🇮🇪", listOf("爱尔兰", "都柏林")),
        Rule("🇳🇱", listOf("荷兰", "阿姆斯特丹")),
        Rule("🇧🇪", listOf("比利时", "布鲁塞尔")),
        Rule("🇱🇺", listOf("卢森堡")),
        Rule("🇨🇭", listOf("瑞士", "苏黎世", "日内瓦")),
        Rule("🇦🇹", listOf("奥地利", "维也纳")),
        Rule("🇮🇹", listOf("意大利", "罗马", "米兰")),
        Rule("🇪🇸", listOf("西班牙", "马德里", "巴塞罗那")),
        Rule("🇵🇹", listOf("葡萄牙", "里斯本")),
        Rule("🇬🇷", listOf("希腊", "雅典")),
        Rule("🇸🇪", listOf("瑞典", "斯德哥尔摩")),
        Rule("🇳🇴", listOf("挪威", "奥斯陆")),
        Rule("🇫🇮", listOf("芬兰", "赫尔辛基")),
        Rule("🇩🇰", listOf("丹麦", "哥本哈根")),
        Rule("🇮🇸", listOf("冰岛")),
        Rule("🇵🇱", listOf("波兰", "华沙")),
        Rule("🇱🇻", listOf("拉脱维亚", "里加")),
        Rule("🇪🇪", listOf("爱沙尼亚", "塔林")),
        Rule("🇱🇹", listOf("立陶宛", "维尔纽斯")),
        Rule("🇨🇿", listOf("捷克")),
        Rule("🇸🇰", listOf("斯洛伐克")),
        Rule("🇸🇮", listOf("斯洛文尼亚")),
        Rule("🇭🇺", listOf("匈牙利", "布达佩斯")),
        Rule("🇧🇬", listOf("保加利亚")),
        Rule("🇷🇸", listOf("塞尔维亚")),
        Rule("🇭🇷", listOf("克罗地亚")),
        Rule("🇺🇸", listOf("美国", "纽约", "洛杉矶", "圣何塞", "阿什本", "华盛顿", "波士顿", "迈阿密", "西雅图", "芝加哥", "达拉斯", "休斯顿", "丹佛", "凤凰城", "圣地亚哥", "夏威夷", "硅谷")),
        Rule("🇨🇦", listOf("加拿大", "多伦多", "温哥华", "蒙特利尔")),
        Rule("🇲🇽", listOf("墨西哥")),
        Rule("🇧🇷", listOf("巴西", "圣保罗", "里约")),
        Rule("🇦🇷", listOf("阿根廷")),
        Rule("🇨🇱", listOf("智利")),
        Rule("🇨🇴", listOf("哥伦比亚")),
        Rule("🇵🇪", listOf("秘鲁")),
        Rule("🇿🇦", listOf("南非", "约翰内斯堡")),
        Rule("🇪🇬", listOf("埃及", "开罗")),
        Rule("🇳🇬", listOf("尼日利亚")),
        Rule("🇰🇪", listOf("肯尼亚")),
        Rule("🇲🇦", listOf("摩洛哥")),
        Rule("🇦🇺", listOf("澳大利亚", "澳洲", "悉尼", "墨尔本", "布里斯班", "珀斯")),
        Rule("🇳🇿", listOf("新西兰", "奥克兰")),
    )

    private val LABELS = RULES.associate { it.flag to it.keywords.first() }
    private val VALID_ISO_CODES: Set<String> = Locale.getISOCountries().toSet() + "XK"
    private val ISO_PREFIX_REGEX = Regex("^([A-Z]{2})-[A-Za-z]")
    private val resolveCache = ConcurrentHashMap<String, String>()
    private val dynamicLabels = ConcurrentHashMap<String, String>()
    private val regionCollator = object : ThreadLocal<Collator>() {
        override fun initialValue(): Collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
    }

    fun label(flag: String): String? {
        LABELS[flag]?.let { return it }
        dynamicLabels[flag]?.let { return it }
        val code = flagToIsoCode(flag) ?: return null
        val display = runCatching {
            Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.SIMPLIFIED_CHINESE)
        }.getOrNull()
        if (display.isNullOrBlank() || display.equals(code, ignoreCase = true)) {
            return null
        }
        dynamicLabels.putIfAbsent(flag, display)
        return display
    }

    /** Empty string when the name has no known country. */
    fun resolve(proxyName: String): String {
        resolveCache[proxyName]?.let { return it }
        val resolved = computeResolve(proxyName)
        if (resolveCache.size >= 8192) {
            resolveCache.clear()
        }
        resolveCache.putIfAbsent(proxyName, resolved)
        return resolved
    }

    private fun computeResolve(proxyName: String): String {
        val trimmed = proxyName.trim()
        extractLeadingFlag(trimmed)?.let { return it }
        for (rule in RULES) {
            if (rule.keywords.any { keyword -> trimmed.contains(keyword) }) {
                return rule.flag
            }
        }
        val code = ISO_PREFIX_REGEX.find(trimmed)?.groupValues?.getOrNull(1) ?: return ""
        return isoCodeToFlag(code) ?: ""
    }

    private fun isoCodeToFlag(rawCode: String): String? {
        val trimmed = rawCode.trim().uppercase(Locale.US)
        val normalized = if (trimmed == "UK") "GB" else trimmed
        if (normalized.length != 2 || normalized !in VALID_ISO_CODES) return null
        val first = Character.toChars(0x1F1E6 + (normalized[0] - 'A'))
        val second = Character.toChars(0x1F1E6 + (normalized[1] - 'A'))
        return String(first) + String(second)
    }

    private fun flagToIsoCode(flag: String): String? {
        if (flag.isEmpty()) return null
        val cp1 = flag.codePointAt(0)
        val cp1Len = Character.charCount(cp1)
        if (flag.length <= cp1Len) return null
        val cp2 = flag.codePointAt(cp1Len)
        if (flag.length != cp1Len + Character.charCount(cp2)) return null
        if (cp1 !in 0x1F1E6..0x1F1FF || cp2 !in 0x1F1E6..0x1F1FF) return null
        val code = charArrayOf(
            ('A'.code + (cp1 - 0x1F1E6)).toChar(),
            ('A'.code + (cp2 - 0x1F1E6)).toChar(),
        ).concatToString()
        return if (code in VALID_ISO_CODES) code else null
    }

    private fun extractLeadingFlag(text: String): String? {
        if (text.isEmpty()) return null
        val cp1 = text.codePointAt(0)
        val cp1Len = Character.charCount(cp1)
        if (text.length <= cp1Len) return null
        val cp2 = text.codePointAt(cp1Len)
        val totalLen = cp1Len + Character.charCount(cp2)
        if (cp1 !in 0x1F1E6..0x1F1FF || cp2 !in 0x1F1E6..0x1F1FF) return null
        val candidate = text.substring(0, totalLen)
        return if (flagToIsoCode(candidate) != null) candidate else null
    }

    /** 代理节点中出现的国家/地区，按中文排序展示。 */
    fun listAvailable(names: Iterable<String>): List<Option> {
        val flags = LinkedHashSet<String>()
        for (name in names) {
            val flag = resolve(name)
            if (flag.isNotEmpty()) flags.add(flag)
        }
        val collator = regionCollator.get()!!
        return flags
            .map { flag -> Option(flag, label(flag) ?: flag) }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
    }
}

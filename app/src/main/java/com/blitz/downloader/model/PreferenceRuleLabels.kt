package com.blitz.downloader.model

private const val tagReference = """(?:[#＃]\h*)?([0-9]++)(?![0-9A-Za-z_])(?:\h*[（(]([^()（）\r\n]{1,32})[）)])?"""
private val numberGroup = Regex(
    """(?<![0-9A-Za-z_./#＃～—–-])$tagReference(?:\h*[、，,和与及或加+/×]\h*$tagReference)*""",
)
private val number = Regex(tagReference)
private const val tagIdLabel = """(?:标签(?:\h*(?:ID|编号))?|tagIds?)\h*[:：=]?"""
private val idInParentheses = Regex(
    """[（(]\h*(?:$tagIdLabel\h*)?(?:[#＃]\h*)?([0-9]++)\h*[）)]""", RegexOption.IGNORE_CASE,
)
private const val tagAction = "添加|补加|移除|删除|保留|确认|接受|拒绝|替换|取代|标注|标记|改为|改选|改用|考虑"
private val labelPrefix = Regex(
    """$tagIdLabel\h*[\[（(「]?\h*\z""", RegexOption.IGNORE_CASE,
)
private val relationPrefix = Regex(
    """(?:(?:可|能|曾|已|仍|也|常|有|可能|常规|通常|一般)[与和跟用]|$tagAction|替换[为掉]|换为|互斥于|共存于|优先于)\h*[:：]?\h*[\[（(「]?\h*\z""",
)
private val relationSuffix = Regex(
    """^\h*[\]）)」]?\h*(?:(?:通常|一般|常规|互相|相互|双向|同案|同时|分别|按各自(?:条件|标准)|等标签|曾|也|仍|均|可|能|已|有)\h*)*(?:共存|并存|同现|互斥|互换|不成立|$tagAction|的(?:视觉|图证|证据|依据|判断|规则|定义|边界)|(?:一起|同时)(?:出现|使用|标注))""",
)
private val namedCounterpart = Regex("""^\h*[与和跟及或]\h*「?\h*""")
private val assessmentPrefix = Regex("""(?:按|参照|依据)\h*\z""")
private val assessmentSuffix = Regex("""^\h*(?:判断|区分|择用)""")
private val quantitySuffix = Regex(
    """^\h*(?:个百分点|个|张|幅|帧|镜头|秒|分钟|小时|天|周|月|年|例|处|次|倍|人|条|件|项|级|分|种|岁|号(?:作品|视频|案例)|[％%]|[.:：～—–-]\h*[0-9])""",
)
private val nonTagNumberPrefix = Regex(
    """(?:(?:第|每|约|至少|至多|最多|超过|少于|不足|(?:作品|视频|案例|节点)(?:\h*(?:ID|编号))?)\h*[:：]?|[0-9]\h*[:：])\h*\z""",
    RegexOption.IGNORE_CASE,
)

/** 已保存的模型规则可能在正文中直接引用标签编号。只展开能从上下文辨认的引用。 */
internal fun PreferenceRule.withReadableTagNames(tagNames: Map<Long, String>): PreferenceRule {
    fun hasRelationshipAfter(text: String): Boolean {
        if (relationSuffix.containsMatchIn(text)) return true
        val connector = namedCounterpart.find(text) ?: return false
        val counterpart = text.substring(connector.range.last + 1)
        return tagNames.values.any { name ->
            name.isNotEmpty() && counterpart.startsWith(name) && relationSuffix.containsMatchIn(counterpart.substring(name.length))
        }
    }
    fun render(text: String): String {
        val withoutRedundantIds = idInParentheses.replace(text) { annotation ->
            val name = annotation.groupValues[1].toLongOrNull()?.let(tagNames::get)
            val before = text.substring(0, annotation.range.first).trimEnd().removeSuffix("」")
            if (name != null && before.endsWith(name)) "" else annotation.value
        }
        return numberGroup.replace(withoutRedundantIds) { group ->
            val before = withoutRedundantIds.substring(0, group.range.first)
            val after = withoutRedundantIds.substring(group.range.last + 1)
            val explicit = group.value.startsWith('#') || group.value.startsWith('＃') || labelPrefix.containsMatchIn(before)
            val relationship = relationPrefix.containsMatchIn(before) || hasRelationshipAfter(after) ||
                (assessmentPrefix.containsMatchIn(before) && assessmentSuffix.containsMatchIn(after))
            if ((!explicit && !relationship) || nonTagNumberPrefix.containsMatchIn(before) || quantitySuffix.containsMatchIn(after)) {
                group.value
            } else {
                number.replace(group.value) { reference ->
                    val idText = reference.groupValues[1]
                    val label = idText.toLongOrNull()?.let(tagNames::get)
                    val note = reference.value.substringAfter(idText, "")
                        .takeUnless { reference.groups[2]?.value?.trim() == label }.orEmpty()
                    when {
                        label != null -> "「$label」$note"
                        explicit || idText.length <= 10 -> "未知标签（编号 $idText）$note"
                        else -> reference.value
                    }
                }
            }
        }
    }
    return copy(
        criteria = render(criteria),
        positiveSignals = positiveSignals.map(::render),
        negativeSignals = negativeSignals.map(::render),
        replacementConditions = replacementConditions.map(::render),
        coexistenceConditions = coexistenceConditions.map(::render),
    )
}

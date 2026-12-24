package com.blitz.downloader.llm

import com.blitz.downloader.model.ThresholdBasis
import com.blitz.downloader.data.AuthorProfile
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.VideoTagFeedbackEntity
import com.blitz.downloader.model.ThresholdComparison

/**
 * 组装一次 [TagSuggestionRequest]。**纯函数，不做任何 IO**——封面/关键帧/标签词表/作者画像/
 * few-shot 样例都由调用方（`AiTagSuggestionRepository`）预先取好传进来，这里只负责拼装，
 * 方便单元测试（对齐项目里 `AwemeMapper` 那类"无 Context、纯函数、可单测"的既有风格）。
 */
object TagSuggestionRequestBuilder {

    internal fun focusIds(tags: List<TagEntity>, requested: List<Long> = emptyList()): List<Long> {
        val eligible = tags.filter { it.id > 0 && it.enableAi && !it.categoryOnly }.map { it.id }.toSet()
        return requested.distinct().filter { it in eligible }.take(5)
    }

    /**
     * @param tags 完整标签词表（`VideoTagRepository.getAllEntities` 或等价来源），用于组装
     *   `tagId`/`description`/`parentTagId`。
     * @param includeParentHierarchy 是否在词表里附带父子关系（design.md Decision 13 的可选增强，
     *   依赖 `tag-hierarchy` 已落地；调用方传 `false` 时词表不带 `parentTagId`，不影响其余字段）。
     * @param authorProfile 作者历史标签先验，`null` 表示无（作者无稳定 id 或没有达标签）。
     * @param preferenceProfileText 个人偏好摘要，空白/`null` 表示尚未生成。
     * @param feedbackExamples few-shot 样例来源（同作者优先，由调用方按 design.md Decision 10
     *   的采样规则查好传入），这里只负责转换成请求里的 [FewShotExample]，`confirmedTags` 取
     *   `ACCEPTED`/`MISSED` 两类（代表最终被采纳的标签），按 `awemeId` 分组、丢弃没有 desc 的样例。
     */
    fun build(
        coverImage: ImagePart,
        keyFrames: List<ImagePart>,
        desc: String,
        tags: List<TagEntity>,
        includeParentHierarchy: Boolean = true,
        authorProfile: AuthorProfile? = null,
        preferenceProfileText: String? = null,
        fewShotExamples: List<FewShotExample> = emptyList(),
        multimodalEvidenceSamples: List<MultimodalEvidenceSample> = emptyList(),
        existingTagNames: Set<String> = emptySet(),
        preferenceTextExamples: List<MultimodalEvidenceSample> = emptyList(),
    ): TagSuggestionRequest {
        // 过滤未启用 AI 分析的标签（如「不导出」、「图片」等）
        val activeTags = tags.filter { it.enableAi && !it.categoryOnly }
        val allTagsByName = tags.associateBy { it.tagName }
        val parentNamesWithChildren = activeTags.filter { it.parentTagName.isNotBlank() }.map { it.parentTagName }.toSet()
        val groups = tags.filter { it.categoryOnly && it.tagName in parentNamesWithChildren }
        val parentsByName = (activeTags + groups).associateBy { it.tagName }
        val excludedNames = tags.filter { it.categoryOnly }.mapTo(mutableSetOf()) { it.tagName }
        fun MultimodalEvidenceSample.withAssignableTags() = copy(
            acceptedTagNames = acceptedTagNames.filterNot(excludedNames::contains),
            rejectedTagNames = rejectedTagNames.filterNot(excludedNames::contains),
        )
        fun List<MultimodalEvidenceSample>.filterExamples() = map { it.withAssignableTags() }
            .filter { it.acceptedTagNames.isNotEmpty() || it.rejectedTagNames.isNotEmpty() }

        val vocabulary = activeTags.map { tag ->
            val isParent = tag.tagName in parentNamesWithChildren
            val isExclusiveCategory = if (isParent) {
                tag.isExclusive
            } else {
                parentsByName[tag.parentTagName]?.isExclusive ?: false
            }

            TagWordEntry(
                tagId = tag.id,
                name = tag.tagName,
                description = tag.description,
                parentTagId = if (includeParentHierarchy && tag.parentTagName.isNotBlank()) {
                    parentsByName[tag.parentTagName]?.id
                } else {
                    null
                },
                isExclusiveCategory = isExclusiveCategory,
                isParent = isParent,
            )
        }
        return TagSuggestionRequest(
            coverImage = coverImage,
            keyFrames = keyFrames,
            desc = desc,
            tagVocabulary = vocabulary,
            authorProfile = authorProfile?.toContext()?.let { profile ->
                profile.copy(topTags = profile.topTags.filterNot { it.tagName in excludedNames })
            },
            preferenceProfileText = preferenceProfileText?.takeIf { it.isNotBlank() },
            fewShotExamples = fewShotExamples.map { it.copy(confirmedTagNames = it.confirmedTagNames.filterNot(excludedNames::contains)) }
                .filter { it.confirmedTagNames.isNotEmpty() },
            preferenceTextExamples = preferenceTextExamples.filterExamples(),
            multimodalEvidenceSamples = multimodalEvidenceSamples.filterExamples(),
            categoryOnlyGroups = if (includeParentHierarchy) groups.map { tag ->
                TagWordEntry(tag.id, tag.tagName, tag.description, isExclusiveCategory = tag.isExclusive, isParent = true)
            } else emptyList(),
            existingTags = tags.filter { !it.categoryOnly && it.tagName in existingTagNames }.map { tag ->
                val isParent = tag.tagName in parentNamesWithChildren
                TagWordEntry(
                    tag.id, tag.tagName, tag.description,
                    parentTagId = allTagsByName[tag.parentTagName]?.id,
                    isExclusiveCategory = if (isParent) tag.isExclusive else allTagsByName[tag.parentTagName]?.isExclusive ?: false,
                    isParent = isParent,
                )
            },
        )
    }

    /**
     * 生成供展示/预览的当前 Prompt 模板内容（包含系统角色设定、可选标签词表、描述与互斥规则）。
     */
    fun buildPreviewPrompt(tags: List<TagEntity>): String {
        val dummyImage = ImagePart(jpegBytes = byteArrayOf(), hasFace = false)
        val request = build(
            coverImage = dummyImage,
            keyFrames = emptyList(),
            desc = "示例短视频文案（实际分析时将替换为目标视频的具体文案）",
            tags = tags,
            authorProfile = null,
            preferenceProfileText = null,
            fewShotExamples = emptyList(),
            multimodalEvidenceSamples = emptyList(),
        )
        return buildTagSuggestionPrompt(request)
    }

    /**
     * 动态生成 AI 打标签的 Prompt 文本。
     * 包含核心主体显著原则（宁缺毋滥）、互斥单选组规则与父标签兜底项、普通分类与独立标签。
     */
    fun buildTagSuggestionPrompt(request: TagSuggestionRequest): String = buildString {
        instructions()
        thresholdText(request)
        common(request)
        existing(request)
        vocabulary(request)
        personal(request)
        focus(request)
    }

    internal data class OpenAiText(val fixed: String, val references: String, val current: String)

    internal fun openAiText(request: TagSuggestionRequest): OpenAiText {
        val sorted = request.copy(
            tagVocabulary = request.tagVocabulary.sortedBy { it.tagId },
            categoryOnlyGroups = request.categoryOnlyGroups.sortedBy { it.tagId },
        )
        val fixed = buildString { instructions(); common(sorted); vocabulary(sorted) }
        val references = buildString {
            if (sorted.thresholds.isNotEmpty()) appendLine("先用标签定义和普通偏好判断属性，再按通用门槛条件和人工标定的两侧样例判断夯。普通偏好不能代替夯标准，辅助规则不得覆盖人工边界。静态画面无法证明动作持续时不要臆测。")
            thresholdText(sorted)
            if (sorted.thresholds.isNotEmpty()) {
                appendLine("无论是否建议夯，对每个已成立（已有且保留或本次建议）且提供参考的普通属性，在 borderlineThresholds 各输出一次。填普通 tagId、对照两侧的可见依据 reason、当前视频证据帧号 frames。不得按比例挑选夯。")
                appendLine("score 是相对刚达标样例的整数，与标签 confidence 独立。-3 差距大，-2 明显低于，-1 接近但略低，0 相当，1 略高，2 稳定超过，3 明显优秀。按实际证据打分。多组达标仍只建议一个夯。")
                appendLine("kind 选 dynamic（原片可核实的动作、变化、持续性，missing 必须写清具体疑点）、aesthetic（整体感染力或审美取舍，missing 写分歧）、clear（无疑点，missing 留空）、unknown（无可见依据，frames 为空，score 填 0 占位不计分）。仅低置信度不能当作动态疑点。")
            }
        }
        val current = buildString {
            existing(sorted)
            personal(sorted)
            if (sorted.focusIds.isNotEmpty()) {
                appendLine(com.blitz.downloader.llm.providers.DiagnosticProtocol.task(
                    sorted.focusIds.map { it.toString() }, buildTagSuggestionPrompt(sorted.copy(focusIds = emptyList()))
                ))
            }
        }
        return OpenAiText(fixed, references, current)
    }

    private fun StringBuilder.instructions() {
        appendLine("你是一个短视频内容标签助手。请仔细观察标明属于当前视频的封面和关键帧，结合视频文案，完成两件事：")
        appendLine("1. 输出结构化的视觉证据 visualFeatureProfile：按 face/expression/bodyAndStyling/clothing/action 五个维度，分别说明该维度在图片中是否可见（visibility: high/medium/low/none）、观察到的具体特征、以及依据的图片序号（图片序号从 0 开始，0 是封面，之后依次是关键帧）。某个维度在图片里完全看不出来时，visibility 填 \"none\"，不要编造证据。")
        appendLine("2. 从下面给出的标签词表中选择候选标签，必须返回词表中已有标签的 tagName 与对应的 tagId，不要创造新标签或返回词表之外的名字。")
        appendLine("   每个候选标签给出 confidence（0~1）与支撑该标签的图片序号 evidenceFrames。")
        appendLine("   action 标记建议类型：add 为新增或保留；replace 为替换已有标签，replacesTagIds 填要移除的已有标签 ID；coexist 为反差兼具、建议与同类风格共存。")
        appendLine("   replace 和 coexist 必须填写基于当前图片证据的 changeReason；add 的 replacesTagIds 为空，changeReason 可为空。coexist 的 replacesTagIds 必须为空。")
        appendLine("   只能建议替换当前视频已有、且属于同一互斥父分类的直属子标签，保留其他分类与独立标签。互斥分类常规单选，满足下述反差兼具例外时允许共存，并对涉及的候选标记 coexist。")
        appendLine("   父子标签可以在同一个视频上同时保留。给已有父标签补充子标签时填 add，replacesTagIds 留空。标签层级和互斥关系以本次词表为准。")
        appendLine("   注意：evidenceFrames 只需填写观察到相关特征的少数关键图片序号，不要无脑填入全部图片序号。")
        appendLine("普通建议的 thresholdTagId 填 0。")
    }

    private fun StringBuilder.thresholdText(request: TagSuggestionRequest) {
        if (request.thresholds.isNotEmpty()) appendLine(ThresholdBasis.GUIDANCE)
        if (request.compositeMode>0) {
            appendLine("综合审美先按本片独立判断主导与辅助，再只选一个对照组。唯一主导有专属组时必须使用该组；没有对应组、共同主导或主次不明时只用通用组。没有可用组则 status=unknown。")
            appendLine("composite.referenceLeadId 填实际采用的组号字符串，通用组或无可用组填 0。不得为了套用门槛改变主次或挑选最高分。严格隔离其他组的规则、理由和图片。")
            appendLine("组内优先参考辅助属性完全相同、其次重叠最多的补充样例，仍以该组两侧主样例为界。优秀只提示亮点。不同组合的相似不能替代本片证据。")
        }
        request.thresholds.forEach {
            val upper = ThresholdComparison.UPPER_LABEL
            val lower = ThresholdComparison.LOWER_LABEL
            appendLine()
            appendLine("【${it.ordinaryTagName} × 夯】")
            if(com.blitz.downloader.model.CompositeScope.isGroup(it.ordinaryTagId)) {
                val lead=com.blitz.downloader.model.CompositeScope.lead(it.ordinaryTagId)
                appendLine(if(lead==null) "通用综合组，组号 0" else "本组只供主导属性 ID $lead 使用，组号 $lead")
                appendLine(com.blitz.downloader.model.CompositeScope.GUIDE)
                appendLine("综合只填 composite，不填入普通候选夯或 borderlineThresholds，不是词表标签。commonVerdict 仅回答通用硬条件 pass/fail/unknown，无条件用 pass。")
                appendLine("选择一个最有证据的组合，members 至少两个独立且保留的普通属性，tagId 用词表 ID，role 为 lead 或 support，允许多项 lead。percent 估计各自贡献，合计100，无法估计全填0。")
                appendLine("综合对照两侧，分数与单项独立。status 为 scored 时 score 为 -3 到 3，kind、reason、missing、frames 同单项。不可比或证据不足用 unknown，score 填0占位，说明缺失。")
            } else appendLine("先判断「${it.ordinaryTagName}」是否成立，再与标有该属性的${if (it.sequence.isEmpty()) "两张" else "两侧多帧"}门槛参考图比较。")
            appendLine("「$upper」代表最低可接受水准。${ThresholdBasis.prompt(it.upperReason)}")
            appendLine("「$lower」代表接近但仍低于门槛。${ThresholdBasis.prompt(it.lowerReason)}")
            if (it.supplements.isNotEmpty()) {
                appendLine("达标与略低的补充样例覆盖不同表现，按各自标注方向作为正例和反例。")
                if (it.supplements.any { ref -> ref.label.startsWith("优秀案例") }) {
                    appendLine("优秀案例只提示特别出彩的表现，不提高刚达标的最低标准。")
                }
                it.supplements.forEach { sample -> appendLine("「${sample.label}」的${ThresholdBasis.prompt(sample.reason)}") }
            }
            it.preferenceRule?.let { rule -> appendLine("用户已启用的辅助偏好：$rule。以两条样例标定实际门槛。") }
            if (it.ordinaryTagName == "纯欲") {
                appendLine("先看面容、眼神和清纯神态，再看反差。露肤只作辅助加分。")
            }
            if(com.blitz.downloader.model.CompositeScope.isGroup(it.ordinaryTagId)) return@forEach
            appendLine("首要表现低于刚达标样例或画面证据不足时，保留成立的普通标签。仅当「${it.ordinaryTagName}」已存在或本次建议且达到这组门槛时，才可将「夯」归因给它（thresholdTagId 填 ${it.ordinaryTagId}）。")
        }
        request.thresholds.firstOrNull()?.let {
            appendLine("夯 [ID: ${it.modifierTagId}] 最多返回一次。若有多组达标，选择当前视频画面依据最充分的一组作为唯一归因。无达标组时省略夯。action 填 add，changeReason 写清与该组门槛的比较，evidenceFrames 只引用当前视频。")
        }
    }

    private fun StringBuilder.common(request: TagSuggestionRequest) {
        if (request.tagVocabulary.any { it.name == ThresholdComparison.MODIFIER }) {
            appendCommonThresholdRules(request.commonThresholdRules)
        }
        appendLine()
        appendLine("【核心主体原则（宁缺毋滥）】")
        appendLine("- 严格主体显著：仅当该特征/风格为画面的核心主体、特写、主要镜头语言或突出视觉看点时才允许勾选。")
        appendLine("- 严禁过度打标：背景掠过、姿势模糊、画面占比极小、勉强沾边或缺乏清晰画面证据的一律严禁勾选。")
        appendLine("- 颜值类标签必须以清晰的人脸/正面特写为依据，若画面只有背影、远景或人脸模糊，绝不可给出颜值类建议。宁缺毋滥，宁可不选也不要误选。")
        appendLine()
    }

    private fun StringBuilder.existing(request: TagSuggestionRequest) {
        appendLine("【当前视频已有标签（包括下载时自动关联的收藏夹标签）】")
        if (request.existingTags.isEmpty()) {
            appendLine("暂无已有标签。")
        } else {
            request.existingTags.forEach {
                val category = it.parentTagId?.let { parent ->
                    val group = request.categoryOnlyGroups.firstOrNull { it.tagId == parent }
                    if (group != null) "（所属分类：${group.name}）"
                    else "（上级标签 ID: $parent，互斥分类: ${it.isExclusiveCategory}）"
                }.orEmpty()
                val role = if (it.isParent) "（父标签）" else ""
                appendLine("- [ID: ${it.tagId}] ${it.name}$role$category")
            }
            appendLine("已有标签是本条视频的上下文，可能需要纠正。若更符合另一个互斥标签，请明确提出 replace；若有清晰反差兼具证据，请提出 coexist 并解释依据。")
        }
        appendLine()
    }

    private fun StringBuilder.vocabulary(request: TagSuggestionRequest) {
        appendLine("【可选标签词表与分类规则】")
        appendLine("只输出命中的可选标签。仅作分类的标题只提供判断规则，子标签均不符合时整组留空。")
        appendLine()

        val vocabulary = request.tagVocabulary
        val parents = vocabulary.filter { it.isParent } + request.categoryOnlyGroups
        val categoryOnlyIds = request.categoryOnlyGroups.mapTo(mutableSetOf()) { it.tagId }
        val nonParents = vocabulary.filter { !it.isParent }
        val childrenByParentId = nonParents.filter { it.parentTagId != null }.groupBy { it.parentTagId!! }
        val standaloneTags = nonParents.filter { it.parentTagId == null }

        // 1. 主导风格分类（常规单选 + 反差兼具例外）
        val exclusiveParents = parents.filter { it.isExclusiveCategory }
        if (exclusiveParents.isNotEmpty()) {
            appendLine("--- 气质风格分类规则（主导单选原则与反差兼具例外） ---")
            exclusiveParents.forEach { parent ->
                val children = childrenByParentId[parent.tagId].orEmpty()
                appendLine("【分类：${parent.name}】（主导风格单选分类）：")
                appendLine("  * [常规约束]：互斥只约束该分类下并列的直属子标签。通常至多选 1 项最突出的子标签；都不显著时留空。")
                appendLine("  * [反差兼具例外]：当当前画面有充分、清晰的证据呈现强烈双重反差特质时（例如可爱的动作与甜美笑容在不同镜头中均十分突出），允许破例同时选择至多 2 项，并以 coexist 和 changeReason 明确说明各自证据。历史标签或样例可供参考，但缺少历史兼具案例不阻止当前有充分证据的共存建议。未见清晰双重特质时严禁随意多选。")
                if (children.isNotEmpty()) {
                    appendLine("  [具体子风格候选]：")
                    children.forEach { child ->
                        val descStr = if (child.description.isNotBlank()) "（说明：${child.description}）" else ""
                        appendLine("  - [ID: ${child.tagId}] ${child.name}$descStr（直属父标签：${parent.name}）")
                    }
                }
                val parentDescStr = if (parent.description.isNotBlank()) "（说明：${parent.description}）" else ""
                if (parent.tagId in categoryOnlyIds) {
                    appendLine("  仅作分类$parentDescStr。子标签均不匹配时整组留空。")
                } else {
                    appendLine("  [父标签与兜底]：")
                    appendLine("  - [ID: ${parent.tagId}] ${parent.name}$parentDescStr：若人物/画面整体符合该分类大类特征，但没有符合的具体子风格，可选择此父标签作为兜底项。命中子标签时保留已有父标签，App 会按标签关系自动补齐可用父标签。")
                }
                appendLine()
            }
        }

        // 2. 普通多选分类
        val normalParents = parents.filter { !it.isExclusiveCategory }
        if (normalParents.isNotEmpty()) {
            appendLine("--- 普通分类（可多选，仅选择特征显著的） ---")
            normalParents.forEach { parent ->
                val children = childrenByParentId[parent.tagId].orEmpty()
                val parentDesc = if (parent.description.isNotBlank()) " - 说明：${parent.description}" else ""
                val candidate = if (parent.tagId in categoryOnlyIds) "（仅作分类）" else "[ID: ${parent.tagId}]"
                appendLine("【分类：${parent.name}】$candidate$parentDesc")
                children.forEach { child ->
                    val descStr = if (child.description.isNotBlank()) "（说明：${child.description}）" else ""
                    appendLine("  - [ID: ${child.tagId}] ${child.name}$descStr（直属父标签：${parent.name}）")
                }
                appendLine()
            }
        }

        // 3. 独立标签
        if (standaloneTags.isNotEmpty()) {
            appendLine("--- 独立标签（可多选，仅选择特征显著的） ---")
            standaloneTags.forEach { tag ->
                val descStr = if (tag.description.isNotBlank()) "（说明：${tag.description}）" else ""
                appendLine("- [ID: ${tag.tagId}] ${tag.name}$descStr")
            }
            appendLine()
        }
    }

    private fun StringBuilder.personal(request: TagSuggestionRequest) {
        request.authorProfile?.takeIf { it.topTags.isNotEmpty() }?.let { profile ->
            val tagsSummary = profile.topTags.joinToString("、") { tag ->
                val ratioText = tag.ratio?.let { "占比 ${(it * 100).toInt()}%" } ?: "出现 ${tag.count} 次"
                "${tag.tagName} ($ratioText)"
            }
            appendLine("该视频作者的历史高频标签先验（该作者共有 ${profile.sampleCount} 个已下载视频，出现频率最高的目标标签为：$tagsSummary。")
            appendLine("**仅作先验参考，不能替代当前图片证据**——历史上常打某标签不代表这条视频也符合，必须以当前图片证据为准）：")
            appendLine()
        }
        request.preferenceProfileText?.takeIf { it.isNotBlank() }?.let { profileText ->
            appendLine("这是根据用户过往采纳/拒绝建议总结出的个人标签偏好，供参考：")
            appendLine(profileText)
            appendLine()
        }
        if (request.preferenceTextExamples.isNotEmpty()) {
            appendLine("【关联审核文本案例】仅在当前画面也有支持时采用。")
            request.preferenceTextExamples.forEach { example ->
                appendLine("文案：${example.desc}。人工采纳或补加：${example.acceptedTagNames.joinToString("、")}。人工拒绝：${example.rejectedTagNames.joinToString("、")}。")
            }
        }
        if (request.desc.isNotBlank()) appendLine("待分析视频文案：${request.desc}")
        appendLine("请严格按照给定的 JSON Schema 返回结果。")
    }

    private fun StringBuilder.focus(request: TagSuggestionRequest) {
        if (request.focusIds.isNotEmpty()) {
            appendLine(com.blitz.downloader.llm.providers.DiagnosticProtocol.task(request.focusIds.map { it.toString() }, toString()))
        }
    }

    /**
     * 解析 AI 建议返回的候选标签，并在客户端本地自动补齐父标签：
     * 1. 过滤不在词表 [allTags] 中的标签（防幻觉）；
     * 2. 对同一标签去重，取最高置信度并合并证据帧；
     * 3. 若命中子标签，根据子标签的 [TagEntity.parentId] / [TagEntity.parentTagName] 本地自动补齐父标签；
     *    父标签的置信度继承自子标签的最大置信度，证据帧取子标签证据帧的并集；
     * 4. 若模型直接返回父标签（如兜底项），保留父标签并合并证据帧。
     */
    fun resolveCandidatesWithParentHierarchy(
        rawCandidates: List<TagCandidate>,
        allTags: List<TagEntity>,
    ): List<TagCandidate> {
        val tagByName = allTags.associateBy { it.tagName }
        val tagById = allTags.filter { it.id > 0 }.associateBy { it.id }

        // 1. 过滤幻觉并校准 tagId 与 tagName
        val resolved = rawCandidates.mapNotNull { candidate ->
            val entity = (if (candidate.tagName.isNotBlank()) tagByName[candidate.tagName] else null)
                ?: tagById[candidate.tagId]
                ?: return@mapNotNull null
            if (!entity.enableAi || entity.categoryOnly) return@mapNotNull null
            candidate.copy(tagId = entity.id, tagName = entity.tagName)
        }

        // 2. 初步按 tagId 去重
        val candidateMap = resolved.groupBy { it.tagId }.mapValues { (_, items) ->
            val best = items.maxByOrNull { it.confidence } ?: items.first()
            val mergedFrames = items.flatMap { it.evidenceFrames }.distinct().sorted()
            best.copy(evidenceFrames = mergedFrames)
        }.toMutableMap()

        // 3. 本地自动补齐父标签
        for (candidate in candidateMap.values.toList()) {
            val entity = tagById[candidate.tagId] ?: continue
            if (entity.parentTagName.isBlank()) continue
            val parentEntity = tagByName[entity.parentTagName]?.takeIf { it.enableAi && !it.categoryOnly } ?: continue

            val existingParent = candidateMap[parentEntity.id]
            if (existingParent != null) {
                // 父标签已存在（可能是模型直接作为兜底项返回，或已被其他子标签补齐），合并置信度与证据帧
                candidateMap[parentEntity.id] = existingParent.copy(
                    confidence = maxOf(existingParent.confidence, candidate.confidence),
                    evidenceFrames = (existingParent.evidenceFrames + candidate.evidenceFrames).distinct().sorted(),
                )
            } else {
                // 补齐父标签
                candidateMap[parentEntity.id] = TagCandidate(
                    tagId = parentEntity.id,
                    confidence = candidate.confidence,
                    evidenceFrames = candidate.evidenceFrames,
                    tagName = parentEntity.tagName,
                )
            }
        }

        return candidateMap.values.toList()
    }

    private fun AuthorProfile.toContext(): AuthorProfileContext = AuthorProfileContext(
        sampleCount = sampleCount,
        topTags = topTags.map { AuthorTagContext(it.tagName, it.count, it.ratio) },
    )

    /**
     * 把一批同一视频的 [VideoTagFeedbackEntity]（`ACCEPTED`/`MISSED` 两类，代表最终确认的标签）
     * 转成一条 few-shot 样例。`tagIdToName` 用于把 `tagId` 换回可读的标签名。
     */
    fun toFewShotExample(desc: String, confirmedTagIds: List<Long>, tagIdToName: Map<Long, String>): FewShotExample =
        FewShotExample(desc = desc, confirmedTagNames = confirmedTagIds.mapNotNull { tagIdToName[it] })
}

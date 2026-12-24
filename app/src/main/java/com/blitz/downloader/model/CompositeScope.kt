package com.blitz.downloader.model

// 仅用于既有门槛资料表和学习任务的作用域键。不得写入标签名册、视频标签或外发词表。
object CompositeScope {
    const val KEY = -45L
    // −45 是已发布的通用范围，专属范围只从稳定的普通属性 ID 派生。
    fun isGroup(scope:Long?) = scope!=null && scope<=KEY
    fun forLead(id:Long):Long {
        require(id in 1..Long.MAX_VALUE+KEY)
        return KEY-id
    }
    fun lead(scope:Long?):Long? = scope?.takeIf { it<KEY }?.let { KEY-it }
    fun title(name:String) = "综合审美 · ${name}主导"
    const val NAME = "综合审美"
    const val GUIDE = "综合审美判断关注不同属性共同带来的整体吸引力。区分主导、辅助或共同主导，描述神态、造型、构图和姿态如何增强或削弱彼此。对照两侧的相似点及决定性差异，区分跨组合共性、特定风格和缺少对照的推测。不能以标签共现、固定比例、脸部占比或单项分数加权代替整体判断。单项首要条件仅适用于单项。"
    val modes = listOf("关闭","仅评估","参与建议")
}

package com.blitz.core.cloud

/** v1 完成标记中展示所需的字段，不代表私有备份可恢复。 */
data class PublicCommit(
    val schemaVersion: Int,
    val libraryId: String,
    val versionId: String,
    val sequence: Long,
    val parentVersionId: String?,
    val completedAt: Long,
    val catalog: Ref
) {
    val name get() = "$sequence-$versionId.json"

    fun check() {
        require(schemaVersion == 1 && safeId.matches(libraryId) && safeId.matches(versionId))
        require(sequence in 1 until Long.MAX_VALUE && completedAt > 0)
        if (sequence == 1L) require(parentVersionId == null)
        else require(safeId.matches(requireNotNull(parentVersionId)))
        require(catalog.path == "versions/$versionId/catalog.json")
        catalog.check()
        require(catalog.size <= MAX_CATALOG_BYTES)
    }
}

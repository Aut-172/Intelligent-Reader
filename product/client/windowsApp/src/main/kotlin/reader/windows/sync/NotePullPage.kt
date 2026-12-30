package reader.windows.sync

import reader.core.ShortNoteFeedChange

internal data class NotePullCheckpoint(
    val scope: String,
    val epoch: Long,
    val serverRevision: Long,
    val consumedRevision: Long,
    val cursor: String
)

internal data class NotePullPage(val checkpoint: NotePullCheckpoint, val changes: List<ShortNoteFeedChange>)

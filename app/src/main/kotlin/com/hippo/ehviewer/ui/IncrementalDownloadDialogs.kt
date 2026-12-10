// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.model.GalleryDetail
import com.ehviewer.core.ui.component.LabeledCheckbox
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalPreview
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.IncrementalStatus
import com.hippo.ehviewer.download.IncrementalStep
import com.hippo.ehviewer.download.isQueuedDownload
import com.hippo.ehviewer.ui.tools.DialogState
import kotlinx.coroutines.launch

@Composable
internal fun incrementalVersionActions(
    detail: GalleryDetail,
    resolve: suspend (GalleryVersionRef) -> List<GalleryVersionNode>,
): (GalleryVersionNode) -> (() -> Unit)? {
    val context = LocalContext.current
    val status by IncrementalDownload.state.collectAsState()
    var downloadUpdates by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { DownloadManager.notifyFlow.collect { downloadUpdates++ } }
    var shown by remember { mutableStateOf<GalleryVersionRef?>(null) }

    status?.takeIf { GalleryVersionRef(it.target.gid, it.target.token) == shown }?.let { current ->
        IncrementalTaskDialog(current) { shown = null }
    }

    // Observe the queue's notifications as well as preparation phases.
    return remember(detail, status, downloadUpdates, resolve, context) {
        { node ->
            val registered = DownloadManager.getDownloadInfo(node.ref.gid)
            val downloadState = DownloadManager.getDownloadState(node.ref.gid)
            when {
                status?.target?.let { it.gid == node.ref.gid && it.token == node.ref.token } == true && status?.active == true -> ({ shown = node.ref })
                canAttemptIncrementalDownload(node.ref, registered?.token, downloadState) -> (
                    {
                        val target = if (node.ref.gid == detail.gid) {
                            detail.galleryInfo
                        } else {
                            registered?.galleryInfo ?: BaseGalleryInfo(
                                gid = node.ref.gid,
                                token = checkNotNull(node.ref.token),
                                title = node.title,
                                titleJpn = node.titleJpn,
                                thumbKey = node.thumbKey,
                                posted = node.posted,
                                uploader = node.uploader,
                                pages = node.pages ?: 0,
                                category = EhUtils.getCategory(node.category),
                            )
                        }
                        if (IncrementalDownload.start(IncrementalRequest(target) { resolve(node.ref) })) {
                            shown = node.ref
                        } else {
                            Toast.makeText(context, R.string.incremental_task_busy, Toast.LENGTH_SHORT).show()
                        }
                    }
                    )
                else -> null
            }
        }
    }
}

internal fun canAttemptIncrementalDownload(ref: GalleryVersionRef, registeredToken: String?, state: Int): Boolean = ref.canRequest && (registeredToken == null || registeredToken == ref.token) && state != DownloadInfo.STATE_FINISH && !state.isQueuedDownload

private suspend fun startNormalVersionDownload(context: Context, labelDialog: DialogState, target: BaseGalleryInfo) {
    if (DownloadManager.containDownloadInfo(target.gid)) {
        with(context) { DownloadService.startRangeDownload(longArrayOf(target.gid)) }
    } else {
        val label = with(labelDialog) { selectNewDownloadLabel() }
        with(context) { DownloadService.startDownload(target, label) }
    }
}

@Composable
internal fun IncrementalTaskDialog(status: IncrementalStatus, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val labelDialog = remember { DialogState() }
    var choosingLabel by remember(status.target) { mutableStateOf(false) }
    Box { labelDialog.Place() }
    IncrementalProgressDialog(
        status,
        dismiss = dismiss,
        cancel = { IncrementalDownload.cancel(status) },
        choosingLabel = choosingLabel,
        continueDownload = { pause ->
            choosingLabel = true
            scope.launch {
                try {
                    val label = if (DownloadManager.containDownloadInfo(status.target.gid)) null else with(labelDialog) { selectNewDownloadLabel() }
                    if (IncrementalDownload.approve(status, label, pause)) {
                        runCatching { with(context) { DownloadService.keepIncrementalRunning() } }.onFailure { logcat(it) }
                    }
                } finally {
                    choosingLabel = false
                }
            }
        },
        normalDownload = {
            scope.launch {
                startNormalVersionDownload(context, labelDialog, status.target)
                dismiss()
            }
        },
    )
}

@Composable
internal fun IncrementalProgressDialog(
    status: IncrementalStatus,
    dismiss: () -> Unit,
    cancel: () -> Unit,
    galleryTitle: String = EhUtils.getSuitableTitle(status.target),
    choosingLabel: Boolean = false,
    continueDownload: (Boolean) -> Unit = {},
    normalDownload: () -> Unit,
) {
    var pause by remember(status.target) { mutableStateOf(false) }
    val preview = status.preview
    val reviewing = status.phase == IncrementalPhase.Review
    val ordinaryDownload = status.phase == IncrementalPhase.NoSource || status.phase == IncrementalPhase.NoMatch
    val dismissTask = {
        if (status.active && !status.canRunInBackground) cancel()
        dismiss()
    }
    AlertDialog(
        onDismissRequest = dismissTask,
        title = { Text(stringResource(R.string.incremental_download)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                IncrementalStepper(status.step)
                Column(
                    Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(galleryTitle, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (reviewing && preview != null) {
                        IncrementalPreviewContent(preview, pause, onPauseChange = { pause = it })
                    } else {
                        Text(
                            when (status.phase) {
                                IncrementalPhase.Versions -> stringResource(R.string.incremental_versions)
                                IncrementalPhase.Matching, IncrementalPhase.Review -> stringResource(R.string.incremental_matching)
                                IncrementalPhase.Rechecking -> stringResource(R.string.incremental_rechecking)
                                IncrementalPhase.Copying -> stringResource(R.string.incremental_copying, status.reused, status.planned)
                                IncrementalPhase.Queueing, IncrementalPhase.Queued -> stringResource(R.string.incremental_summary, status.reused, status.remaining)
                                IncrementalPhase.NoSource -> stringResource(R.string.incremental_no_source)
                                IncrementalPhase.NoMatch -> stringResource(R.string.incremental_no_match)
                                IncrementalPhase.Cancelled -> stringResource(R.string.incremental_cancelled, status.reused)
                                IncrementalPhase.Busy -> stringResource(R.string.incremental_busy)
                                IncrementalPhase.Failed -> stringResource(R.string.incremental_failed)
                            },
                        )
                        if (status.active) {
                            if (status.phase == IncrementalPhase.Copying && status.planned > 0) {
                                LinearProgressIndicator(progress = { status.reused.toFloat() / status.planned }, modifier = Modifier.fillMaxWidth())
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        status.detail?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        dismissButton = {
            when {
                status.canRunInBackground -> TextButton(onClick = dismiss) { Text(stringResource(R.string.incremental_run_in_background)) }
                status.active || ordinaryDownload -> TextButton(onClick = dismissTask) { Text(stringResource(android.R.string.cancel)) }
                else -> Unit
            }
        },
        confirmButton = {
            when {
                reviewing -> Button(
                    onClick = { continueDownload(pause) },
                    enabled = !choosingLabel && preview != null && (pause || preview.plannedWithoutPausing > 0),
                ) { Text(stringResource(R.string.incremental_continue)) }
                status.canRunInBackground -> TextButton(onClick = cancel) { Text(stringResource(android.R.string.cancel)) }
                ordinaryDownload -> Button(onClick = normalDownload) { Text(stringResource(R.string.incremental_normal)) }
                !status.active -> TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) }
                else -> Unit
            }
        },
    )
}

@Composable
private fun IncrementalStepper(current: IncrementalStep) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (step in IncrementalStep.entries) {
            val active = step == current
            Column(
                Modifier.weight(1f).semantics(mergeDescendants = true) { selected = active },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HorizontalDivider(
                    thickness = 3.dp,
                    color = if (step <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                )
                Text(
                    stringResource(
                        when (step) {
                            IncrementalStep.Prepare -> R.string.incremental_step_prepare
                            IncrementalStep.Preview -> R.string.incremental_step_preview
                            IncrementalStep.Execute -> R.string.incremental_step_execute
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun IncrementalPreviewContent(preview: IncrementalPreview, pause: Boolean, onPauseChange: (Boolean) -> Unit) {
    val planned = if (pause) preview.planned else preview.plannedWithoutPausing
    val statistics = listOf(
        R.string.incremental_preview_existing to preview.existing,
        R.string.incremental_preview_reuse to planned,
        R.string.incremental_preview_remaining to (preview.total - preview.existing - planned),
    )
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, count) in statistics) {
                Column(Modifier.weight(1f)) {
                    Text(count.toString(), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    for (source in preview.sources) {
        val state = stringResource(
            when (source.state) {
                DownloadInfo.STATE_FINISH -> R.string.download_state_finish
                DownloadInfo.STATE_WAIT -> R.string.download_state_wait
                DownloadInfo.STATE_DOWNLOAD -> R.string.download_state_downloading
                DownloadInfo.STATE_FAILED -> R.string.download_state_failed
                else -> R.string.download_state_none
            },
        )
        Text(
            stringResource(R.string.incremental_source_row, source.title, state),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (preview.sources.any { it.state.isQueuedDownload }) {
        LabeledCheckbox(
            modifier = Modifier.fillMaxWidth(),
            checked = pause,
            onCheckedChange = onPauseChange,
            label = stringResource(R.string.incremental_pause_sources),
        )
    }
}

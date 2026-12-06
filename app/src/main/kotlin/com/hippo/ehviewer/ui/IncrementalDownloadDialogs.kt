// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.IncrementalStatus
import com.hippo.ehviewer.download.isQueuedDownload
import com.hippo.ehviewer.ui.tools.DialogState
import kotlinx.coroutines.launch

@Composable
internal fun incrementalVersionActions(
    detail: GalleryDetail,
    relevant: Collection<GalleryVersionRef>,
    resolve: suspend (GalleryVersionRef) -> List<GalleryVersionNode>,
): (GalleryVersionNode) -> (() -> Unit)? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val labelDialog = remember { DialogState() }
    Box { labelDialog.Place() }
    val status by IncrementalDownload.state.collectAsState()
    var changes by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { DownloadManager.notifyFlow.collect { changes++ } }
    val local = remember(relevant, changes) {
        relevant.distinctBy { it.gid }.mapNotNull { ref ->
            DownloadManager.getDownloadInfo(ref.gid)?.takeIf { it.token == ref.token }
        }
    }
    var selection by remember { mutableStateOf<GalleryVersionNode?>(null) }
    var progress by remember { mutableStateOf(false) }

    selection?.let { node ->
        val target = if (node.ref.gid == detail.gid) {
            detail.galleryInfo
        } else {
            DownloadManager.getDownloadInfo(node.ref.gid)?.takeIf { it.token == node.ref.token }?.galleryInfo ?: BaseGalleryInfo(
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
        val sources = local.filterNot { it.gid == target.gid }
        var pause by remember(node.ref) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { selection = null },
            title = { Text(stringResource(R.string.incremental_download)) },
            text = {
                Column(
                    Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(EhUtils.getSuitableTitle(target), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.incremental_confirm))
                    for (source in sources) {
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
                            stringResource(R.string.incremental_source_row, EhUtils.getSuitableTitle(source), state),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (sources.any { it.state.isQueuedDownload }) {
                        LabeledCheckbox(
                            modifier = Modifier.fillMaxWidth(),
                            checked = pause,
                            onCheckedChange = { pause = it },
                            label = stringResource(R.string.incremental_pause_sources),
                        )
                    }
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { selection = null }) { Text(stringResource(android.R.string.cancel)) }
                    TextButton(onClick = {
                        selection = null
                        scope.launch { startNormalVersionDownload(context, labelDialog, target) }
                    }) { Text(stringResource(R.string.incremental_normal)) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = status?.active != true,
                    onClick = {
                        val pauseSources = pause
                        selection = null
                        scope.launch {
                            val label = if (DownloadManager.containDownloadInfo(target.gid)) null else with(labelDialog) { selectNewDownloadLabel() }
                            val request = IncrementalRequest(target, label, pauseSources) { resolve(node.ref) }
                            if (IncrementalDownload.start(request)) {
                                runCatching { with(context) { DownloadService.keepIncrementalRunning() } }.onFailure { logcat(it) }
                            }
                            progress = true
                        }
                    },
                ) { Text(stringResource(R.string.incremental_download)) }
            },
        )
    }

    status?.takeIf { progress }?.let { current ->
        IncrementalProgressDialog(
            current,
            dismiss = { progress = false },
            normalDownload = {
                progress = false
                scope.launch { startNormalVersionDownload(context, labelDialog, current.target) }
            },
        )
    }

    return { node ->
        val registered = DownloadManager.getDownloadInfo(node.ref.gid)
        val downloadState = DownloadManager.getDownloadState(node.ref.gid)
        when {
            status?.target?.gid == node.ref.gid && status?.active == true -> ({ progress = true })
            canAttemptIncrementalDownload(node.ref, registered?.token, downloadState) -> ({ selection = node })
            else -> null
        }
    }
}

internal fun canAttemptIncrementalDownload(ref: GalleryVersionRef, registeredToken: String?, state: Int): Boolean =
    ref.canRequest && (registeredToken == null || registeredToken == ref.token) && state != DownloadInfo.STATE_FINISH && !state.isQueuedDownload

internal suspend fun startNormalVersionDownload(context: Context, labelDialog: DialogState, target: BaseGalleryInfo) {
    if (DownloadManager.containDownloadInfo(target.gid)) {
        with(context) { DownloadService.startRangeDownload(longArrayOf(target.gid)) }
    } else {
        val label = with(labelDialog) { selectNewDownloadLabel() }
        with(context) { DownloadService.startDownload(target, label) }
    }
}

@Composable
internal fun IncrementalProgressDialog(
    status: IncrementalStatus,
    dismiss: () -> Unit,
    cancel: () -> Unit = IncrementalDownload::cancel,
    galleryTitle: String = EhUtils.getSuitableTitle(status.target),
    normalDownload: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.incremental_download)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(galleryTitle, style = MaterialTheme.typography.titleSmall)
                Text(
                    when (status.phase) {
                        IncrementalPhase.Versions -> stringResource(R.string.incremental_versions)
                        IncrementalPhase.Matching -> stringResource(R.string.incremental_matching)
                        IncrementalPhase.Copying -> stringResource(R.string.incremental_copying, status.reused, status.planned)
                        IncrementalPhase.Queueing, IncrementalPhase.Queued -> stringResource(R.string.incremental_summary, status.reused, status.remaining)
                        IncrementalPhase.NoMatch -> stringResource(R.string.incremental_no_match)
                        IncrementalPhase.Cancelled -> stringResource(R.string.incremental_cancelled, status.reused)
                        IncrementalPhase.Busy -> stringResource(R.string.incremental_busy)
                        IncrementalPhase.Failed -> stringResource(R.string.incremental_failed)
                    },
                )
                if (status.active) {
                    if (status.planned > 0 && status.phase == IncrementalPhase.Copying) {
                        LinearProgressIndicator(progress = { status.reused.toFloat() / status.planned }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                status.detail?.takeIf { status.phase == IncrementalPhase.Failed }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        dismissButton = {
            if (status.active || status.phase == IncrementalPhase.NoMatch) {
                TextButton(onClick = dismiss) {
                    Text(stringResource(if (status.active) R.string.incremental_run_in_background else R.string.incremental_close))
                }
            }
        },
        confirmButton = {
            when {
                status.active -> TextButton(onClick = cancel) { Text(stringResource(android.R.string.cancel)) }
                status.phase == IncrementalPhase.NoMatch -> TextButton(onClick = normalDownload) { Text(stringResource(R.string.incremental_normal)) }
                else -> TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) }
            }
        },
    )
}

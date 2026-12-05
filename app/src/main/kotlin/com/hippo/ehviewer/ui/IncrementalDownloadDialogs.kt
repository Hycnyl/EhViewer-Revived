// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.ui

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
import androidx.compose.runtime.DisposableEffect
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
import com.hippo.ehviewer.client.data.GalleryVersionChain
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.DownloadService
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalSourceIssue
import com.hippo.ehviewer.download.IncrementalStatus
import com.hippo.ehviewer.download.isQueuedDownload
import com.hippo.ehviewer.ui.tools.DialogState
import kotlinx.coroutines.launch

@Composable
internal fun incrementalVersionActions(
    detail: GalleryDetail,
    loadChain: suspend () -> GalleryVersionChain,
): (GalleryVersionNode) -> (() -> Unit)? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val labelDialog = remember { DialogState() }
    Box { labelDialog.Place() }
    val status by IncrementalDownload.state.collectAsState()
    var changes by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { DownloadManager.notifyFlow.collect { changes++ } }
    var visible by remember { mutableStateOf<GalleryVersionRef?>(null) }
    var busy by remember { mutableStateOf(false) }
    var choosingLabel by remember { mutableStateOf(false) }
    var pause by remember(visible) { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { visible?.let(IncrementalDownload::dismissBeforeConfirmation) }
    }

    fun dismiss() {
        visible?.let(IncrementalDownload::dismissBeforeConfirmation)
        visible = null
    }

    status?.takeIf { current -> visible?.let(current::isTarget) == true }?.let { current ->
        if (current.phase == IncrementalPhase.Confirming) {
            if (!choosingLabel) {
                val sources = current.sources.values.map { it.offer }
                val authorization = sources.filter { it.needsPause }.mapTo(mutableSetOf()) { it.ref }
                fun confirm(reuse: Boolean) {
                    val allowed = authorization.takeIf { pause }.orEmpty()
                    choosingLabel = true
                    scope.launch {
                        try {
                            val label = if (DownloadManager.containDownloadInfo(current.target.gid)) null else with(labelDialog) { selectNewDownloadLabel() }
                            val ref = GalleryVersionRef(current.target.gid, current.target.token)
                            if (IncrementalDownload.confirm(ref, label, allowed, reuseSources = reuse)) {
                                runCatching { with(context) { DownloadService.keepIncrementalRunning() } }.onFailure { logcat(it) }
                            }
                        } finally {
                            choosingLabel = false
                        }
                    }
                }

                AlertDialog(
                    onDismissRequest = ::dismiss,
                    title = { Text(stringResource(R.string.incremental_download)) },
                    text = {
                        Column(
                            Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(EhUtils.getSuitableTitle(current.target), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(if (sources.isEmpty()) R.string.incremental_no_sources else R.string.incremental_confirm))
                            for (source in sources) {
                                val state = stringResource(
                                    when (source.downloadState) {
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
                            if (authorization.isNotEmpty()) {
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
                            TextButton(onClick = ::dismiss) { Text(stringResource(android.R.string.cancel)) }
                            if (sources.isNotEmpty()) {
                                TextButton(onClick = { confirm(reuse = false) }) { Text(stringResource(R.string.incremental_normal)) }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { confirm(reuse = sources.isNotEmpty()) }) {
                            Text(stringResource(if (sources.isEmpty()) R.string.incremental_normal else R.string.incremental_download))
                        }
                    },
                )
            }
        } else if (!choosingLabel) {
            IncrementalProgressDialog(current, ::dismiss)
        }
    }

    if (busy) {
        AlertDialog(
            onDismissRequest = { busy = false },
            title = { Text(stringResource(R.string.incremental_download)) },
            text = { Text(stringResource(R.string.incremental_other_active)) },
            confirmButton = { TextButton(onClick = { busy = false }) { Text(stringResource(android.R.string.ok)) } },
        )
    }

    return remember(detail, status, changes, loadChain) {
        { node: GalleryVersionNode ->
            val registered = DownloadManager.getDownloadInfo(node.ref.gid)
            val downloadState = registered?.state ?: DownloadInfo.STATE_INVALID
            when {
                status?.isTarget(node.ref) == true && status?.active == true -> ({ visible = node.ref })
                !node.ref.canRequest || downloadState == DownloadInfo.STATE_FINISH || downloadState.isQueuedDownload -> null
                registered != null && registered.token != node.ref.token -> null
                else -> (
                    {
                        val target = if (node.ref.gid == detail.gid && node.ref.token == detail.token) {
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
                        if (IncrementalDownload.analyze(target, loadChain)) visible = node.ref else busy = true
                    }
                    )
            }
        }
    }
}

@Composable
internal fun IncrementalProgressDialog(status: IncrementalStatus, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.incremental_download)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(EhUtils.getSuitableTitle(status.target), style = MaterialTheme.typography.titleSmall)
                Text(
                    when (status.phase) {
                        IncrementalPhase.Versions, IncrementalPhase.Confirming -> stringResource(R.string.incremental_versions)
                        IncrementalPhase.Pausing -> stringResource(R.string.incremental_pausing)
                        IncrementalPhase.Metadata -> stringResource(R.string.incremental_metadata)
                        IncrementalPhase.Matching -> stringResource(R.string.incremental_matching)
                        IncrementalPhase.Copying -> stringResource(R.string.incremental_copying, status.reused, status.planned)
                        IncrementalPhase.Queueing -> stringResource(R.string.incremental_queueing)
                        IncrementalPhase.Queued -> {
                            val remaining = status.remaining
                            if (status.reused > 0 && remaining != null) {
                                stringResource(R.string.incremental_summary, status.reused, remaining)
                            } else {
                                stringResource(R.string.incremental_queued_without_reuse)
                            }
                        }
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
                } else {
                    val paused = status.sources.values.count { it.paused }
                    val busy = status.sources.values.count { IncrementalSourceIssue.Busy in it.issues }
                    if (paused > 0 || busy > 0) {
                        Text(stringResource(R.string.incremental_source_outcomes, paused, busy), style = MaterialTheme.typography.bodySmall)
                    }
                }
                status.detail?.takeIf { status.phase == IncrementalPhase.Failed }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        dismissButton = {
            if (status.active && status.phase != IncrementalPhase.Versions) {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.incremental_close)) }
            }
        },
        confirmButton = {
            if (status.active) {
                TextButton(onClick = IncrementalDownload::cancel) { Text(stringResource(android.R.string.cancel)) }
            } else {
                TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) }
            }
        },
    )
}

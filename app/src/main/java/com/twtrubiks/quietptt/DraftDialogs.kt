package com.twtrubiks.quietptt

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/**
 * 進發文頁、回文頁時這一份有草稿：「是否要恢復暫存內容「[preview]」？」。「好」[onRestore]、「刪除暫存」[onDelete]；
 * 點外面、返回鍵是這次不載入、草稿留著（[onDismiss]）。
 */
@Composable
fun RestoreDraftDialog(preview: String, onRestore: () -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("恢復內容") },
        text = { Text("是否要恢復暫存內容「$preview」？") },
        confirmButton = { TextButton(onClick = onRestore, modifier = Modifier.testTag("draft_restore")) { Text("好") } },
        dismissButton = { TextButton(onClick = onDelete, modifier = Modifier.testTag("draft_delete")) { Text("刪除暫存") } },
    )
}

/** 打了東西還沒送就要走：「要保留這份草稿嗎？」。「取消」留在這一頁（[onCancel]）、「捨棄草稿」[onDiscard]、「保留草稿」[onKeep]。 */
@Composable
fun KeepDraftDialog(onCancel: () -> Unit, onDiscard: () -> Unit, onKeep: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("離開") },
        text = { Text("要保留這份草稿嗎？下次打開時可以繼續編輯。") },
        confirmButton = {
            Row {
                TextButton(onClick = onDiscard, modifier = Modifier.testTag("draft_discard")) { Text("捨棄草稿") }
                TextButton(onClick = onKeep, modifier = Modifier.testTag("draft_keep")) { Text("保留草稿") }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

/** 沒有草稿的頁（編輯文章、寫信）打了東西就要走：說清楚會不見（[text]）。「取消」留在這一頁（[onCancel]）、[label] 才走（[onDiscard]）。 */
@Composable
fun DiscardDialog(text: String, label: String, tag: String, onCancel: () -> Unit, onDiscard: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("離開") },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDiscard, modifier = Modifier.testTag(tag)) { Text(label) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

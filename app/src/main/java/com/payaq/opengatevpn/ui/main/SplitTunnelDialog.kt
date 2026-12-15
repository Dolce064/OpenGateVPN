package com.payaq.opengatevpn.ui.main

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.payaq.opengatevpn.data.vpn.SplitTunnelSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SplitTunnelDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(SplitTunnelSettings.mode(context)) }
    var selected by remember { mutableStateOf(SplitTunnelSettings.packages(context)) }
    var apps by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            pm.queryIntentActivities(intent, 0).map {
                it.activityInfo.packageName to it.loadLabel(pm).toString()
            }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
        }
        loading = false
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Split tunneling") },
        text = {
            Column {
                listOf("all" to "All apps", "include" to "Only selected apps",
                    "exclude" to "Exclude selected apps").forEach { (value, label) ->
                    Row(Modifier.fillMaxWidth().clickable { mode = value },
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = mode == value, onClick = { mode = value })
                        Text(label)
                    }
                }
                if (mode != "all") {
                    if (loading) CircularProgressIndicator()
                    else LazyColumn(Modifier.heightIn(max = 250.dp)) {
                        items(apps, key = { it.first }) { (pkg, label) ->
                            Row(Modifier.fillMaxWidth().clickable {
                                selected = if (pkg in selected) selected - pkg else selected + pkg
                            }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = pkg in selected, onCheckedChange = { checked ->
                                    selected = if (checked) selected + pkg else selected - pkg
                                })
                                Column { Text(label); Text(pkg, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
                Text("Applies on next connection.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = mode != "include" || (!loading && apps.any { it.first in selected }),
                onClick = {
                    SplitTunnelSettings.save(context, mode, selected)
                    onDismiss()
                }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

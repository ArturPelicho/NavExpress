package app.navexpress.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.navexpress.Link
import app.navexpress.LinkStatus
import app.navexpress.R
import app.navexpress.TuneLog
import java.io.File

/** Diagnóstico → Afinação: record the engine tuning log, the live throttle test, and the saved logs. */
@Composable
fun TuneScreen() {
    val ctx = LocalContext.current
    val rec by TuneLog.state.collectAsStateWithLifecycle()
    val cells by TuneLog.cells.collectAsStateWithLifecycle()
    val files by TuneLog.files.collectAsStateWithLifecycle()
    val t by Link.telemetry.collectAsStateWithLifecycle()
    val status by Link.status.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { TuneLog.refresh(ctx) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
        Section(stringResource(R.string.tune_title)) {
            Text(stringResource(R.string.tune_intro), color = Palette.label, fontSize = 13.sp)
            val r = rec
            if (r == null) {
                Button(onClick = { TuneLog.start(ctx) }) { Text(stringResource(R.string.tune_start)) }
                if (status != LinkStatus.CONNECTED) Text(stringResource(R.string.tune_no_board), color = Palette.orange, fontSize = 13.sp)
            } else {
                val secs = (System.currentTimeMillis() - r.startedMs) / 1000
                KeyValue(stringResource(R.string.tune_recording), String.format("%d:%02d · %d", secs / 60, secs % 60, r.rows), Palette.red)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { TuneLog.mark() }) { Text(stringResource(R.string.tune_mark, r.mark + 1)) }
                    OutlinedButton(onClick = { TuneLog.stop(ctx) }) { Text(stringResource(R.string.tune_stop)) }
                }
                Text(stringResource(R.string.tune_mark_hint), color = Palette.label, fontSize = 12.sp)
            }
        }
        Section(stringResource(R.string.tune_now)) {
            KeyValue("RPM", "${t?.rpm ?: "--"}")
            KeyValue(stringResource(R.string.tune_throttle), "${fmt(t?.throttlePct, 1)} %")
            KeyValue(stringResource(R.string.tune_map), "${fmt(t?.mapKpa, 0)} kPa")
            KeyValue(stringResource(R.string.tune_baro), "${fmt(t?.baroKpa, 0)} kPa")
            KeyValue("INJ", fmt(t?.inj, 2))
            KeyValue("O2", "${fmt(t?.o2V, 2)} V")
        }
        Section(stringResource(R.string.tune_test_title)) {
            Text(stringResource(R.string.tune_test_hint, TuneLog.LIMIT_KPA.toInt()), color = Palette.label, fontSize = 13.sp)
            Row(Modifier.fillMaxWidth()) {
                Cell(stringResource(R.string.tune_col_rpm), Palette.label, bold = true)
                Cell(stringResource(R.string.tune_col_half), Palette.label, bold = true)
                Cell(stringResource(R.string.tune_col_full), Palette.label, bold = true)
                Cell(stringResource(R.string.tune_col_diff), Palette.label, bold = true)
            }
            TuneLog.RPM_POINTS.forEachIndexed { p, rpm ->
                val half = cells[p][0]
                val full = cells[p][1]
                val d = TuneLog.difference(cells, p)
                Row(Modifier.fillMaxWidth()) {
                    Cell("$rpm", Palette.text)
                    Cell(cellText(half.meanKpa, half.seconds), if (half.n > 0) Palette.text else Palette.dim)
                    Cell(cellText(full.meanKpa, full.seconds), if (full.n > 0) Palette.text else Palette.dim)
                    Cell(if (d == null) "--" else String.format("%+.1f kPa", d),
                        when { d == null -> Palette.dim; d <= TuneLog.LIMIT_KPA -> Palette.green; else -> Palette.orange })
                }
            }
            Text(stringResource(R.string.tune_test_legend), color = Palette.label, fontSize = 12.sp)
        }
        Section(stringResource(R.string.tune_files)) {
            if (files.isEmpty()) Text(stringResource(R.string.tune_files_none), color = Palette.dim, fontSize = 13.sp)
            files.forEach { f ->
                val live = rec?.file == f
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name.removePrefix("navexpress-afinacao-").removeSuffix(".csv"), color = Palette.text, fontSize = 14.sp)
                        Text(String.format("%.1f MB", f.length() / 1_048_576.0) +
                            if (live) " · " + stringResource(R.string.tune_recording) else "", color = Palette.label, fontSize = 12.sp)
                    }
                    TextButton(enabled = !live, onClick = { share(ctx, f) }) { Text(stringResource(R.string.tune_share)) }
                    TextButton(enabled = !live, onClick = { TuneLog.delete(ctx, f) }) { Text(stringResource(R.string.tune_delete), color = Palette.red) }
                }
            }
        }
    }
}

private fun cellText(kpa: Double?, s: Double) = if (kpa == null) "--" else String.format("%.0f kPa · %.0f s", kpa, s)

@Composable
private fun androidx.compose.foundation.layout.RowScope.Cell(text: String, color: Color, bold: Boolean = false) =
    Text(text, color = color, fontSize = 13.sp, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        modifier = Modifier.weight(1f).padding(vertical = 2.dp))

/** Sends the CSV to another app (Drive, e-mail, WhatsApp...). */
private fun share(ctx: Context, f: File) {
    runCatching {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val copy = File(dir, f.name).also { f.copyTo(it, overwrite = true) }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", copy)
        val send = Intent(Intent.ACTION_SEND).setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, f.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, ctx.getString(R.string.tune_share)))
    }.onFailure { Toast.makeText(ctx, ctx.getString(R.string.tune_share_failed), Toast.LENGTH_SHORT).show() }
}

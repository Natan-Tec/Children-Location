package com.natantec.childrenlocation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(val build: Int, val tag: String, val url: String, val sizeBytes: Long)

/**
 * Atualização pelo próprio app: consulta os Releases do GitHub, baixa o APK e abre o instalador do Android.
 * O número do build (versionCode) é o mesmo número que vai na tag do release (v0.2.0-pre.N).
 * O Android sempre pede uma confirmação para instalar: não existe atualização 100% silenciosa
 * sem ser app do sistema. Como todos os APKs usam a mesma chave de assinatura, a instalação
 * é feita por cima, sem desinstalar e sem perder o pareamento.
 */
object Updater {
    private const val API = "https://api.github.com/repos/Natan-Tec/Children-Location/releases?per_page=15"

    fun currentBuild(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return PackageInfoCompat.getLongVersionCode(pi)
    }

    fun versionName(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"

    /** O release com o maior número de build (pré-lançamentos incluídos), ou null se não achar. */
    suspend fun latest(): UpdateInfo? = withContext(Dispatchers.IO) {
        val conn = URL(API).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "ChildrenLocation")
            if (conn.responseCode != 200) return@withContext null
            val arr = JSONArray(conn.inputStream.bufferedReader().readText())
            var best: UpdateInfo? = null
            for (i in 0 until arr.length()) {
                val rel = arr.getJSONObject(i)
                if (rel.optBoolean("draft")) continue
                val tag = rel.optString("tag_name")
                val build = Regex("(\\d+)$").find(tag)?.value?.toIntOrNull() ?: continue
                val assets = rel.optJSONArray("assets") ?: continue
                var url: String? = null
                var size = 0L
                for (j in 0 until assets.length()) {
                    val a = assets.getJSONObject(j)
                    if (a.optString("name").endsWith(".apk")) {
                        url = a.optString("browser_download_url")
                        size = a.optLong("size")
                        break
                    }
                }
                if (url == null) continue
                val current = best
                if (current == null || build > current.build) best = UpdateInfo(build, tag, url, size)
            }
            best
        } finally {
            conn.disconnect()
        }
    }

    /** Baixa o APK para a pasta de cache e confere o tamanho (evita instalar arquivo cortado). */
    suspend fun download(ctx: Context, info: UpdateInfo, onProgress: (Int) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "update.apk")
            if (out.exists()) out.delete()
            val conn = URL(info.url).openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.setRequestProperty("User-Agent", "ChildrenLocation")
                if (conn.responseCode != 200) error("Falha no download (${conn.responseCode})")
                val total = if (info.sizeBytes > 0) info.sizeBytes else conn.contentLengthLong
                var sum = 0L
                var last = -1
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var read = input.read(buf)
                        while (read >= 0) {
                            output.write(buf, 0, read)
                            sum += read
                            if (total > 0) {
                                val pct = (sum * 100 / total).toInt()
                                if (pct != last) { last = pct; onProgress(pct) }
                            }
                            read = input.read(buf)
                        }
                    }
                }
                if (info.sizeBytes > 0 && out.length() != info.sizeBytes) {
                    out.delete()
                    error("Download incompleto. Tente de novo.")
                }
            } finally {
                conn.disconnect()
            }
            out
        }

    /**
     * Abre o instalador do Android. Devolve false se o app ainda não tem permissão de instalar
     * apps (nesse caso abre a tela de ajuste, e a pessoa toca em "Atualizar" de novo).
     */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        return true
    }
}

/** Faixa que aparece quando existe um build mais novo nos Releases. */
@Composable
fun UpdateBanner() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<UpdateInfo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var msg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val found = runCatching { Updater.latest() }.getOrNull()
        if (found != null && found.build > Updater.currentBuild(ctx)) info = found
    }

    val i = info ?: return
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text("Nova versão disponível (build ${i.build})", style = MaterialTheme.typography.titleSmall)
            Text(
                "A atualização é instalada por cima, sem perder nada. O Android vai pedir uma confirmação.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = {
                    busy = true
                    msg = null
                    progress = 0
                    scope.launch {
                        try {
                            val file = Updater.download(ctx, i) { progress = it }
                            if (!Updater.install(ctx, file)) {
                                msg = "Permita instalar apps por este app e toque em Atualizar de novo."
                            }
                        } catch (e: Exception) {
                            msg = friendlyError(e)
                        }
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.padding(top = 8.dp),
            ) { Text(if (busy) "Baixando… $progress%" else "Atualizar agora") }
            msg?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp)) }
        }
    }
}

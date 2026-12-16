package io.github.ariinyume.morimod.ui.screens

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ariinyume.morimod.config.ConfigBus
import io.github.ariinyume.morimod.status.HostStatusReceiver
import io.github.ariinyume.morimod.ui.MoriViewModel
import io.github.ariinyume.morimod.ui.S
import io.github.ariinyume.morimod.ui.components.CardTone
import io.github.ariinyume.morimod.ui.components.MoriCard
import io.github.ariinyume.morimod.ui.components.MoriSwitch
import io.github.ariinyume.morimod.ui.components.MoriTopBar
import io.github.ariinyume.morimod.ui.components.SectionHeader
import io.github.ariinyume.morimod.ui.components.Space
import io.github.ariinyume.morimod.util.XPrefs
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * PDF 页图离线缓存管理页（v0.2.12 原型 / v0.2.13 开关与分组）：
 * 页图缓存开关 + 「已联网」假状态开关 + 缓存管理（按 RJ 号折叠为文件夹，
 * 支持输入完整 RJ 号筛选，点进文件夹后查看/删除该 RJ 下的缓存 PDF）。
 *
 * <p>数据来源：宿主 PdfPageCache 写 index.json 后广播 PDF_INDEX；模块侧清单接收器
 * 落到自己的 prefs，这里轮询读取（宿主清理完成后会再广播一次刷新）。
 */
@Composable
internal fun PdfCacheScreen(
    vm: MoriViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    var indexJson by remember { mutableStateOf(readIndex(ctx)) }
    var query by remember { mutableStateOf("") }
    var openedWorkno by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        ConfigBus.requestPdfIndex(ctx)
        while (true) {
            delay(700)
            val s = readIndex(ctx)
            if (s != indexJson) indexJson = s
        }
    }
    val items = remember(indexJson) { parseItems(indexJson) }
    val folders = remember(items) {
        items.groupBy { it.workno }
            .map { (workno, list) -> PdfCacheFolder(workno, list) }
            .sortedBy { it.workno }
    }
    val filter = query.trim().uppercase()
    val visibleFolders = remember(folders, filter) {
        if (filter.isEmpty()) folders else folders.filter { it.workno.uppercase() == filter }
    }
    val currentFolder = openedWorkno?.let { w -> folders.firstOrNull { it.workno == w } }

    Column(modifier = modifier.fillMaxSize()) {
        MoriTopBar(
            title = S.ITEM_PDF_CACHE,
            onBack = onBack,
            titleTop = 30.dp,
            titleBottom = 30.dp,
            padV = 0.dp,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 40.dp),
        ) {
            item {
                val cfg = vm.config
                MoriCard(
                    modifier = Modifier.padding(horizontal = Space.ScreenH),
                    tone = CardTone.FILLED,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = S.ITEM_PDF_CACHE,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        MoriSwitch(
                            checked = cfg.pdfCache,
                            onCheckedChange = { vm.setPdfCache(it) },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = S.ITEM_PDF_CACHE_SUM,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 14.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = S.PDF_NET_SPOOF,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        MoriSwitch(
                            checked = cfg.pdfNetSpoof,
                            onCheckedChange = { vm.setPdfNetSpoof(it) },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = S.PDF_NET_SPOOF_SUM,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (currentFolder != null) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Space.ScreenH)
                            .padding(top = Space.GroupGap),
                    ) {
                        TextButton(
                            onClick = { openedWorkno = null },
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(S.PDF_CACHE_BACK)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = currentFolder.workno,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = folderSummary(currentFolder),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item { Spacer(Modifier.height(Space.SectionGap)) }
                items(currentFolder.items, key = { it.key }) { item ->
                    PdfFileCard(item = item, onDelete = { vm.clearPdfCache(item.key) })
                }
            } else {
                item {
                    SectionHeader(
                        text = S.PDF_CACHE_MANAGE,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Space.ScreenH),
                        placeholder = { Text(S.PDF_CACHE_SEARCH_HINT) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                            )
                        },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large,
                    )
                }
                item { Spacer(Modifier.height(Space.SectionGap)) }

                if (items.isEmpty()) {
                    item {
                        MoriCard(
                            modifier = Modifier.padding(horizontal = Space.ScreenH),
                            tone = CardTone.FILLED,
                        ) {
                            Text(
                                text = S.PDF_CACHE_EMPTY,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else if (visibleFolders.isEmpty()) {
                    item {
                        MoriCard(
                            modifier = Modifier.padding(horizontal = Space.ScreenH),
                            tone = CardTone.FILLED,
                        ) {
                            Text(
                                text = S.PDF_CACHE_NO_MATCH,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(visibleFolders, key = { it.workno }) { folder ->
                        MoriCard(
                            modifier = Modifier
                                .padding(horizontal = Space.ScreenH)
                                .padding(bottom = Space.CardGap),
                            tone = CardTone.FILLED,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openedWorkno = folder.workno },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp),
                                )
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = folder.workno,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = folderSummary(folder),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfFileCard(item: PdfCacheItem, onDelete: () -> Unit) {
    MoriCard(
        modifier = Modifier
            .padding(horizontal = Space.ScreenH)
            .padding(bottom = Space.CardGap),
        tone = CardTone.FILLED,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${item.pages} ${S.PDF_CACHE_PAGES_UNIT}" +
                            if (item.bytes > 0) {
                                " · " + String.format("%.1f MB", item.bytes / 1048576.0)
                            } else {
                                ""
                            },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onDelete) {
                Text(
                    text = S.PDF_CACHE_DELETE,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun folderSummary(folder: PdfCacheFolder): String {
    val pages = folder.items.sumOf { it.pages }
    val bytes = folder.items.sumOf { it.bytes }
    return "${folder.items.size} ${S.PDF_CACHE_FILES_UNIT} · $pages ${S.PDF_CACHE_PAGES_UNIT}" +
            if (bytes > 0) " · " + String.format("%.1f MB", bytes / 1048576.0) else ""
}

private data class PdfCacheItem(
    val key: String,
    val workno: String,
    val title: String,
    val pages: Int,
    val bytes: Long,
)

private data class PdfCacheFolder(
    val workno: String,
    val items: List<PdfCacheItem>,
)

private fun readIndex(ctx: Context): String = try {
    XPrefs.getString(ctx, HostStatusReceiver.PREFS, HostStatusReceiver.K_PDF_INDEX, "") ?: ""
} catch (t: Throwable) {
    ""
}

private fun parseItems(json: String): List<PdfCacheItem> {
    if (json.isBlank()) return emptyList()
    return try {
        val entries = JSONObject(json).optJSONObject("entries") ?: return emptyList()
        val out = ArrayList<PdfCacheItem>()
        val it = entries.keys()
        while (it.hasNext()) {
            val k = it.next()
            val e = entries.optJSONObject(k) ?: continue
            out.add(
                PdfCacheItem(
                    key = k,
                    workno = e.optString("workno", ""),
                    title = e.optString("title", k),
                    pages = e.optJSONArray("pages")?.length() ?: 0,
                    bytes = e.optLong("bytes", 0L),
                )
            )
        }
        out.sortedWith(compareBy({ it.workno }, { it.title }))
    } catch (t: Throwable) {
        emptyList()
    }
}

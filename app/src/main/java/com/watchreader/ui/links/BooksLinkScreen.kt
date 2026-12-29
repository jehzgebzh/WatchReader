package com.watchreader.ui.links

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchToastBanner
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.server.QrCodeGenerator
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val BOOKS_LINK_LABEL = "书籍"
private const val BOOKS_LINK_URL = "https://wwbij.lanzoul.com/igLou4l25tkh"

/**
 * Dedicated standalone "书籍" link display page:
 * - Displays the user-provided link with a phone-scannable QR code and 1-tap clipboard copy.
 * - Pure display only (never auto-opens inside the watch WebView).
 * - Adapts safely to both round (down to 192dp) and square watch screens with crown scrolling.
 */
@Composable
fun BooksLinkScreen(
    readerPreferences: ReaderPreferences,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var copiedToast by remember { mutableStateOf<String?>(null) }

    val qrBitmap by produceState<Bitmap?>(initialValue = null, BOOKS_LINK_URL) {
        value = withContext(Dispatchers.Default) {
            QrCodeGenerator.generateBitmap(BOOKS_LINK_URL, sizePx = 320)
        }
    }

    LaunchedEffect(copiedToast) {
        if (copiedToast != null) {
            delay(2200)
            copiedToast = null
        }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    val s = latestSettings
                    s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    val qrSizeDp = remember(shapeSpec.screenWidthDp, shapeSpec.isRound) {
        val avail = shapeSpec.screenWidthDp - (shapeSpec.listHorizontalDp.value * 2f) - 28f
        avail.coerceIn(96f, 136f).dp
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 20.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = BOOKS_LINK_LABEL,
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            if (copiedToast != null) {
                item(key = "toast") {
                    WatchToastBanner(
                        text = copiedToast.orEmpty(),
                        isAccent = true,
                        slideFromTop = true,
                        lowSpec = lowSpec,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            item(key = "qr_card") {
                IosTactileCard(
                    accentGlow = WatchPalette.AccentAmber,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "手机扫码打开 · $BOOKS_LINK_LABEL",
                            color = WatchPalette.AccentAmber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        val bmp = qrBitmap
                        if (bmp != null) {
                            Box(
                                modifier = Modifier
                                    .size(qrSizeDp + 10.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White)
                                    .border(1.dp, WatchPalette.GlassBorderSubtle, RoundedCornerShape(10.dp))
                                    .padding(5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "$BOOKS_LINK_LABEL 二维码",
                                    modifier = Modifier.size(qrSizeDp)
                                )
                            }
                        } else {
                            Text(
                                text = "正在生成二维码...",
                                color = WatchPalette.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            item(key = "link_card") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = BOOKS_LINK_LABEL,
                        color = WatchPalette.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "更多源下载此链接（不可用请在0o0联系陈也）",
                        color = WatchPalette.AccentAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 15.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = BOOKS_LINK_URL,
                        color = WatchPalette.AccentBlue,
                        fontSize = 10.5.sp,
                        lineHeight = 14.5.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "纯展示页面，不内嵌跳转；可手机扫码或一键复制链接。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    CompactActionPill(
                        text = "复制链接",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            copyBooksLinkToClipboard(context, BOOKS_LINK_LABEL, BOOKS_LINK_URL)
                            copiedToast = "已复制「$BOOKS_LINK_LABEL」链接"
                            if (latestSettings.crownHapticsEnabled) {
                                CrownHaptics.tickPageTurn(context)
                            }
                        }
                    )
                }
            }
        }
    }
}

private fun copyBooksLinkToClipboard(context: Context, label: String, text: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

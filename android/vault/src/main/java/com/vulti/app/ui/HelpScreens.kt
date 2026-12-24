// Settings, About (APP-UI.md "Settings"): Docs, Privacy and Terms, the
// site's pages (HelpPages) drawn in the app's own style, and Version.
@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.vulti.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.vulti.app.BuildConfig
import com.vulti.engine.HelpPages
import com.vulti.engine.HelpPages.Block
import com.vulti.engine.HelpPages.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.vulti.engine.tr

/** The version and build, as "26.5 (5)": Settings, About, and the foot of the locked home. */
internal val appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

/** The About section: the last of Settings. */
@Composable
internal fun AboutSection(a: Actions) {
    SectionHeader(tr("About"))
    for ((label, kind) in listOf(tr("Docs") to Kind.DOCS, tr("Privacy") to Kind.PRIVACY, tr("Terms") to Kind.TERMS)) {
        ListItem(
            headlineContent = { Text(label) },
            trailingContent = { Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
            modifier = Modifier.clickable { a.openHelp(kind) }.padding(horizontal = 8.dp),
        )
    }
    ListItem(
        headlineContent = { Text(tr("Version")) },
        trailingContent = {
            Text(appVersion, style = MaterialTheme.typography.bodyLarge)
        },
        modifier = Modifier.padding(horizontal = 8.dp),
    )
}

// ------------------------------------------------------------- the copy

/** The pages for the whole process: the copy on the device, replaced by a download in the background. */
private object HelpStore {
    var help by mutableStateOf<HelpPages.Help?>(null)
    /** No copy and the download failed. */
    var failed by mutableStateOf(false)
    private var running = false
    private val scope = MainScope()

    /** Reads the kept copy, then downloads a newer one ([refresh], or with no copy yet). */
    fun open(dir: File, refresh: Boolean) {
        if (running || (help != null && !refresh)) return
        running = true
        failed = false
        scope.launch {
            if (help == null) help = withContext(Dispatchers.IO) { HelpPages.cached(dir) }
            try { help = withContext(Dispatchers.IO) { HelpPages.download(dir) } }
            catch (e: Exception) { if (help == null) failed = true }
            running = false
        }
    }

    /** Screenshots already loaded, by address (about 24 MB at most). */
    val images = object : android.util.LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
}

/** One screenshot, scaled down to about [maxWidth] pixels. Null on any failure. */
private fun loadImage(url: String, maxWidth: Int): ImageBitmap? = try {
    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
    try {
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        if (c.responseCode != 200) null else {
            val bytes = c.inputStream.use { it.readBytes() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?.asImageBitmap()
        }
    } finally { c.disconnect() }
} catch (e: Exception) { null }

// ------------------------------------------------------------ the screens

/** Docs, Privacy or Terms; [topic]: one Docs topic. */
@Composable
internal fun HelpScreen(kind: Kind, topic: String?, a: Actions) {
    val context = LocalContext.current
    val dir = remember { File(context.cacheDir, "help") }
    // Opened from Settings: a newer copy is fetched in the background.
    LaunchedEffect(Unit) { HelpStore.open(dir, refresh = topic == null) }
    val help = HelpStore.help
    val t = topic?.let { help?.topic(it) }
    val page = when (kind) { Kind.PRIVACY -> help?.privacy; Kind.TERMS -> help?.terms; Kind.DOCS -> null }
    val title = when {
        t != null -> t.title
        page != null -> page.title
        kind == Kind.DOCS && help != null -> help.title
        else -> when (kind) { Kind.DOCS -> tr("Docs"); Kind.PRIVACY -> tr("Privacy"); Kind.TERMS -> tr("Terms") }
    }
    val follow = { link: String -> followLink(link, a) }
    Scaffold(topBar = { TopAppBar(title = { Text(title) }, navigationIcon = { BackArrow(a) }) }) { padding ->
        val body = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
        when {
            help == null && HelpStore.failed -> Column(body.padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically)) {
                Hint(tr("Couldn't load. Check the connection."))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Primary(tr("Try again"), { HelpStore.open(dir, refresh = true) })
                    Secondary(tr("Open in browser"), { a.openSite(browserPage(kind)) })
                }
            }
            help == null -> Box(body, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            t != null -> TopicPage(t, follow, body)
            page != null -> LegalPage(page, follow, body)
            else -> DocsList(help, a, body)
        }
    }
}

private fun browserPage(kind: Kind) = when (kind) {
    Kind.DOCS -> HelpPages.DOCS_PAGE
    Kind.PRIVACY -> HelpPages.BASE + "privacy.html"
    Kind.TERMS -> HelpPages.BASE + "terms.html"
}

/** "#id" another topic, "privacy" and "terms" those pages, anything else the browser. */
private fun followLink(link: String, a: Actions) = when {
    link.startsWith("#") -> a.openHelp(Kind.DOCS, link.drop(1))
    link == "privacy" -> a.openHelp(Kind.PRIVACY)
    link == "terms" -> a.openHelp(Kind.TERMS)
    link.contains(':') -> a.openSite(link)
    else -> a.openSite(HelpPages.BASE + link)
}

/** The topics under their group names, with the line under the title. */
@Composable
private fun DocsList(help: HelpPages.Help, a: Actions, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        Text(help.intro, Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((group, topics) in help.groups) {
            SectionHeader(group)
            topics.forEach { t ->
                ListItem(
                    headlineContent = { Text(t.title) },
                    trailingContent = { Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    modifier = Modifier.clickable { a.openHelp(Kind.DOCS, t.id) }.padding(horizontal = 8.dp),
                )
            }
        }
    }
}

/** A topic: what it is, How to use, the screenshot, and How it works folded shut. */
@Composable
private fun TopicPage(t: HelpPages.Topic, follow: (String) -> Unit, modifier: Modifier) {
    var open by remember(t.id) { mutableStateOf(false) }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(rich(t.desc, follow), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Heading(tr("How to use"))
        Blocks(t.use, follow)
        t.image?.let { HelpImage(it) }
        if (t.tech.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { open = !open }.padding(top = 16.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(tr("How it works"), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Icon(Icons.Chevron, contentDescription = if (open) tr("Hide") else tr("Show"),
                    Modifier.rotate(if (open) 90f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open) Blocks(t.tech, follow)
        }
    }
}

/** Privacy or Terms: the opening lines, the date, the site's note, then the text. */
@Composable
private fun LegalPage(p: HelpPages.Page, follow: (String) -> Unit, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        p.intro.forEach { Text(rich(it, follow), style = MaterialTheme.typography.bodyLarge) }
        if (p.updated.isNotEmpty()) {
            Text(if (p.updated.startsWith("Last updated")) p.updated else tr("Last updated {0}", p.updated),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        p.note?.let { note ->
            RowCard { Text(rich(note, follow), Modifier.padding(Gutter), style = MaterialTheme.typography.bodyMedium) }
        }
        Blocks(p.body, follow)
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, Modifier.padding(top = 16.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun Blocks(blocks: List<Block>, follow: (String) -> Unit) {
    blocks.forEach { b ->
        when (b) {
            is Block.Heading -> Heading(b.text)
            is Block.Para -> Text(rich(b.text, follow), style = MaterialTheme.typography.bodyLarge)
            is Block.Bullets -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                b.items.forEachIndexed { i, item ->
                    Row {
                        Text(if (b.ordered) "${i + 1}." else "•", Modifier.widthIn(min = 24.dp),
                            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(rich(item, follow), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            // One card per row: the first cell its title, then "Head: value".
            is Block.Table -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                b.rows.forEach { row ->
                    RowCard {
                        Column(Modifier.padding(Gutter), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            row.firstOrNull()?.let {
                                Text(rich(it, follow), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                            }
                            val muted = MaterialTheme.colorScheme.onSurfaceVariant
                            row.drop(1).forEachIndexed { i, cell ->
                                val head = b.head.getOrNull(i + 1)
                                Text(buildAnnotatedString {
                                    if (!head.isNullOrEmpty()) withStyle(SpanStyle(color = muted)) { append("$head: ") }
                                    append(rich(cell, follow))
                                }, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** **bold**, `code` on a faint ground, and links in gold. */
@Composable
private fun rich(text: String, follow: (String) -> Unit): AnnotatedString {
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val linkStyle = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    return buildAnnotatedString {
        for (s in HelpPages.spans(text)) {
            val style = SpanStyle(
                fontWeight = if (s.bold) FontWeight.SemiBold else null,
                fontFamily = if (s.code) FontFamily.Monospace else null,
                background = if (s.code) codeBg else androidx.compose.ui.graphics.Color.Unspecified,
            )
            val link = s.link
            if (link != null) withLink(LinkAnnotation.Clickable(link, linkStyle) { follow(link) }) { withStyle(style) { append(s.text) } }
            else withStyle(style) { append(s.text) }
        }
    }
}

/** The topic's iPhone screenshot, light or dark with the app; nothing while loading or on failure. */
@Composable
private fun HelpImage(image: HelpPages.Image) {
    val url = image.url(isSystemInDarkTheme())
    val maxPx = with(androidx.compose.ui.platform.LocalDensity.current) { 280.dp.roundToPx() }
    var bitmap by remember(url) { mutableStateOf(HelpStore.images.get(url)) }
    LaunchedEffect(url) {
        if (bitmap != null) return@LaunchedEffect
        val b = withContext(Dispatchers.IO) { loadImage(url, maxPx) } ?: return@LaunchedEffect
        HelpStore.images.put(url, b)
        bitmap = b
    }
    bitmap?.let { b ->
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
            Image(b, contentDescription = image.alt.ifEmpty { null },
                Modifier.widthIn(max = 280.dp).clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentScale = ContentScale.FillWidth)
        }
    }
}

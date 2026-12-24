// Settings, About: Docs, Privacy and Terms, the site's own pages
// (HelpPages, from https://vulti.org/help.json) drawn in the app's style, not
// in a web view; also in the Help menu, locked or unlocked. And the app's
// version (docs/APP-UI.md "Settings", About).
package com.vulti.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.vulti.desktop.core.DesktopActions
import com.vulti.desktop.core.DocsState
import com.vulti.desktop.core.Screen
import com.vulti.engine.HelpPages
import com.vulti.engine.HelpPages.Block
import com.vulti.engine.HelpPages.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.vulti.engine.tr

/** The version and build as every Vulti app shows them, "26.5 (5)": the build is the version's last part. */
val appVersion: String by lazy {
    versionLabel(try {
        Screen::class.java.getResourceAsStream("/vulti-version.txt")?.use { it.readBytes().toString(Charsets.UTF_8).trim() }
    } catch (e: Exception) { null } ?: "")
}

/** [version] is build.gradle.kts's: "26.5", or "26.5+dev" between releases. */
internal fun versionLabel(version: String): String {
    val v = version.removeSuffix("+dev")
    return if (Regex("""\d+(\.\d+)+""").matches(v)) "$v (${v.substringAfterLast('.')})" else v
}

/** Settings' last section: Docs, Privacy, Terms, and the version (not clickable). */
@Composable
fun AboutSection(a: DesktopActions) {
    SectionHeader(tr("About"))
    VCard {
        listOf(Kind.DOCS to tr("Docs"), Kind.PRIVACY to tr("Privacy"), Kind.TERMS to tr("Terms")).forEach { (kind, title) ->
            SettingRow(title, modifier = Modifier.clickable { a.openDocs(kind) }.testTag("about:$kind")) {
                Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            CardDivider()
        }
        SettingRow(tr("Version")) { TrailingValue(appVersion) }
    }
}

/** Where a page is on the site: Open in browser, with no copy and no network. */
private fun siteUrl(s: Screen.Docs) = when (s.kind) {
    Kind.DOCS -> HelpPages.DOCS_PAGE + (s.topic?.let { "#$it" } ?: "")
    Kind.PRIVACY -> HelpPages.BASE + "privacy.html"
    Kind.TERMS -> HelpPages.BASE + "terms.html"
}

/** A link in the pages: another topic, Privacy, Terms, or the browser. */
private fun follow(target: String, a: DesktopActions) = when {
    target.startsWith("#") -> a.openDocs(Kind.DOCS, target.removePrefix("#"))
    target == "privacy" -> a.openDocs(Kind.PRIVACY)
    target == "terms" -> a.openDocs(Kind.TERMS)
    target.startsWith("https://") || target.startsWith("http://") -> a.openSite(target)
    else -> a.openSite(HelpPages.BASE + target)
}

/** Docs (the list or a topic), Privacy or Terms. Back: topic, list, then where it was opened. */
@Composable
fun DocsScreen(s: Screen.Docs, docs: DocsState, a: DesktopActions) {
    val help = docs.help
    val title = when (s.kind) { Kind.DOCS -> tr("Docs"); Kind.PRIVACY -> tr("Privacy"); Kind.TERMS -> tr("Terms") }
    BarPage(title = title, leading = { BackArrow(a) }) {
        when {
            help != null -> ReadingColumn {
                when (s.kind) {
                    Kind.PRIVACY -> SitePage(help.privacy, a)
                    Kind.TERMS -> SitePage(help.terms, a)
                    Kind.DOCS -> {
                        val topic = s.topic?.let(help::topic)
                        if (topic != null) TopicPage(topic, a) else TopicList(help, a)
                    }
                }
            }
            docs.failed -> CenteredPage {
                Guide(null, tr("Couldn't load. Check the connection."))
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Primary(tr("Try again"), { a.reloadDocs() })
                    Secondary(tr("Open in browser"), { a.openSite(siteUrl(s)) })
                }
            }
            else -> Waiting()
        }
    }
}

/** The page's text, scrolled, at a comfortable reading width on a wide window. */
@Composable
private fun ReadingColumn(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = Gutter).padding(top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** Docs: the topics under their group names, each with its line. */
@Composable
private fun TopicList(help: HelpPages.Help, a: DesktopActions) {
    help.groups.forEach { (group, topics) ->
        SectionHeader(group)
        VCard {
            topics.forEachIndexed { i, t ->
                if (i > 0) CardDivider()
                SettingRow(t.title, t.desc, Modifier.clickable { a.openDocs(Kind.DOCS, t.id) }.testTag("topic:${t.id}")) {
                    Icon(Icons.Chevron, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** A topic: title, what it is, How to use, the screenshot, and How it works folded shut. */
@Composable
private fun TopicPage(t: HelpPages.Topic, a: DesktopActions) {
    PageTitle(t.title)
    Rich(t.desc, a, MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurfaceVariant))
    SubHeading(tr("How to use"))
    Blocks(t.use, a)
    t.image?.let { Screenshot(it) }
    if (t.tech.isNotEmpty()) {
        var open by remember(t.id) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { open = !open }.padding(top = 12.dp, bottom = 4.dp)
            .testTag("howItWorks"), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("How it works"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            Icon(Icons.Chevron, contentDescription = if (open) tr("Close") else tr("Open||unfold"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.rotate(if (open) 90f else 0f))
        }
        if (open) Blocks(t.tech, a)
    }
}

/** Privacy, Terms: title, the opening lines, "Last updated", the site's note, then the text. */
@Composable
private fun SitePage(p: HelpPages.Page, a: DesktopActions) {
    PageTitle(p.title)
    p.intro.forEach { Rich(it, a, MaterialTheme.typography.bodyLarge) }
    if (p.updated.isNotEmpty()) Hint(p.updated, align = TextAlign.Start)
    p.note?.let { Warning(it) }
    Blocks(p.body, a)
}

@Composable
private fun PageTitle(text: String) =
    Text(text, Modifier.padding(top = 8.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)

@Composable
private fun SubHeading(text: String) =
    Text(text, Modifier.padding(top = 12.dp).semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Blocks(blocks: List<Block>, a: DesktopActions) {
    val body = MaterialTheme.typography.bodyLarge
    blocks.forEach { b ->
        when (b) {
            is Block.Heading -> SubHeading(b.text)
            is Block.Para -> Rich(b.text, a, body)
            is Block.Bullets -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                b.items.forEachIndexed { i, item ->
                    Row {
                        Text(if (b.ordered) "${i + 1}." else "•", Modifier.width(24.dp), style = body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Box(Modifier.weight(1f)) { Rich(item, a, body) }
                    }
                }
            }
            // One card per row: the first cell as its title, then "Head: value".
            is Block.Table -> b.rows.forEach { row ->
                VCard {
                    Column(Modifier.padding(horizontal = Gutter, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.firstOrNull()?.let { Rich(it, a, MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)) }
                        row.drop(1).forEachIndexed { i, cell ->
                            val head = b.head.getOrNull(i + 1)
                            Rich(if (head.isNullOrEmpty()) cell else "**$head:** $cell", a, MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

/** Text with **bold**, `code` and links (HelpPages.spans). */
@Composable
private fun Rich(text: String, a: DesktopActions, style: androidx.compose.ui.text.TextStyle) {
    val c = MaterialTheme.colorScheme
    val link = TextLinkStyles(SpanStyle(color = c.primary))
    val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, background = c.surfaceContainerHighest)
    val annotated: AnnotatedString = remember(text, c) {
        buildAnnotatedString {
            HelpPages.spans(text).forEach { sp ->
                val styled: AnnotatedString.Builder.() -> Unit = {
                    val s = if (sp.code) codeStyle else SpanStyle()
                    withStyle(if (sp.bold) s.copy(fontWeight = FontWeight.SemiBold) else s) { append(sp.text) }
                }
                val target = sp.link
                if (target != null) withLink(LinkAnnotation.Clickable(target, link) { follow(target, a) }) { styled() } else styled()
            }
        }
    }
    Text(annotated, style = style.copy(color = if (style.color.isSpecified) style.color else c.onSurface))
}

/** Screenshots already fetched this run, by address. */
private val shots = mutableStateMapOf<String, ImageBitmap>()

/** The site's screenshot, light or dark as the app is; nothing while it loads or if it can't. */
@Composable
private fun Screenshot(img: HelpPages.Image) {
    val url = img.url(appDark)
    LaunchedEffect(url) {
        if (url in shots) return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) {
            try {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                try {
                    c.connectTimeout = 15_000
                    c.readTimeout = 15_000
                    if (c.responseCode != 200) null
                    else c.inputStream.use { s ->
                        val bytes = s.readNBytes(8 * 1024 * 1024)
                        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
                    }
                } finally { c.disconnect() }
            } catch (e: Exception) { null }
        }
        if (bmp != null) shots[url] = bmp
    }
    val bmp = shots[url] ?: return
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Image(bmp, contentDescription = img.alt.ifEmpty { null }, contentScale = ContentScale.Fit,
            modifier = Modifier.widthIn(max = 280.dp).clip(RoundedCornerShape(18.dp)))
    }
}

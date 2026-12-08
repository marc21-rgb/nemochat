package com.nemochat.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em

/*
 * Markdown mínimo, sin dependencias: **negrita**, *cursiva* / _cursiva_, `código en línea` y bloques ``` de código.
 * Pensado para streaming: se vuelve a analizar en cada token, y un bloque o un
 * «**» sin cerrar se muestran de forma razonable hasta que llega el cierre.
 */

sealed interface MdBlock {
    data class Text(val content: AnnotatedString) : MdBlock
    data class Code(val code: String, val language: String) : MdBlock
    /** Elemento de lista: [marker] es «•» o el número tal cual («1.»); [indent] de 0 a 3. */
    data class Item(val content: AnnotatedString, val marker: String, val indent: Int) : MdBlock
}

private val LIST_RE = Regex("""^(\s*)([-*+]|\d{1,3}[.)])\s+(.*)$""")

/** Divide el texto en bloques de texto y de código (vallas ```). */
fun parseMarkdown(src: String, codeBg: Color): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val text = StringBuilder()
    val code = StringBuilder()
    var inCode = false
    var lang = ""

    fun flushText() {
        val t = text.toString().trim('\n')
        if (t.isNotBlank()) blocks += MdBlock.Text(parseInline(t, codeBg))
        text.clear()
    }

    for (line in src.split('\n')) {
        if (line.trimStart().startsWith("```")) {
            if (!inCode) { flushText(); inCode = true; lang = line.trim().removePrefix("```").trim() }
            else { blocks += MdBlock.Code(code.toString().trimEnd('\n'), lang); code.clear(); inCode = false }
        } else if (inCode) code.append(line).append('\n')
        else {
            val m = LIST_RE.matchEntire(line)
            if (m != null) {
                flushText()
                val (ind, marker, body) = m.destructured
                blocks += MdBlock.Item(
                    parseInline(body, codeBg),
                    if (marker[0].isDigit()) marker else "•",
                    (ind.replace("\t", "  ").length / 2).coerceIn(0, 3),
                )
            } else text.append(line).append('\n')
        }
    }
    // Bloque sin cerrar (el modelo aún está escribiéndolo): se muestra como código igualmente
    if (inCode) blocks += MdBlock.Code(code.toString().trimEnd('\n'), lang) else flushText()
    return blocks
}

/**
 * Estilos en línea: `código`, **negrita**, *cursiva* y _cursiva_ (se pueden anidar, p. ej. **negrita y *cursiva***).
 * Todo delimitador sin pareja se deja como texto literal, así el streaming nunca rompe nada.
 */
fun parseInline(s: String, codeBg: Color): AnnotatedString = buildAnnotatedString { appendInline(s, codeBg) }

private fun AnnotatedString.Builder.appendInline(s: String, codeBg: Color) {
    val plain = StringBuilder()
    fun flush() { if (plain.isNotEmpty()) { append(plain.toString()); plain.clear() } }
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '`' -> {
                val e = s.indexOf('`', i + 1)
                if (e > i + 1) {
                    flush()
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg, fontSize = 0.9.em)) {
                        append(s.substring(i + 1, e))        // el contenido es literal
                    }
                    i = e + 1; continue
                }
            }
            s.startsWith("**", i) -> {
                val e = s.indexOf("**", i + 2)
                if (e > i + 2) {
                    flush()
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(s.substring(i + 2, e), codeBg) }
                    i = e + 2; continue
                }
            }
            c == '*' || c == '_' -> {
                val e = findItalicEnd(s, i)
                if (e > 0) {
                    flush()
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(s.substring(i + 1, e), codeBg) }
                    i = e + 1; continue
                }
            }
        }
        plain.append(c); i++
    }
    flush()
}

/**
 * Posición del cierre de una cursiva que abre en [i], o -1 si no es cursiva.
 * Reglas para no confundir texto normal: «2 * 3 * 4» y «* viñeta» no son cursiva, y en
 * «nombre_de_variable» los guiones bajos dentro de una palabra se respetan.
 */
private fun findItalicEnd(s: String, i: Int): Int {
    val d = s[i]
    if (i + 1 >= s.length || s[i + 1].isWhitespace() || s[i + 1] == d) return -1
    if (d == '_' && i > 0 && s[i - 1].isLetterOrDigit()) return -1
    var j = i + 1
    while (j < s.length) {
        if (s[j] == d && !s[j - 1].isWhitespace()) {
            val next = s.getOrNull(j + 1)
            when {
                d == '_' && next != null && next.isLetterOrDigit() -> { j++; continue }
                d == '*' && next == '*' -> { j += 2; continue }   // salta un «**» interior
            }
            return j
        }
        j++
    }
    return -1
}

@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
    val codeBg = MaterialTheme.colorScheme.surfaceContainerHighest
    val blocks = remember(text, codeBg) { parseMarkdown(text, codeBg) }
    Column(modifier) {
        blocks.forEachIndexed { i, b ->
            // Los elementos de una lista van más juntos que los párrafos
            if (i > 0) Spacer(Modifier.height(if (b is MdBlock.Item && blocks[i - 1] is MdBlock.Item) 3.dp else 8.dp))
            when (b) {
                is MdBlock.Text -> Text(b.content, style = MaterialTheme.typography.bodyLarge)
                is MdBlock.Code -> CodeBlock(b.code, b.language)
                is MdBlock.Item -> Row(Modifier.padding(start = (b.indent * 16).dp)) {
                    Text(b.marker, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.widthIn(min = 22.dp))
                    Text(b.content, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun CodeBlock(code: String, language: String) {
    val clipboard = LocalClipboardManager.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(language.ifBlank { "código" }, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                IconButton(onClick = { clipboard.setText(AnnotatedString(code)) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.ContentCopy, "Copiar código", Modifier.size(16.dp))
                }
            }
            Text(
                code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, softWrap = false,
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )
        }
    }
}

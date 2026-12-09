package dev.maxxing.github.network

/**
 * Translates GitHub Flavored Markdown while strictly preserving Markdown and HTML structure:
 * - Fenced code blocks (` ``` ` / `~~~`) keep exact fences and code syntax; only standalone comments (`//`, `#`, `--`) are translated.
 * - Headings (`# `), lists (`- `, `1. `), task lists (`- [x] `), nested indentation, and blockquotes (`> `, `> [!NOTE]`)
 *   have their prefixes stripped before translation and re-attached verbatim.
 * - GFM tables keep their pipe layout and separator row verbatim while translating each cell independently.
 * - Inline code spans, images, linked badges, link destinations (URLs and relative paths), HTML tags/comments,
 *   autolinks, bare URLs, and `:emoji:` shortcodes are protected with translator-safe alphanumeric tokens (`XMD0X`).
 * - Post-translation normalization fixes broken emphasis spacing (`** text **`) and CommonMark CJK flanking rules.
 */
internal object MarkdownPreservingTranslator {

    internal data class ProtectedInline(
        val text: String,
        val tokens: List<String>
    )

    internal sealed interface MdBlock {
        data class Verbatim(val lines: List<String>) : MdBlock
        data class CodeFence(
            val lines: List<String>,
            val commentSlots: List<CommentSlot>
        ) : MdBlock

        data class PrefixedLine(
            val prefix: String,
            val suffix: String,
            val slotIndex: Int
        ) : MdBlock

        data class ProseLine(
            val indent: String,
            val slotIndex: Int
        ) : MdBlock

        data class Table(
            val rows: List<TableRow>
        ) : MdBlock
    }

    internal data class CommentSlot(
        val lineIndex: Int,
        val prefix: String,
        val slotIndex: Int
    )

    internal data class TableRow(
        val rawLine: String,
        val isSeparator: Boolean,
        val leadingPipe: Boolean = false,
        val trailingPipe: Boolean = false,
        val cells: List<TableCell> = emptyList()
    )

    internal data class TableCell(
        val rawText: String,
        val slotIndex: Int? // null if cell has no translatable prose
    )

    internal data class TranslationSlot(
        val original: String,
        val protected: ProtectedInline,
        val singleLine: Boolean,
        val isCodeComment: Boolean = false
    )

    internal data class ParsedDocument(
        val blocks: List<MdBlock>,
        val slots: List<TranslationSlot>
    )

    suspend fun translate(
        markdown: String,
        chunkLimit: Int,
        translateText: suspend (String) -> String,
        onPartialResult: ((String) -> Unit)? = null
    ): String {
        val normalized = markdown.replace("\r\n", "\n").replace('\r', '\n')
        val doc = parseDocument(normalized)
        if (doc.slots.isEmpty()) return normalized

        val resolved = MutableList(doc.slots.size) { idx -> doc.slots[idx].original }
        val batches = buildBatches(doc.slots, chunkLimit)

        for (batchIndices in batches) {
            val inputs = batchIndices.map { doc.slots[it].protected.text }
            val outputs = translateBatchWithFallback(inputs, translateText)
            batchIndices.forEachIndexed { offset, slotIdx ->
                val slot = doc.slots[slotIdx]
                val rawOut = outputs[offset]
                val restored = if (slot.isCodeComment) {
                    restoreInlineMarkdown(rawOut, slot.protected.tokens, normalizeEmphasis = false)
                        .replace('\n', ' ')
                        .trim()
                        .ifEmpty { slot.original }
                } else {
                    val text = restoreInlineMarkdown(rawOut, slot.protected.tokens, normalizeEmphasis = true)
                    if (slot.singleLine) text.replace('\n', ' ').trim() else text.trim()
                }
                resolved[slotIdx] = restored.ifEmpty { slot.original }
            }
            onPartialResult?.invoke(renderDocument(doc.blocks, resolved))
        }

        return renderDocument(doc.blocks, resolved)
    }

    internal fun parseDocument(normalizedMarkdown: String): ParsedDocument {
        val lines = normalizedMarkdown.split('\n')
        val blocks = mutableListOf<MdBlock>()
        val slots = mutableListOf<TranslationSlot>()

        fun addSlot(original: String, singleLine: Boolean, isCodeComment: Boolean = false): Int {
            val protected = if (isCodeComment) {
                protectUrlsOnly(original)
            } else {
                protectInlineMarkdown(original)
            }
            val idx = slots.size
            slots += TranslationSlot(
                original = original,
                protected = protected,
                singleLine = singleLine,
                isCodeComment = isCodeComment
            )
            return idx
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()

            // 1. Fenced code block (``` or ~~~)
            val fenceMatch = FENCE_OPEN_REGEX.matchEntire(trimmed)
            if (fenceMatch != null) {
                val marker = fenceMatch.groupValues[1]
                val fenceChar = marker[0]
                val fenceLen = marker.length
                val info = fenceMatch.groupValues[2]
                // CommonMark: backtick fence info string cannot contain backticks
                if (fenceChar != '`' || '`' !in info) {
                    val fenceLines = mutableListOf(line)
                    i++
                    while (i < lines.size) {
                        val fl = lines[i]
                        fenceLines += fl
                        i++
                        val flTrim = fl.trim()
                        if (flTrim.length >= fenceLen && flTrim.all { it == fenceChar }) {
                            break
                        }
                    }
                    val commentSlots = mutableListOf<CommentSlot>()
                    if (fenceLines.size > 2) {
                        for (lineIdx in 1 until fenceLines.lastIndex) {
                            val codeLine = fenceLines[lineIdx]
                            val cm = CODE_COMMENT_LINE_REGEX.matchEntire(codeLine) ?: continue
                            val prefix = cm.groupValues[1]
                            val body = cm.groupValues[2].trim()
                            if (prefix.trimStart().startsWith("#!")) continue
                            if (!hasTranslatableProse(body)) continue
                            val slotIdx = addSlot(body, singleLine = true, isCodeComment = true)
                            commentSlots += CommentSlot(lineIdx, prefix, slotIdx)
                        }
                    }
                    blocks += MdBlock.CodeFence(fenceLines, commentSlots)
                    continue
                }
            }

            // 2. Multi-line HTML comment block
            if (trimmed.startsWith("<!--")) {
                val commentLines = mutableListOf(line)
                if (!line.contains("-->")) {
                    i++
                    while (i < lines.size) {
                        val cl = lines[i]
                        commentLines += cl
                        i++
                        if (cl.contains("-->")) break
                    }
                } else {
                    i++
                }
                blocks += MdBlock.Verbatim(commentLines)
                continue
            }

            // 3. Blank line, horizontal rule, setext underline, reference link definition, GitHub alert header
            if (line.isBlank() ||
                HORIZONTAL_RULE_REGEX.matches(line) ||
                SETEXT_UNDERLINE_REGEX.matches(line) ||
                REFERENCE_DEF_REGEX.matches(line) ||
                GITHUB_ALERT_HEADER_REGEX.matches(line)
            ) {
                blocks += MdBlock.Verbatim(listOf(line))
                i++
                continue
            }

            // 4. GFM Table
            if ('|' in line && i + 1 < lines.size && isTableSeparatorRow(lines[i + 1])) {
                val tableRows = mutableListOf<TableRow>()
                val headerRow = parseTableRow(line, isSeparator = false, addSlot = { addSlot(it, singleLine = true) })
                tableRows += headerRow
                tableRows += TableRow(rawLine = lines[i + 1], isSeparator = true)
                i += 2
                while (i < lines.size) {
                    val rowLine = lines[i]
                    if (rowLine.isBlank() || '|' !in rowLine || FENCE_OPEN_REGEX.matches(rowLine.trimStart())) {
                        break
                    }
                    tableRows += parseTableRow(rowLine, isSeparator = false, addSlot = { addSlot(it, singleLine = true) })
                    i++
                }
                blocks += MdBlock.Table(tableRows)
                continue
            }

            // 5. Prefixed structural lines: blockquotes, ATX headings, task lists, bullet/ordered lists
            val prefixParts = splitStructuralPrefix(line)
            if (prefixParts != null) {
                val (prefix, firstContent, suffix) = prefixParts
                val isHeading = ATX_HEADING_PREFIX_REGEX.containsMatchIn(prefix)
                val merged = StringBuilder(firstContent)
                var lastRawLine = line
                i++
                // Merge soft-wrapped continuation lines of a list item (not headings or hard breaks)
                if (!isHeading && !endsWithHardBreak(lastRawLine) && !isHtmlBlockBoundaryLine(lastRawLine)) {
                    while (i < lines.size) {
                        val nextLine = lines[i]
                        if (!canMergeAsContinuation(nextLine)) break
                        merged.append(' ').append(nextLine.trim())
                        lastRawLine = nextLine
                        i++
                        if (endsWithHardBreak(lastRawLine) || isHtmlBlockBoundaryLine(lastRawLine)) break
                    }
                }
                val content = merged.toString()
                if (hasTranslatableProse(content)) {
                    val slotIdx = addSlot(content, singleLine = true)
                    blocks += MdBlock.PrefixedLine(prefix, suffix, slotIdx)
                } else {
                    blocks += MdBlock.Verbatim(listOf("$prefix$content$suffix"))
                }
                continue
            }

            // 6. Regular prose paragraph (merge soft-wrapped consecutive prose lines with same indent)
            val indentLen = line.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) line.length else it }
            val indent = line.substring(0, indentLen)
            val merged = StringBuilder(line.substring(indentLen))
            var lastRawLine = line
            val rawLines = mutableListOf(line)
            i++
            if (!endsWithHardBreak(lastRawLine) && !isHtmlBlockBoundaryLine(lastRawLine)) {
                while (i < lines.size) {
                    val nextLine = lines[i]
                    if (!canMergeAsProseParagraphLine(nextLine, indent, lines, i)) break
                    merged.append(' ').append(nextLine.trim())
                    rawLines += nextLine
                    lastRawLine = nextLine
                    i++
                    if (endsWithHardBreak(lastRawLine) || isHtmlBlockBoundaryLine(lastRawLine)) break
                }
            }
            val content = merged.toString()
            if (hasTranslatableProse(content)) {
                val slotIdx = addSlot(content, singleLine = true)
                blocks += MdBlock.ProseLine(indent, slotIdx)
            } else {
                blocks += MdBlock.Verbatim(rawLines)
            }
            continue
        }

        return ParsedDocument(blocks, slots)
    }

    internal fun renderDocument(blocks: List<MdBlock>, resolvedSlots: List<String>): String {
        val outputLines = ArrayList<String>(blocks.size * 2)
        for (block in blocks) {
            when (block) {
                is MdBlock.Verbatim -> outputLines.addAll(block.lines)
                is MdBlock.CodeFence -> {
                    if (block.commentSlots.isEmpty()) {
                        outputLines.addAll(block.lines)
                    } else {
                        val mutable = block.lines.toMutableList()
                        for (cs in block.commentSlots) {
                            val translated = resolvedSlots[cs.slotIndex]
                            if (translated.isNotEmpty()) {
                                mutable[cs.lineIndex] = "${cs.prefix}$translated"
                            }
                        }
                        outputLines.addAll(mutable)
                    }
                }

                is MdBlock.PrefixedLine -> {
                    outputLines += "${block.prefix}${resolvedSlots[block.slotIndex]}${block.suffix}"
                }

                is MdBlock.ProseLine -> {
                    outputLines += "${block.indent}${resolvedSlots[block.slotIndex]}"
                }

                is MdBlock.Table -> {
                    for (row in block.rows) {
                        if (row.isSeparator) {
                            outputLines += row.rawLine
                        } else {
                            val renderedCells = row.cells.map { cell ->
                                val text = if (cell.slotIndex != null) {
                                    resolvedSlots[cell.slotIndex].replace("|", "\\|")
                                } else {
                                    cell.rawText
                                }
                                text
                            }
                            val joined = renderedCells.joinToString(" | ")
                            val line = buildString {
                                if (row.leadingPipe) append("| ")
                                append(joined)
                                if (row.trailingPipe) append(" |")
                            }
                            outputLines += line
                        }
                    }
                }
            }
        }
        return outputLines.joinToString("\n")
    }

    private fun buildBatches(slots: List<TranslationSlot>, chunkLimit: Int): List<List<Int>> {
        val effectiveLimit = chunkLimit.coerceAtLeast(100)
        val batches = mutableListOf<List<Int>>()
        var current = mutableListOf<Int>()
        var currentChars = 0

        for (idx in slots.indices) {
            val len = slots[idx].protected.text.length
            if (current.isNotEmpty() &&
                (currentChars + 1 + len > effectiveLimit || current.size >= MAX_BATCH_LINES)
            ) {
                batches += current
                current = mutableListOf()
                currentChars = 0
            }
            current += idx
            currentChars += (if (current.size > 1) 1 else 0) + len
        }
        if (current.isNotEmpty()) {
            batches += current
        }
        return batches
    }

    private suspend fun translateBatchWithFallback(
        items: List<String>,
        translateText: suspend (String) -> String
    ): List<String> {
        if (items.isEmpty()) return emptyList()
        if (items.size == 1) {
            return listOf(translateText(items[0]))
        }
        val joined = items.joinToString("\n")
        val translated = translateText(joined).replace("\r\n", "\n").replace('\r', '\n')
        val split = translated.split('\n')
        if (split.size == items.size) {
            return split
        }
        // Binary split fallback ensures 1-to-1 line alignment if backend merges or splits lines
        val mid = items.size / 2
        val left = translateBatchWithFallback(items.subList(0, mid), translateText)
        val right = translateBatchWithFallback(items.subList(mid, items.size), translateText)
        return left + right
    }

    private fun splitStructuralPrefix(line: String): Triple<String, String, String>? {
        var cursor = 0
        val prefix = StringBuilder()

        // Blockquote markers (possibly nested: "> ", "> > ")
        val bqMatch = BLOCKQUOTE_PREFIX_REGEX.find(line, cursor)
        if (bqMatch != null && bqMatch.range.first == cursor) {
            prefix.append(bqMatch.value)
            cursor = bqMatch.range.last + 1
        }

        val rest = line.substring(cursor)

        // ATX Heading ("### Title" or "### Title ###")
        val headingMatch = ATX_HEADING_PREFIX_REGEX.find(rest)
        if (headingMatch != null) {
            prefix.append(headingMatch.value)
            val afterHash = rest.substring(headingMatch.value.length)
            val closingMatch = ATX_CLOSING_SUFFIX_REGEX.find(afterHash)
            val content = if (closingMatch != null) {
                afterHash.substring(0, closingMatch.range.first)
            } else {
                afterHash
            }
            val suffix = closingMatch?.value.orEmpty()
            return Triple(prefix.toString(), content, suffix)
        }

        // Task list item ("- [x] text", "  * [ ] text", "1. [x] text")
        val taskMatch = TASK_LIST_PREFIX_REGEX.find(rest)
        if (taskMatch != null) {
            prefix.append(taskMatch.value)
            return Triple(prefix.toString(), rest.substring(taskMatch.value.length), "")
        }

        // Unordered or ordered list item ("- text", "  * text", "1. text", "2) text")
        val listMatch = LIST_ITEM_PREFIX_REGEX.find(rest)
        if (listMatch != null) {
            prefix.append(listMatch.value)
            return Triple(prefix.toString(), rest.substring(listMatch.value.length), "")
        }

        if (prefix.isNotEmpty()) {
            return Triple(prefix.toString(), rest, "")
        }
        return null
    }

    private fun isTableSeparatorRow(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || '|' !in trimmed) return false
        return TABLE_SEPARATOR_REGEX.matches(trimmed)
    }

    private fun parseTableRow(
        line: String,
        isSeparator: Boolean,
        addSlot: (String) -> Int
    ): TableRow {
        val trimmed = line.trim()
        val leadingPipe = trimmed.startsWith('|')
        val trailingPipe = trimmed.endsWith('|') && !trimmed.endsWith("\\|")
        val inner = trimmed
            .let { if (leadingPipe) it.substring(1) else it }
            .let { if (trailingPipe && it.isNotEmpty()) it.substring(0, it.length - 1) else it }

        val rawCells = splitTableCells(inner)
        val cells = rawCells.map { raw ->
            val cellTrimmed = raw.trim()
            val slotIndex = if (!isSeparator && hasTranslatableProse(cellTrimmed)) {
                addSlot(cellTrimmed)
            } else {
                null
            }
            TableCell(rawText = cellTrimmed, slotIndex = slotIndex)
        }
        return TableRow(
            rawLine = line,
            isSeparator = isSeparator,
            leadingPipe = leadingPipe,
            trailingPipe = trailingPipe,
            cells = cells
        )
    }

    private fun splitTableCells(inner: String): List<String> {
        val cells = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        var inBackticks = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && inBackticks == 0 && i + 1 < inner.length) {
                current.append(ch).append(inner[i + 1])
                i += 2
                continue
            }
            if (ch == '`') {
                var run = 0
                while (i + run < inner.length && inner[i + run] == '`') run++
                if (inBackticks == 0) {
                    inBackticks = run
                } else if (inBackticks == run) {
                    inBackticks = 0
                }
                current.append(inner, i, i + run)
                i += run
                continue
            }
            if (ch == '|' && inBackticks == 0) {
                cells += current.toString()
                current.setLength(0)
                i++
                continue
            }
            current.append(ch)
            i++
        }
        cells += current.toString()
        return cells
    }

    internal fun protectUrlsOnly(text: String): ProtectedInline {
        val tokens = mutableListOf<String>()
        val masked = URL_REGEX.replace(text) { match ->
            val idx = tokens.size
            tokens += match.value
            tokenFor(idx)
        }
        return ProtectedInline(masked, tokens)
    }

    /**
     * Replaces inline Markdown/HTML constructs with alphanumeric placeholders (`XMD0X`) that
     * translation engines keep intact, while keeping translatable link labels exposed for translation.
     */
    internal fun protectInlineMarkdown(text: String): ProtectedInline {
        val tokens = mutableListOf<String>()
        val out = protectInlineInto(text, tokens)
        return ProtectedInline(out, tokens)
    }

    private fun protectInlineInto(text: String, tokens: MutableList<String>): String {
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length

        fun addToken(raw: String): String {
            val idx = tokens.size
            tokens += raw
            return tokenFor(idx)
        }

        while (i < n) {
            val ch = text[i]

            // 1. Escaped character
            if (ch == '\\' && i + 1 < n) {
                sb.append(ch).append(text[i + 1])
                i += 2
                continue
            }

            // 2. Inline code span (`...` or ``...``)
            if (ch == '`') {
                var tickCount = 0
                while (i + tickCount < n && text[i + tickCount] == '`') tickCount++
                val closeIdx = findClosingBackticks(text, i + tickCount, tickCount)
                if (closeIdx >= 0) {
                    val end = closeIdx + tickCount
                    sb.append(addToken(text.substring(i, end)))
                    i = end
                    continue
                }
            }

            // 3. HTML comment, autolink, or HTML tag
            if (ch == '<') {
                if (text.startsWith("<!--", i)) {
                    val endComment = text.indexOf("-->", i + 4)
                    if (endComment >= 0) {
                        val end = endComment + 3
                        sb.append(addToken(text.substring(i, end)))
                        i = end
                        continue
                    }
                }
                val autolink = AUTOLINK_REGEX.matchAt(text, i)
                if (autolink != null) {
                    sb.append(addToken(autolink.value))
                    i = autolink.range.last + 1
                    continue
                }
                val htmlTag = HTML_TAG_REGEX.matchAt(text, i)
                if (htmlTag != null) {
                    sb.append(addToken(htmlTag.value))
                    i = htmlTag.range.last + 1
                    continue
                }
            }

            // 4. Image: ![alt](url) or ![alt][ref]
            if (ch == '!' && i + 1 < n && text[i + 1] == '[') {
                val closeBracket = findMatchingBracket(text, i + 1)
                if (closeBracket >= 0 && closeBracket + 1 < n) {
                    val nextChar = text[closeBracket + 1]
                    if (nextChar == '(') {
                        val closeParen = findMatchingParen(text, closeBracket + 1)
                        if (closeParen >= 0) {
                            sb.append(addToken(text.substring(i, closeParen + 1)))
                            i = closeParen + 1
                            continue
                        }
                    } else if (nextChar == '[') {
                        val closeRef = findMatchingBracket(text, closeBracket + 1)
                        if (closeRef >= 0) {
                            sb.append(addToken(text.substring(i, closeRef + 1)))
                            i = closeRef + 1
                            continue
                        }
                    }
                }
            }

            // 5. Link or linked badge: [label](dest) or [label][ref]
            if (ch == '[') {
                val closeBracket = findMatchingBracket(text, i)
                if (closeBracket >= 0 && closeBracket + 1 < n) {
                    val label = text.substring(i + 1, closeBracket)
                    val nextChar = text[closeBracket + 1]
                    if (nextChar == '(') {
                        val closeParen = findMatchingParen(text, closeBracket + 1)
                        if (closeParen >= 0) {
                            val fullLink = text.substring(i, closeParen + 1)
                            val dest = text.substring(closeBracket + 2, closeParen)
                            val isBadge = label.trimStart().startsWith("![") || label.contains("<img", ignoreCase = true)
                            if (isBadge || !hasTranslatableProse(label)) {
                                sb.append(addToken(fullLink))
                            } else {
                                val protectedLabel = protectInlineInto(label, tokens)
                                val destToken = addToken(dest)
                                sb.append('[').append(protectedLabel).append("](").append(destToken).append(')')
                            }
                            i = closeParen + 1
                            continue
                        }
                    } else if (nextChar == '[') {
                        val closeRef = findMatchingBracket(text, closeBracket + 1)
                        if (closeRef >= 0) {
                            val fullRefLink = text.substring(i, closeRef + 1)
                            val ref = text.substring(closeBracket + 2, closeRef)
                            val isBadge = label.trimStart().startsWith("![")
                            if (isBadge || !hasTranslatableProse(label)) {
                                sb.append(addToken(fullRefLink))
                            } else {
                                val protectedLabel = protectInlineInto(label, tokens)
                                val refToken = addToken(ref)
                                sb.append('[').append(protectedLabel).append("][").append(refToken).append(']')
                            }
                            i = closeRef + 1
                            continue
                        }
                    }
                }
            }

            // 6. Bare URL
            if (ch == 'h' && (text.startsWith("https://", i) || text.startsWith("http://", i))) {
                val urlMatch = URL_REGEX.matchAt(text, i)
                if (urlMatch != null) {
                    val rawUrl = trimTrailingUrlPunctuation(urlMatch.value)
                    sb.append(addToken(rawUrl))
                    i += rawUrl.length
                    continue
                }
            }

            // 7. Emoji shortcode (:rocket:, :warning:)
            if (ch == ':') {
                val emojiMatch = EMOJI_SHORTCODE_REGEX.matchAt(text, i)
                if (emojiMatch != null) {
                    sb.append(addToken(emojiMatch.value))
                    i = emojiMatch.range.last + 1
                    continue
                }
            }

            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    internal fun restoreInlineMarkdown(
        translated: String,
        tokens: List<String>,
        normalizeEmphasis: Boolean
    ): String {
        var out = translated

        if (tokens.isNotEmpty()) {
            // 1. Restore Markdown links where translator converted [label] to fullwidth 【label】/［label］ or added spaces/fullwidth parens
            out = FULLWIDTH_LINK_DEST_TOKEN_REGEX.replace(out) { m ->
                val label = m.groupValues[1]
                val idx = m.groupValues[2].toIntOrNull()
                if (idx != null && idx in tokens.indices) "[$label](${tokens[idx]})" else m.value
            }
            out = FULLWIDTH_LINK_REF_TOKEN_REGEX.replace(out) { m ->
                val label = m.groupValues[1]
                val idx = m.groupValues[2].toIntOrNull()
                if (idx != null && idx in tokens.indices) "[$label][${tokens[idx]}]" else m.value
            }
            out = LINK_DEST_TOKEN_REGEX.replace(out) { m ->
                val idx = m.groupValues[1].toIntOrNull()
                if (idx != null && idx in tokens.indices) "](${tokens[idx]})" else m.value
            }
            out = LINK_REF_TOKEN_REGEX.replace(out) { m ->
                val idx = m.groupValues[1].toIntOrNull()
                if (idx != null && idx in tokens.indices) "][${tokens[idx]}]" else m.value
            }
            // 2. Restore all remaining placeholders (case-insensitive, tolerant of inserted spaces)
            out = TOKEN_RESTORE_REGEX.replace(out) { m ->
                val idx = m.groupValues[1].toIntOrNull()
                if (idx != null && idx in tokens.indices) tokens[idx] else m.value
            }
        }

        if (normalizeEmphasis) {
            out = sanitizeTranslatedMarkdownInline(out)
        }
        return out
    }

    /**
     * Fixes common translator artifacts on Markdown inline syntax outside inline code spans:
     * - `* * text * *` -> `**text**`
     * - `** text **` -> `**text**` (pair-by-pair so `**A** and **B**` is never corrupted)
     * - `~~ text ~~` -> `~~text~~`
     * - CommonMark CJK flanking rules for `**...**` adjacent to punctuation + letters
     */
    internal fun sanitizeTranslatedMarkdownInline(text: String): String {
        return transformOutsideInlineCode(text) { segment ->
            var s = segment
            // Fix split double asterisks "* *foo* *" -> "**foo**"
            s = SPLIT_BOLD_REGEX.replace(s) { m -> "**${m.groupValues[1].trim()}**" }
            // Pair-by-pair normalization for **...** and ~~...~~
            s = normalizeDelimitedPairs(s, "**", fixFlanking = true)
            s = normalizeDelimitedPairs(s, "~~", fixFlanking = false)
            s
        }
    }

    private fun normalizeDelimitedPairs(
        segment: String,
        delimiter: String,
        fixFlanking: Boolean
    ): String {
        if (delimiter !in segment) return segment
        val positions = mutableListOf<Int>()
        val dLen = delimiter.length
        val dChar = delimiter[0]
        var i = 0
        while (i <= segment.length - dLen) {
            if (segment[i] == '\\') {
                i += 2
                continue
            }
            if (segment.startsWith(delimiter, i)) {
                // Skip runs longer than dLen (e.g. *** or ****) so we don't break bold+italic
                val prevSame = i > 0 && segment[i - 1] == dChar
                val nextSame = i + dLen < segment.length && segment[i + dLen] == dChar
                if (!prevSame && !nextSame) {
                    positions += i
                    i += dLen
                    continue
                }
                while (i < segment.length && segment[i] == dChar) i++
                continue
            }
            i++
        }
        if (positions.size < 2) return segment

        val sb = StringBuilder(segment.length + 8)
        var cursor = 0
        var p = 0
        while (p + 1 < positions.size) {
            val openIdx = positions[p]
            val closeIdx = positions[p + 1]
            p += 2

            val before = segment.substring(cursor, openIdx)
            val rawInner = segment.substring(openIdx + dLen, closeIdx)
            val trimmedInner = rawInner.trim(' ', '\t')

            if (trimmedInner.isEmpty()) {
                sb.append(before).append(delimiter).append(rawInner).append(delimiter)
                cursor = closeIdx + dLen
                continue
            }

            sb.append(before)
            val hadLeadingInnerSpace = rawInner.first() == ' ' || rawInner.first() == '\t'
            val hadTrailingInnerSpace = rawInner.last() == ' ' || rawInner.last() == '\t'

            // Preserve word separation if translator moved space inside the opening delimiter
            val prevOutChar = sb.lastOrNull()
            val firstInnerChar = trimmedInner.first()
            val needsOpenFlankingSpace = fixFlanking &&
                prevOutChar != null &&
                prevOutChar.isLetterOrDigit() &&
                isMarkdownPunctuation(firstInnerChar)
            if ((hadLeadingInnerSpace && prevOutChar != null && !prevOutChar.isWhitespace()) || needsOpenFlankingSpace) {
                sb.append(' ')
            }

            sb.append(delimiter).append(trimmedInner).append(delimiter)

            val nextChar = segment.getOrNull(closeIdx + dLen)
            val lastInnerChar = trimmedInner.last()
            val needsCloseFlankingSpace = fixFlanking &&
                nextChar != null &&
                nextChar.isLetterOrDigit() &&
                isMarkdownPunctuation(lastInnerChar)
            if ((hadTrailingInnerSpace && nextChar != null && !nextChar.isWhitespace()) || needsCloseFlankingSpace) {
                sb.append(' ')
            }

            cursor = closeIdx + dLen
        }
        if (cursor < segment.length) {
            sb.append(segment, cursor, segment.length)
        }
        return sb.toString()
    }

    private fun endsWithHardBreak(line: String): Boolean =
        line.endsWith("  ") || line.endsWith("\\") || HTML_BR_END_REGEX.containsMatchIn(line)

    private fun isHtmlBlockBoundaryLine(line: String): Boolean {
        val t = line.trim()
        return t.startsWith("<") || t.endsWith(">") && HTML_BLOCK_TAG_REGEX.containsMatchIn(t)
    }

    private fun isStructuralLineStart(line: String): Boolean {
        val trimmed = line.trimStart()
        return line.isBlank() ||
            FENCE_OPEN_REGEX.matches(trimmed) ||
            trimmed.startsWith("<!--") ||
            HORIZONTAL_RULE_REGEX.matches(line) ||
            SETEXT_UNDERLINE_REGEX.matches(line) ||
            REFERENCE_DEF_REGEX.matches(line) ||
            GITHUB_ALERT_HEADER_REGEX.matches(line) ||
            splitStructuralPrefix(line) != null
    }

    private fun canMergeAsContinuation(nextLine: String): Boolean {
        if (isStructuralLineStart(nextLine)) return false
        if (isHtmlBlockBoundaryLine(nextLine)) return false
        // Must be indented or plain continuation prose (not a non-translatable pure badge/tag line)
        return hasTranslatableProse(nextLine)
    }

    private fun canMergeAsProseParagraphLine(
        nextLine: String,
        expectedIndent: String,
        allLines: List<String>,
        nextIdx: Int
    ): Boolean {
        if (isStructuralLineStart(nextLine)) return false
        if (isHtmlBlockBoundaryLine(nextLine)) return false
        val indentLen = nextLine.indexOfFirst { it != ' ' && it != '\t' }.let { if (it < 0) nextLine.length else it }
        if (nextLine.substring(0, indentLen) != expectedIndent) return false
        // Do not merge a Setext heading line or table header with the preceding paragraph
        if (nextIdx + 1 < allLines.size) {
            val following = allLines[nextIdx + 1]
            if (SETEXT_UNDERLINE_REGEX.matches(following)) return false
            if ('|' in nextLine && isTableSeparatorRow(following)) return false
        }
        return hasTranslatableProse(nextLine)
    }

    private fun isMarkdownPunctuation(ch: Char): Boolean =
        !ch.isLetterOrDigit() && !ch.isWhitespace()

    private fun transformOutsideInlineCode(text: String, transform: (String) -> String): String {
        if ('`' !in text) return transform(text)
        val sb = StringBuilder(text.length)
        var i = 0
        var plainStart = 0
        val n = text.length
        while (i < n) {
            if (text[i] == '`') {
                var tickCount = 0
                while (i + tickCount < n && text[i + tickCount] == '`') tickCount++
                val closeIdx = findClosingBackticks(text, i + tickCount, tickCount)
                if (closeIdx >= 0) {
                    if (i > plainStart) {
                        sb.append(transform(text.substring(plainStart, i)))
                    }
                    val end = closeIdx + tickCount
                    sb.append(text, i, end)
                    i = end
                    plainStart = end
                    continue
                }
                i += tickCount
                continue
            }
            i++
        }
        if (plainStart < n) {
            sb.append(transform(text.substring(plainStart, n)))
        }
        return sb.toString()
    }

    internal fun hasTranslatableProse(text: String): Boolean {
        if (text.isBlank()) return false
        val protected = protectInlineMarkdown(text).text
        val withoutTokens = TOKEN_RESTORE_REGEX.replace(protected, " ")
        return withoutTokens.any { it.isLetter() }
    }

    private fun tokenFor(idx: Int): String = "XMD${idx}X"

    private fun findClosingBackticks(text: String, fromIndex: Int, tickCount: Int): Int {
        var i = fromIndex
        val n = text.length
        while (i < n) {
            if (text[i] == '`') {
                var run = 0
                while (i + run < n && text[i + run] == '`') run++
                if (run == tickCount) return i
                i += run
            } else {
                i++
            }
        }
        return -1
    }

    private fun findMatchingBracket(text: String, openIndex: Int): Int {
        var depth = 0
        var i = openIndex
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (ch == '`') {
                var run = 0
                while (i + run < n && text[i + run] == '`') run++
                val close = findClosingBackticks(text, i + run, run)
                if (close >= 0) {
                    i = close + run
                    continue
                }
            }
            if (ch == '[') depth++
            else if (ch == ']') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun findMatchingParen(text: String, openIndex: Int): Int {
        var depth = 0
        var i = openIndex
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < n) {
                i += 2
                continue
            }
            if (ch == '(') depth++
            else if (ch == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun trimTrailingUrlPunctuation(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] in charArrayOf('.', ',', ';', ':')) {
            end--
        }
        return url.substring(0, end)
    }

    private const val MAX_BATCH_LINES = 25

    private val FENCE_OPEN_REGEX = Regex("""^(`{3,}|~{3,})(.*)$""")
    private val CODE_COMMENT_LINE_REGEX = Regex("""^(\s*(?://|#(?!#)|--)\s?)(.+)$""")
    private val HORIZONTAL_RULE_REGEX = Regex("""^[ ]{0,3}(?:(?:-[ \t]*){3,}|(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})$""")
    private val SETEXT_UNDERLINE_REGEX = Regex("""^[ ]{0,3}(?:=+|-+)[ \t]*$""")
    private val REFERENCE_DEF_REGEX = Regex("""^[ ]{0,3}\[[^\]]+\]:[ \t]*\S.*$""")
    private val GITHUB_ALERT_HEADER_REGEX = Regex("""^[ \t]*>[ \t]*\[!(?:NOTE|TIP|IMPORTANT|WARNING|CAUTION)\][ \t]*$""")
    private val TABLE_SEPARATOR_REGEX = Regex("""^\|?(?:\s*:?-{3,}:?\s*\|)+\s*:?-{3,}:?\s*\|?$|^\|?\s*:?-{3,}:?\s*\|?$""")

    private val BLOCKQUOTE_PREFIX_REGEX = Regex("""(?:[ \t]*>[ \t]?)+""")
    private val ATX_HEADING_PREFIX_REGEX = Regex("""^[ \t]{0,3}#{1,6}[ \t]+""")
    private val ATX_CLOSING_SUFFIX_REGEX = Regex("""[ \t]+#+[ \t]*$""")
    private val TASK_LIST_PREFIX_REGEX = Regex("""^[ \t]*(?:[-*+]|\d+[.)])[ \t]+\[[ xX]\][ \t]+""")
    private val LIST_ITEM_PREFIX_REGEX = Regex("""^[ \t]*(?:[-*+]|\d+[.)])[ \t]+""")

    private val AUTOLINK_REGEX = Regex("""<(?:https?://|mailto:)[^\s<>]+>""")
    private val HTML_TAG_REGEX = Regex("""</?[a-zA-Z][a-zA-Z0-9-]*(?:\s+[^<>]*)?/?>""")
    private val URL_REGEX = Regex("""https?://[^\s)\]>"']+""")
    private val EMOJI_SHORTCODE_REGEX = Regex(""":[a-zA-Z0-9_+-]+:""")

    private val FULLWIDTH_LINK_DEST_TOKEN_REGEX = Regex("""[【［]([^】］\n]+?)[】］]\s*[（(]\s*[Xx][Mm][Dd]\s*(\d+)\s*[Xx]\s*[）)]""")
    private val FULLWIDTH_LINK_REF_TOKEN_REGEX = Regex("""[【［]([^】］\n]+?)[】］]\s*[【［\[]\s*[Xx][Mm][Dd]\s*(\d+)\s*[Xx]\s*[】］\]]""")
    private val LINK_DEST_TOKEN_REGEX = Regex("""\]\s*[（(]\s*[Xx][Mm][Dd]\s*(\d+)\s*[Xx]\s*[）)]""")
    private val LINK_REF_TOKEN_REGEX = Regex("""\]\s*[【［\[]\s*[Xx][Mm][Dd]\s*(\d+)\s*[Xx]\s*[】］\]]""")
    private val TOKEN_RESTORE_REGEX = Regex("""[Xx][Mm][Dd]\s*(\d+)\s*[Xx]""")
    private val HTML_BR_END_REGEX = Regex("""<br\s*/?>\s*$""", RegexOption.IGNORE_CASE)
    private val HTML_BLOCK_TAG_REGEX = Regex("""</?(?:p|div|center|details|summary|table|thead|tbody|tr|th|td|ul|ol|li|h[1-6]|section|article|header|footer|figure|picture|hr)\b[^>]*>""", RegexOption.IGNORE_CASE)

    private val SPLIT_BOLD_REGEX = Regex("""\*\s+\*([^*\n]+?)\*\s+\*""")
}

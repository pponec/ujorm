package org.ujorm.tools.markdown;

import org.ujorm.tools.Check;
import org.ujorm.tools.web.Element;
import org.ujorm.tools.web.Html;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A lightweight Markdown to HTML converter intended for static project pages,
 * release notes, in-app help, and similar trimmed use cases. The converter
 * builds the HTML output directly into a target {@link Element}, so it
 * naturally integrates with the {@code ujo-web} HTML builder API and inherits
 * its character escaping (no separate sanitization step is required).
 *
 * <h4>Supported block-level syntax</h4>
 * <ul>
 *   <li><b>Headings, level 1 – 6</b>: lines starting with one to six {@code #}
 *       characters followed by whitespace and the title text. A hash count
 *       greater than six is rendered as plain text.</li>
 *   <li><b>Heading attributes</b> (Pandoc style): a trailing block like
 *       {@code ## Title {#intro .note}} sets the identifier and CSS classes
 *       of the heading. The class {@code unlisted} excludes the heading
 *       from the table of contents.</li>
 *   <li><b>Table of contents</b>: a line {@code [TOC]} (case-insensitive) renders a nested
 *       {@code <ul class="toc">} with links to all headings having an
 *       identifier, the headings in code blocks are skipped.</li>
 *   <li><b>Unordered lists</b>: lines starting with {@code -}, {@code *} or
 *       {@code +} followed by whitespace. A more indented item starts a nested
 *       list, an indented line without a marker continues the item text.</li>
 *   <li><b>Ordered lists</b>: lines starting with one or more digits followed
 *       by a dot and whitespace (e.g. {@code 1. First}). The actual numbering
 *       is delegated to the browser via {@code <ol>}. Nesting works the same way
 *       as for the unordered lists, both list types can be mixed.</li>
 *   <li><b>Block quotes</b>: lines prefixed with {@code >}. Consecutive quoted
 *       lines are merged into a single {@code <blockquote>} containing one
 *       paragraph; a blank line ends the quote.</li>
 *   <li><b>Fenced code blocks</b>: blocks delimited by triple back-tick fences
 *       (<code>```</code>). The content is emitted verbatim inside
 *       {@code <pre><code>…</code></pre>} with HTML special characters escaped
 *       and original line breaks preserved.</li>
 *   <li><b>Indented code blocks</b>: contiguous lines indented by four spaces
 *       or a tab character (only when no other block is currently open).</li>
 *   <li><b>Horizontal rules</b>: a line consisting of three or more
 *       {@code -}, {@code *} or {@code _} characters renders as {@code <hr/>}.</li>
 *   <li><b>GFM tables</b>: a header row containing pipe characters followed
 *       by a separator row (e.g. {@code |---|:--:|---:|}) and arbitrary many
 *       data rows. Cells may contain inline formatting.</li>
 *   <li><b>Paragraphs</b>: any other non-empty line is folded into a paragraph
 *       block. Lines are joined with a single space; a trailing backslash
 *       ({@code \}) at the end of a line forces a {@code <br/>} between the
 *       two adjacent lines. A blank line terminates the paragraph.</li>
 * </ul>
 *
 * <h4>Supported inline syntax</h4>
 * <ul>
 *   <li><b>Bold</b>: {@code **text**} → {@code <strong>text</strong>}</li>
 *   <li><b>Italic</b>: {@code _text_} → {@code <em>text</em>}</li>
 *   <li><b>Inline code</b>: {@code `text`} or {@code ``text``} →
 *       {@code <code>text</code>}</li>
 *   <li><b>Hyperlink</b>: {@code [text](url)} → {@code <a href="url">text</a>}</li>
 *   <li><b>Image</b>: {@code ![alt](src)} →
 *       {@code <img alt="alt" src="src"/>}</li>
 * </ul>
 *
 * <h4>Limitations</h4>
 * <p>
 * In order to keep the implementation small the converter intentionally omits
 * several features. In particular it does <em>not</em> support blank lines inside lists,
 * setext-style headings ({@code ===}/{@code ---} underlines), reference-style
 * links, HTML pass-through, footnotes, task lists or strike-through.
 * Heading identifiers are not checked for uniqueness and a heading should not contain a link,
 * because its text is rendered into the anchor of the table of contents.
 * Inline emphasis is detected with a single
 * non-greedy regular expression, so pathological combinations of asterisks
 * and underscores may not be parsed exactly as in CommonMark / GFM.
 *
 * <h4>Thread-safety</h4>
 * <p>
 * The converter itself holds no mutable instance state – each call to
 * {@link #render(Element, String)} works against a fresh, internal state
 * holder – so a single instance can be safely shared between threads, as long
 * as each thread renders into its own {@link Element} target.
 *
 * <h4>Usage</h4>
 * <pre class="pre">
 * String markdown = """
 *         # Release notes
 *
 *         The new version brings the following highlights:
 *
 *         - **Markdown** support for project pages
 *         - GFM _tables_ and fenced code blocks
 *         - More details on the [project page](https://ujorm.org)
 *         """;
 *
 * try (var html = HtmlElement.of("Release notes", response)) {
 *     new MarkdownToHtmlConverter().render(html.getBody(), markdown);
 * }
 * </pre>
 *
 * @see Element
 * @see org.ujorm.tools.web.HtmlElement
 */
public final class MarkdownToHtmlConverter {

    private static final char BREAK_MARKER = '\n';
    /** Cached delimiter for {@link String#split(String, int)} — avoids per-call allocation. */
    private static final String BREAK_SPLIT = String.valueOf(BREAK_MARKER);
    private static final String STRONG = "strong";
    private static final String EM = "em";
    private static final String CODE = "code";
    private static final String BLOCKQUOTE = "blockquote";

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    /** A heading text with trailing attributes like {@code {#id .class}}; group 1 = text, 2 = attributes. */
    private static final Pattern HEADING_ATTRS = Pattern.compile("^(.+?)\\s*\\{((?:\\s*[#.][A-Za-z][\\w-]*)+)\\s*}$");
    private static final Pattern ATTR = Pattern.compile("([#.])([A-Za-z][\\w-]*)");
    private static final Pattern TOC = Pattern.compile("^\\[TOC]$", Pattern.CASE_INSENSITIVE);
    /** The CSS class of a heading excluded from the table of contents. */
    private static final String UNLISTED = "unlisted";
    /** Ordered ({@code 1.}) or unordered ({@code -}, {@code *}, {@code +}) list item; group 1 is digits only for {@code <ol>}. */
    private static final Pattern LIST = Pattern.compile("^(?:(\\d+)\\.|[*+\\-])\\s+(.+)$");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");
    private static final Pattern INDENTED_CODE = Pattern.compile("^(?: {4}|\\t)(.*)$");
    private static final Pattern TABLE_CELL_SEP = Pattern.compile(":?-+:?");
    private static final Pattern INLINE = Pattern.compile(
            "(`+)(.+?)\\1"                         // 1=backtick delimiter, 2=code
                    + "|!\\[([^]]*)]\\(([^)]+)\\)"           // 3=alt, 4=src
                    + "|\\[([^]]+)]\\(([^)]+)\\)"            // 5=text, 6=href
                    + "|\\*\\*(.+?)\\*\\*"                   // 7=bold
                    + "|_(.+?)_"                             // 8=italic
    );

    /** Disallowed URL schemes for hyperlinks (XSS hardening). */
    private static final Pattern UNSAFE_HREF = Pattern.compile(
            "^\\s*(?:javascript|vbscript|data)\\s*:", Pattern.CASE_INSENSITIVE);
    /** Disallowed URL schemes for image sources – data: is left intact for inline base64 images. */
    private static final Pattern UNSAFE_SRC = Pattern.compile(
            "^\\s*(?:javascript|vbscript)\\s*:", Pattern.CASE_INSENSITIVE);
    /** Replacement href used when a link points to an unsafe scheme. */
    private static final String SAFE_FALLBACK_HREF = "#";

    /** Write heading anchors as {@code <a name>} instead of the {@code id} attribute. */
    private final boolean nameAnchors;

    /** The converter writes heading identifiers as the {@code id} attribute. */
    public MarkdownToHtmlConverter() {
        this(false);
    }

    /**
     * @param nameAnchors Write heading identifiers as {@code <a name>} elements,
     *                    for HTML 3.2 viewers like the Swing {@code JEditorPane}.
     */
    public MarkdownToHtmlConverter(boolean nameAnchors) {
        this.nameAnchors = nameAnchors;
    }

    /**
     * Renders the markdown content into the parent HTML element.
     * <p>
     * The input is materialized into a {@link List} of lines because the parser
     * needs random access — table detection peeks one line ahead at the
     * separator row and {@link #renderTable} consumes a contiguous slice of
     * subsequent rows. A plain {@link java.util.stream.Stream Stream} would
     * require a push-back buffer for the same effect.
     *
     * @param parent   target element to append rendered nodes into; must not be {@code null}.
     * @param markdown markdown source text; a {@code null} or empty value is silently ignored.
     */
    public void render(Element parent, String markdown) {
        Objects.requireNonNull(parent, "parent");
        if (Check.isEmpty(markdown)) {
            return;
        }
        var lines = markdown.lines().toList();
        var st = new State(parent);
        for (var i = 0; i < lines.size(); i++) {
            i = step(lines, i, st);
        }
        st.flushAll();
    }

    /** Processes a single line and returns the index of the last consumed line. */
    private int step(List<String> lines, int i, State st) {
        var raw = lines.get(i);
        var line = raw.strip();

        if (st.fence != null) {
            if (line.startsWith("```")) {
                st.flushFence();
            } else {
                st.fence.append(raw).append('\n');
            }
            return i;
        }
        if (line.startsWith("```")) {
            st.flushAll();
            st.fence = new StringBuilder();
            return i;
        }

        var indented = INDENTED_CODE.matcher(raw);
        if (indented.matches() && st.canStartIndentedCode()) {
            st.appendIndentedCode(indented.group(1));
            return i;
        }
        st.flushIndentedCode();

        if (line.isEmpty()) {
            st.flushAll();
            return i;
        }
        if (HORIZONTAL_RULE.matcher(line).matches()) {
            st.flushAll();
            st.parent.addElement(Html.HR);
            return i;
        }
        var heading = Heading.of(line);
        if (heading != null) {
            st.flushAll();
            renderHeading(st.parent, heading);
            return i;
        }
        if (TOC.matcher(line).matches()) {
            st.flushAll();
            renderToc(st.parent, lines);
            return i;
        }
        if (line.startsWith(">")) {
            st.appendQuote(line.substring(1).stripLeading());
            return i;
        }
        st.flushQuote();

        if (line.contains("|") && i + 1 < lines.size() && isTableSeparator(lines.get(i + 1))) {
            var headers = splitTableRow(line);
            if (!headers.isEmpty()) {
                st.flushAll();
                return renderTable(st.parent, headers, lines, i);
            }
        }

        var list = LIST.matcher(line);
        if (list.matches()) {
            st.appendListItem(list.group(1) != null ? Html.OL : Html.UL, indentOf(raw), list.group(2).strip());
            return i;
        }
        if (st.lists.isEmpty() || indentOf(raw) == 0) {
            st.endList();
        }
        st.appendText(line);
        return i;
    }

    /** Returns the width of the leading whitespace, a tab counts as four spaces. */
    private static int indentOf(String raw) {
        var result = 0;
        for (var i = 0; i < raw.length() && Character.isWhitespace(raw.charAt(i)); i++) {
            result += raw.charAt(i) == '\t' ? 4 : 1;
        }
        return result;
    }

    // --- Headings and the table of contents ------------------------------

    /** A parsed heading line, the {@code id} is {@code null} if it is missing. */
    private record Heading(int level, String text, String id, List<String> classes) {

        /** Parses a stripped line or returns {@code null} if the line is not a heading. */
        static Heading of(String line) {
            var heading = HEADING.matcher(line);
            if (!heading.matches()) {
                return null;
            }
            var text = heading.group(2).strip();
            var attrs = HEADING_ATTRS.matcher(text);
            if (!attrs.matches()) {
                return new Heading(heading.group(1).length(), text, null, List.of());
            }
            String id = null;
            var classes = new ArrayList<String>();
            for (var attr = ATTR.matcher(attrs.group(2)); attr.find(); ) {
                if (attr.group(1).equals("#")) {
                    id = attr.group(2);
                } else {
                    classes.add(attr.group(2));
                }
            }
            return new Heading(heading.group(1).length(), attrs.group(1), id, classes);
        }

        boolean listed() {
            return id != null && !classes.contains(UNLISTED);
        }
    }

    /** Renders a heading with its identifier and CSS classes. */
    private void renderHeading(Element parent, Heading heading) {
        var element = parent.addHeadingX(heading.level(), heading.classes().toArray(String[]::new));
        if (heading.id() != null && nameAnchors) {
            element = element.addElement(Html.A).setName(heading.id());
        } else {
            element.setId(heading.id());
        }
        appendInline(element, heading.text());
    }

    /**
     * Renders the table of contents: a nested list of links to the listed headings
     * outside code blocks. A heading level deeper by more than one is nested by one level only.
     * <p>
     * An indented line is a code block only at a block boundary, the same way as in the {@link #step} method,
     * so an indented heading inside a list or after a paragraph text is listed.
     */
    private void renderToc(Element parent, List<String> lines) {
        var headings = new ArrayList<Heading>();
        var fence = false;
        var codeAllowed = true;
        for (var raw : lines) {
            var line = raw.strip();
            if (line.startsWith("```")) {
                fence = !fence;
                codeAllowed = !fence;
                continue;
            }
            if (fence || codeAllowed && INDENTED_CODE.matcher(raw).matches()) {
                continue;
            }
            var heading = Heading.of(line);
            if (heading != null && heading.listed()) {
                headings.add(heading);
            }
            codeAllowed = heading != null
                    || line.isEmpty()
                    || HORIZONTAL_RULE.matcher(line).matches()
                    || TOC.matcher(line).matches();
        }
        if (headings.isEmpty()) {
            return;
        }
        var minLevel = headings.stream().mapToInt(Heading::level).min().getAsInt();
        var lists = new ArrayList<Element>(List.of(parent.addUnorderedlist("toc")));
        var items = new ArrayList<Element>();
        for (var heading : headings) {
            var depth = Math.min(heading.level() - minLevel, items.size());
            trim(lists, depth + 1);
            trim(items, depth);
            if (lists.size() == depth) {
                lists.add(items.get(depth - 1).addUnorderedlist());
            }
            items.add(lists.get(depth).addListItem());
            appendInline(items.get(depth).addAnchor("#" + heading.id()), heading.text());
        }
    }

    /** Removes the last items of the list to keep the required size at most. */
    private static void trim(List<?> list, int size) {
        if (list.size() > size) {
            list.subList(size, list.size()).clear();
        }
    }

    // --- Tables ----------------------------------------------------------

    /** A row like {@code |---|:--:|---:|} (with optional alignment colons). */
    private static boolean isTableSeparator(String row) {
        var cells = splitTableRow(row);
        if (cells.isEmpty()) {
            return false;
        }
        for (var c : cells) {
            if (!TABLE_CELL_SEP.matcher(c).matches()) {
                return false;
            }
        }
        return true;
    }

    /** Splits a pipe-separated table row. */
    private static List<String> splitTableRow(String row) {
        var s = row.strip();
        var start = s.startsWith("|") ? 1 : 0;
        var end = s.endsWith("|") ? s.length() - 1 : s.length();
        if (start >= end) {
            return List.of();
        }
        var parts = s.substring(start, end).split("\\|", -1);
        var out = new ArrayList<String>(parts.length);
        for (var p : parts) {
            out.add(p.strip());
        }
        return out;
    }

    /** Renders the GFM table starting at the header row and returns the last consumed line index. */
    private int renderTable(Element parent, List<String> headers, List<String> lines, int start) {
        var table = parent.addTable();
        appendTableCells(table.addTableHead().addTableRow(), headers, true);
        var body = table.addTableBody();
        var i = start + 2; // skip header + separator rows
        while (i < lines.size() && lines.get(i).contains("|")) {
            var cells = splitTableRow(lines.get(i));
            if (!cells.isEmpty()) {
                appendTableCells(body.addTableRow(), cells, false);
            }
            i++;
        }
        return i - 1;
    }

    /** Appends one table row with inline parsing into {@code <th>} or {@code <td>} cells. */
    private void appendTableCells(Element tr, List<String> cells, boolean header) {
        for (var c : cells) {
            appendInline(header ? tr.addElement(Html.TH) : tr.addTableDetail(), c);
        }
    }

    // --- Inline & Block rendering ----------------------------------------

    /** Renders inline content, splitting on the {@link #BREAK_MARKER}. */
    private void appendInline(Element target, String text) {
        var segments = text.split(BREAK_SPLIT, -1);
        for (var j = 0; j < segments.length; j++) {
            if (j > 0) target.addBreak();
            tokenizeSegment(target, segments[j]);
        }
    }

    /** Writes a {@code <pre><code>} block preserving raw line breaks while escaping HTML. */
    private void writeCodeBlock(Element parent, String content) {
        var code = parent.addElement(Html.PRE).addElement(CODE);
        var lines = content.split("\n", -1);
        for (var j = 0; j < lines.length; j++) {
            if (j > 0) code.addRawText("\n");
            code.addText(lines[j]);
        }
    }

    /** Tokenizes a single inline segment producing text, link, image, bold and italic nodes. */
    private void tokenizeSegment(Element target, String text) {
        var matcher = INLINE.matcher(text);
        var from = 0;
        while (matcher.find()) {
            if (matcher.start() > from) {
                target.addText(text.substring(from, matcher.start()));
            }
            if (matcher.group(1) != null) {
                target.addElement(CODE).addText(normalizeCodeSpan(matcher.group(2)));
            } else if (matcher.group(3) != null) {
                target.addImage(safeUrl(matcher.group(4), UNSAFE_SRC, ""), matcher.group(3));
            } else if (matcher.group(5) != null) {
                target.addAnchor(safeUrl(matcher.group(6), UNSAFE_HREF, SAFE_FALLBACK_HREF)).addText(matcher.group(5));
            } else if (matcher.group(7) != null) {
                target.addElement(STRONG).addText(matcher.group(7));
            } else {
                target.addElement(EM).addText(matcher.group(8));
            }
            from = matcher.end();
        }
        if (from < text.length()) {
            target.addText(text.substring(from));
        }
    }

    /** Strips the URL or returns {@code fallback} when it matches {@code unsafe}. */
    private static String safeUrl(String url, Pattern unsafe, String fallback) {
        return unsafe.matcher(url).find() ? fallback : url.strip();
    }

    /** Applies the Markdown rule that trims one balanced surrounding space from code span content. */
    private static String normalizeCodeSpan(String code) {
        if (code.length() > 1 && code.startsWith(" ") && code.endsWith(" ") && !code.isBlank()) {
            return code.substring(1, code.length() - 1);
        }
        return code;
    }

    // --- Mutable state holder --------------------------------------------

    /** Aggregates pending block-level state during a single render call. */
    private final class State {
        final Element parent;
        final StringBuilder paragraph = new StringBuilder();
        /** Open lists from the outermost one; the paragraph buffer holds the text of the last item. */
        final List<ListLevel> lists = new ArrayList<>();
        Element quote;
        StringBuilder quoteBuffer;
        StringBuilder fence;
        StringBuilder indented;
        boolean pendingBreak;

        State(Element parent) {
            this.parent = parent;
        }

        void flushAll() {
            flushParagraph();
            flushQuote();
            flushIndentedCode();
            flushFence();
            endList();
        }

        boolean canStartIndentedCode() {
            return paragraph.isEmpty() && lists.isEmpty() && quote == null;
        }

        void flushParagraph() {
            if (!paragraph.isEmpty()) {
                var target = lists.isEmpty() ? parent.addParagraph() : lists.get(lists.size() - 1).item;
                appendInline(target, paragraph.toString());
                paragraph.setLength(0);
            }
            pendingBreak = false;
        }

        /** Appends a line to the paragraph or list item text, a trailing backslash forces a line break. */
        void appendText(String line) {
            if (!paragraph.isEmpty()) {
                paragraph.append(pendingBreak ? BREAK_MARKER : ' ');
            }
            pendingBreak = line.endsWith("\\");
            paragraph.append(pendingBreak ? line.substring(0, line.length() - 1) : line);
        }

        void appendListItem(String type, int indent, String content) {
            flushParagraph();
            flushQuote();
            flushIndentedCode();
            while (lists.size() > 1 && indent <= lists.get(lists.size() - 2).indent) {
                lists.remove(lists.size() - 1);
            }
            var last = lists.isEmpty() ? null : lists.get(lists.size() - 1);
            if (last == null) {
                lists.add(new ListLevel(parent, type, indent));
            } else if (indent > last.indent) {
                lists.add(new ListLevel(last.item, type, indent));
            } else if (!type.equals(last.type)) {
                lists.set(lists.size() - 1, new ListLevel(last.container, type, last.indent));
            }
            var level = lists.get(lists.size() - 1);
            level.item = level.list.addListItem();
            appendText(content);
        }

        void endList() {
            if (!lists.isEmpty()) {
                flushParagraph();
                lists.clear();
            }
        }

        void appendQuote(String content) {
            flushParagraph();
            flushIndentedCode();
            endList();
            if (quote == null) {
                quote = parent.addElement(BLOCKQUOTE);
                quoteBuffer = new StringBuilder(content);
            } else {
                quoteBuffer.append(' ').append(content);
            }
        }

        void flushQuote() {
            if (quote != null) {
                appendInline(quote.addParagraph(), quoteBuffer.toString());
                quote = null;
                quoteBuffer = null;
            }
        }

        void flushFence() {
            if (fence != null) {
                writeCodeBlock(parent, fence.toString());
                fence = null;
            }
        }

        void appendIndentedCode(String content) {
            if (indented == null) {
                indented = new StringBuilder(content);
            } else {
                indented.append('\n').append(content);
            }
        }

        void flushIndentedCode() {
            if (indented != null) {
                writeCodeBlock(parent, indented.toString());
                indented = null;
            }
        }
    }

    /** An open list of the required indentation, the {@code item} is its last item. */
    private static final class ListLevel {
        final Element container;
        final Element list;
        final String type;
        final int indent;
        Element item;

        ListLevel(Element container, String type, int indent) {
            this.container = container;
            this.list = Html.UL.equals(type) ? container.addUnorderedlist() : container.addOrderedList();
            this.type = type;
            this.indent = indent;
        }
    }
}

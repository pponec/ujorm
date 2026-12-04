package org.ujorm.tools.markdown;

import org.ujorm.tools.Check;
import org.ujorm.tools.web.Element;
import org.ujorm.tools.web.Html;
import org.ujorm.tools.xml.builder.XmlPrinter;

import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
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
 *       {@code <ul class="toc">} with links to all rendered headings having an identifier.</li>
 *   <li><b>Unordered lists</b>: lines starting with {@code -}, {@code *} or
 *       {@code +} followed by whitespace. A more indented item starts a nested
 *       list, an indented line without a marker continues the item text,
 *       an unindented one ends the list.</li>
 *   <li><b>Ordered lists</b>: lines starting with one or more digits followed
 *       by a dot and whitespace (e.g. {@code 1. First}). The actual numbering
 *       is delegated to the browser via {@code <ol>}. Nesting works the same way
 *       as for the unordered lists, both list types can be mixed.</li>
 *   <li><b>Block quotes</b>: lines prefixed with {@code >}. Consecutive quoted
 *       lines are merged into a single {@code <blockquote>} containing one
 *       paragraph; any line without the prefix ends the quote.</li>
 *   <li><b>Fenced code blocks</b>: blocks delimited by triple back-tick fences
 *       (<code>```</code>), a language name after the opening fence is ignored.
 *       The content is emitted verbatim inside {@code <pre><code>…</code></pre>}
 *       with HTML special characters escaped and original line breaks preserved.</li>
 *   <li><b>Indented code blocks</b>: contiguous lines indented by four spaces
 *       or a tab character (only when no other block is currently open).</li>
 *   <li><b>Horizontal rules</b>: a line consisting of three or more
 *       {@code -}, {@code *} or {@code _} characters renders as {@code <hr/>}.</li>
 *   <li><b>GFM tables</b>: a header row containing pipe characters followed
 *       by a separator row (e.g. {@code |---|:--:|---:|}, the alignment is ignored)
 *       and arbitrary many data rows. Cells may contain inline formatting.</li>
 *   <li><b>Paragraphs</b>: any other non-empty line is folded into a paragraph
 *       block. Lines are joined with a single space; a trailing backslash
 *       ({@code \}) at the end of a line forces a {@code <br/>} between the
 *       two adjacent lines (in list items and quotes too). A blank line terminates the paragraph.</li>
 * </ul>
 *
 * <h4>Supported inline syntax</h4>
 * <ul>
 *   <li><b>Bold</b>: {@code **text**} → {@code <strong>text</strong>}</li>
 *   <li><b>Italic</b>: {@code _text_} → {@code <em>text</em>}, an underscore inside a word is a plain text</li>
 *   <li><b>Inline code</b>: {@code `text`} or {@code ``text``} →
 *       {@code <code>text</code>}</li>
 *   <li><b>Hyperlink</b>: {@code [text](url)} → {@code <a href="url">text</a>}</li>
 *   <li><b>Image</b>: {@code ![alt](src)} →
 *       {@code <img alt="alt" src="src"/>}</li>
 * </ul>
 * The URL schemes {@code javascript:} and {@code vbscript:} are replaced in both links and images,
 * the scheme {@code data:} in links only.
 *
 * <h4>Limitations</h4>
 * <p>
 * In order to keep the implementation small the converter intentionally omits
 * several features. In particular it does <em>not</em> support blank lines inside lists,
 * setext-style headings ({@code ===}/{@code ---} underlines), reference-style
 * links, link titles, HTML pass-through, footnotes, task lists or strike-through.
 * The text of bold, italic and link elements is not formatted further.
 * Heading identifiers are not checked for uniqueness and a heading should not contain a link,
 * because its text is rendered into the anchor of the table of contents.
 * Inline elements are detected with a single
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

    /** Separates the lines of a code block and the lines of a paragraph joined by a forced line break. */
    private static final String LINE_BREAK = "\n";
    private static final String FENCE = "```";
    private static final String STRONG = "strong";
    private static final String EM = "em";
    private static final String CODE = "code";
    private static final String BLOCKQUOTE = "blockquote";
    /** The CSS class of a heading excluded from the table of contents. */
    private static final String UNLISTED = "unlisted";

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    /** A heading text with trailing attributes like {@code {#id .class}}; group 1 = text, 2 = attributes. */
    private static final Pattern HEADING_ATTRS = Pattern.compile("^(.+?)\\s*\\{((?:\\s*[#.][A-Za-z][\\w-]*)+)\\s*}$");
    private static final Pattern ATTR = Pattern.compile("([#.])([A-Za-z][\\w-]*)");
    private static final Pattern TOC = Pattern.compile("^\\[TOC]$", Pattern.CASE_INSENSITIVE);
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
                    + "|(?<!\\w)_(.+?)_(?!\\w)",             // 8=italic outside a word
            Pattern.UNICODE_CHARACTER_CLASS);

    /** Control characters and spaces, which browsers ignore inside a URL scheme. */
    private static final Pattern URL_IGNORED_CHARS = Pattern.compile("[\\x00-\\x20\\x7F]");
    /** Disallowed URL schemes for hyperlinks (XSS hardening). */
    private static final Pattern UNSAFE_HREF = Pattern.compile("(?:javascript|vbscript|data):", Pattern.CASE_INSENSITIVE);
    /** Disallowed URL schemes for image sources – data: is left intact for inline base64 images. */
    private static final Pattern UNSAFE_SRC = Pattern.compile("(?:javascript|vbscript):", Pattern.CASE_INSENSITIVE);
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
     *
     * @param parent   target element to append rendered nodes into; must not be {@code null}.
     * @param markdown markdown source text; a {@code null} or empty value is silently ignored.
     */
    public void render(Element parent, String markdown) {
        Objects.requireNonNull(parent, "parent");
        if (!Check.isEmpty(markdown)) {
            render(new State(parent, markdown.lines().toList(), true));
        }
    }

    /** Renders all lines of the state, the lines are random access for the table detection. */
    private void render(State st) {
        for (var i = 0; i < st.lines.size(); i++) {
            i = step(st, i);
        }
        st.flushAll();
    }

    /** Processes a single line and returns the index of the last consumed line. */
    private int step(State st, int i) {
        var raw = st.lines.get(i);
        var line = raw.strip();

        if (st.fence) {
            if (line.startsWith(FENCE)) {
                st.flushCode();
            } else {
                st.code.append(raw).append(LINE_BREAK);
            }
            return i;
        }
        if (line.startsWith(FENCE)) {
            st.flushAll();
            st.fence = true;
            return i;
        }
        var indented = INDENTED_CODE.matcher(raw);
        if (indented.matches() && st.canStartIndentedCode()) {
            st.code.append(indented.group(1)).append(LINE_BREAK);
            return i;
        }
        st.flushCode();

        if (line.isEmpty()) {
            st.flushAll();
            return i;
        }
        if (HORIZONTAL_RULE.matcher(line).matches()) {
            st.flushAll();
            st.parent.addElement(Html.HR);
            return i;
        }
        var heading = HEADING.matcher(line);
        if (heading.matches()) {
            st.flushAll();
            renderHeading(st, Heading.of(heading));
            return i;
        }
        if (TOC.matcher(line).matches()) {
            st.flushAll();
            if (st.withToc) {
                renderToc(st.parent, listedHeadings(st.lines));
            }
            return i;
        }
        if (line.startsWith(">")) {
            st.appendQuote(line.substring(1).stripLeading());
            return i;
        }
        if (st.quote) {
            st.flushAll(); // A line without the prefix ends the quote
        }

        if (line.contains("|") && i + 1 < st.lines.size() && isTableSeparator(st.lines.get(i + 1))) {
            var headers = splitTableRow(line);
            if (!headers.isEmpty()) {
                st.flushAll();
                return renderTable(st.parent, headers, st.lines, i);
            }
        }

        var list = LIST.matcher(line);
        if (list.matches()) {
            st.appendListItem(list.group(1) != null, indentOf(raw), list.group(2).strip());
            return i;
        }
        if (!st.lists.isEmpty() && indentOf(raw) == 0) {
            st.flushAll(); // An unindented line ends the list
        }
        st.appendText(line);
        return i;
    }

    /** Renders a heading with its identifier and CSS classes, a listed heading is collected for the TOC. */
    private void renderHeading(State st, Heading heading) {
        if (heading.listed()) {
            st.headings.add(heading);
        }
        var element = st.parent.addHeadingX(heading.level(), heading.classes().toArray(String[]::new));
        if (!heading.id().isEmpty()) {
            if (nameAnchors) {
                element = element.addElement(Html.A).setName(heading.id());
            } else {
                element.setId(heading.id());
            }
        }
        appendInline(element, heading.text());
    }

    /**
     * Collects the listed headings by a dry run of the renderer,
     * so the table of contents links exactly the rendered headings.
     */
    private List<Heading> listedHeadings(List<String> lines) {
        var dryRun = new State(new Element(Html.DIV, XmlPrinter.forHtml(Writer.nullWriter()), 0), lines, false);
        render(dryRun);
        return dryRun.headings;
    }

    /** Returns the width of the leading whitespace, a tab counts as four spaces. */
    private int indentOf(String raw) {
        var result = 0;
        for (var i = 0; i < raw.length() && Character.isWhitespace(raw.charAt(i)); i++) {
            result += raw.charAt(i) == '\t' ? 4 : 1;
        }
        return result;
    }

    // --- Table of contents -----------------------------------------------

    /**
     * Renders the table of contents: a nested list of links to the headings.
     * A heading level deeper by more than one is nested by one level only.
     */
    private void renderToc(Element parent, List<Heading> headings) {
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

    // --- Tables ----------------------------------------------------------

    /** A row like {@code |---|:--:|---:|} (with optional alignment colons). */
    private boolean isTableSeparator(String row) {
        var cells = splitTableRow(row);
        return !cells.isEmpty() && cells.stream().allMatch(c -> TABLE_CELL_SEP.matcher(c).matches());
    }

    /** Splits a pipe-separated table row into the stripped cells. */
    private List<String> splitTableRow(String row) {
        var s = row.strip();
        var start = s.startsWith("|") ? 1 : 0;
        var end = s.endsWith("|") ? s.length() - 1 : s.length();
        return start < end
                ? List.of(s.substring(start, end).split("\\|", -1)).stream().map(String::strip).toList()
                : List.of();
    }

    /** Renders the GFM table starting at the header row and returns the last consumed line index. */
    private int renderTable(Element parent, List<String> headers, List<String> lines, int start) {
        var table = parent.addTable();
        appendTableRow(table.addTableHead(), Html.TH, headers);
        var body = table.addTableBody();
        var i = start + 2; // Skip the header and separator rows
        for (; i < lines.size() && lines.get(i).contains("|"); i++) {
            appendTableRow(body, Html.TD, splitTableRow(lines.get(i)));
        }
        return i - 1;
    }

    /** Appends a row of the inline formatted cells, an empty row is skipped. */
    private void appendTableRow(Element rows, String cellName, List<String> cells) {
        if (!cells.isEmpty()) {
            var tr = rows.addTableRow();
            cells.forEach(cell -> appendInline(tr.addElement(cellName), cell));
        }
    }

    // --- Inline rendering ------------------------------------------------

    /** Renders inline content, a {@link #LINE_BREAK} is written as the {@code <br/>} element. */
    private void appendInline(Element target, String text) {
        var segments = text.split(LINE_BREAK, -1);
        for (var j = 0; j < segments.length; j++) {
            if (j > 0) {
                target.addBreak();
            }
            tokenizeSegment(target, segments[j]);
        }
    }

    /** Tokenizes a single inline segment producing text, code, image, link, bold and italic nodes. */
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

    /** Strips the URL or returns the {@code fallback} when its scheme is unsafe, the ignored characters are skipped. */
    private String safeUrl(String url, Pattern unsafe, String fallback) {
        var result = url.strip();
        return unsafe.matcher(URL_IGNORED_CHARS.matcher(result).replaceAll("")).lookingAt() ? fallback : result;
    }

    /** Applies the Markdown rule that trims one balanced surrounding space from code span content. */
    private String normalizeCodeSpan(String code) {
        if (code.length() > 1 && code.startsWith(" ") && code.endsWith(" ") && !code.isBlank()) {
            return code.substring(1, code.length() - 1);
        }
        return code;
    }

    // --- Inner classes ---------------------------------------------------

    /** Aggregates pending block-level state during a single render call. */
    private final class State {
        final Element parent;
        final List<String> lines;
        /** Render the table of contents, the dry run collecting the headings does not. */
        final boolean withToc;
        /** The rendered headings listed in the table of contents. */
        final List<Heading> headings = new ArrayList<>();
        /** Text of the open paragraph, list item or quote. */
        final StringBuilder paragraph = new StringBuilder();
        /** Open lists from the outermost one; the paragraph buffer holds the text of the last item. */
        final List<ListLevel> lists = new ArrayList<>();
        /** Lines of the open code block, each one is terminated by a newline. */
        final StringBuilder code = new StringBuilder();
        /** The code buffer belongs to a fenced block, which may be empty. */
        boolean fence;
        /** The paragraph buffer belongs to a block quote. */
        boolean quote;
        /** The last appended line ends with a forced line break. */
        boolean pendingBreak;

        State(Element parent, List<String> lines, boolean withToc) {
            this.parent = parent;
            this.lines = lines;
            this.withToc = withToc;
        }

        void flushAll() {
            flushParagraph();
            flushCode();
            lists.clear();
        }

        boolean canStartIndentedCode() {
            return paragraph.isEmpty() && lists.isEmpty() && !quote;
        }

        /** Writes the paragraph buffer into the last list item, a block quote or a new paragraph. */
        void flushParagraph() {
            if (!paragraph.isEmpty()) {
                var target = !lists.isEmpty() ? lastList().item
                        : quote ? parent.addElement(BLOCKQUOTE).addParagraph()
                        : parent.addParagraph();
                appendInline(target, paragraph.toString());
                paragraph.setLength(0);
            }
            pendingBreak = false;
            quote = false;
        }

        /** Appends a line to the paragraph buffer, a trailing backslash forces a line break. */
        void appendText(String line) {
            if (!paragraph.isEmpty()) {
                paragraph.append(pendingBreak ? LINE_BREAK : " ");
            }
            pendingBreak = line.endsWith("\\");
            paragraph.append(pendingBreak ? line.substring(0, line.length() - 1) : line);
        }

        void appendQuote(String content) {
            if (!quote) {
                flushAll();
                quote = true;
            }
            appendText(content);
        }

        /** Starts a new list item, the indentation selects the list level. */
        void appendListItem(boolean ordered, int indent, String content) {
            flushParagraph();
            while (lists.size() > 1 && indent <= lists.get(lists.size() - 2).indent) {
                lists.remove(lists.size() - 1);
            }
            if (lists.isEmpty()) {
                lists.add(new ListLevel(parent, ordered, indent));
            } else {
                var last = lastList();
                if (indent > last.indent) {
                    lists.add(new ListLevel(last.item, ordered, indent));
                } else if (ordered != last.ordered) {
                    lists.set(lists.size() - 1, new ListLevel(last.container, ordered, last.indent));
                }
            }
            var level = lastList();
            level.item = level.list.addListItem();
            appendText(content);
        }

        ListLevel lastList() {
            return lists.get(lists.size() - 1);
        }

        /** Writes the code block, the line breaks are raw because the text escaping replaces them. */
        void flushCode() {
            if (fence || !code.isEmpty()) {
                var element = parent.addPreformatted().addElement(CODE);
                var codeLines = code.toString().split(LINE_BREAK, -1);
                for (var j = 0; j < codeLines.length; j++) {
                    if (j > 0) {
                        element.addRawText(LINE_BREAK);
                    }
                    element.addText(codeLines[j]);
                }
                code.setLength(0);
                fence = false;
            }
        }
    }

    /** An open list of the required indentation, the {@code item} is its last item. */
    private static final class ListLevel {
        final Element container;
        final Element list;
        final boolean ordered;
        final int indent;
        Element item;

        ListLevel(Element container, boolean ordered, int indent) {
            this.container = container;
            this.list = ordered ? container.addOrderedList() : container.addUnorderedlist();
            this.ordered = ordered;
            this.indent = indent;
        }
    }

    /** A parsed heading, the {@code id} is empty if it is missing. */
    private record Heading(int level, String text, String id, List<String> classes) {

        /** Creates the heading from a matched {@link #HEADING} pattern. */
        static Heading of(Matcher heading) {
            var level = heading.group(1).length();
            var text = heading.group(2);
            var attrs = HEADING_ATTRS.matcher(text);
            if (!attrs.matches()) {
                return new Heading(level, text, "", List.of());
            }
            var id = "";
            var classes = new ArrayList<String>();
            for (var attr = ATTR.matcher(attrs.group(2)); attr.find(); ) {
                if (attr.group(1).equals("#")) {
                    id = attr.group(2);
                } else {
                    classes.add(attr.group(2));
                }
            }
            return new Heading(level, attrs.group(1), id, classes);
        }

        /** Is the heading listed in the table of contents? */
        boolean listed() {
            return !id.isEmpty() && !classes.contains(UNLISTED);
        }
    }

    // --- Static methods --------------------------------------------------

    /** Removes the last items of the list to keep the required size at most. */
    private static void trim(List<?> list, int size) {
        if (list.size() > size) {
            list.subList(size, list.size()).clear();
        }
    }
}

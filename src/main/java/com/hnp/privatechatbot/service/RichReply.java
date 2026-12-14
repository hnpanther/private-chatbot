package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.ReplyBlock;
import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.ChatMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Per-answer scanner shared by live SSE and persistence. Ranges refer to UTF-16 offsets
 * in normalized Markdown so the browser can render intervening prose without copying it.
 */
public final class RichReply {
    private static final int MAX_BLOCKS = 8;
    private static final int MAX_PAYLOAD = 65536;
    private static final int MAX_POINTS = 200;
    private static final int MAX_ROWS = 500;
    private static final int MAX_COLUMNS = 20;
    private static final Set<String> CHARTS = Set.of("bar", "line", "pie", "radar", "mixed");
    private static final Pattern DIAGRAM = Pattern.compile(
            "^(flowchart|graph|sequenceDiagram|erDiagram|classDiagram|gantt|mindmap|architecture-beta)\\s");
    private static final String COLOR = "(?:fill|stroke)\\h*:\\h*#[a-fA-F0-9]{3}(?:[a-fA-F0-9]{3})?";
    private static final String NODE_ID = "[A-Za-z_][A-Za-z_0-9-]{0,79}";
    // Match complete declarations with bounded numeric values, never arbitrary CSS expressions.
    private static final String PROPERTY = "(?:" + COLOR + "|stroke-width\\h*:\\h*[1-8]px"
            + "|stroke-dasharray\\h*:\\h*[1-9][0-9]?\\h+[1-9][0-9]?)";
    private static final Pattern NODE_STYLE = Pattern.compile(
            "(?:style|classDef)\\h+" + NODE_ID + "\\h+" + PROPERTY + "(?:\\h*,\\h*" + PROPERTY + "){0,3}\\h*;?");
    private static final Pattern CLASS_ASSIGNMENT = Pattern.compile(
            "class\\h+" + NODE_ID + "(?:\\h*,\\h*" + NODE_ID + "){0,119}\\h+" + NODE_ID + "\\h*;?");
    private static final Pattern CLASS_TOKEN = Pattern.compile("(?i)\\bclass\\b");
    // Code highlighters can label a graph as SQL, CSS or another language. Require graph syntax.
    private static final Pattern FLOW_FENCE = Pattern.compile("[a-z0-9_+#.-]{0,32}");
    private static final Pattern BARE_LABEL = Pattern.compile("(?i)mermaid(?:\\h+کپی)?");
    private static final Pattern FLOW_HEADER = Pattern.compile("^(?:flowchart|graph)\\h+(?:TD|TB|BT|LR|RL)\\h*;?\\h*\\n");
    private static final Pattern PLAIN_BREAK = Pattern.compile("(?i)<br\\h*/?>");
    private static final Pattern MERMAID_MARKER = Pattern.compile("(?im)^\\h*(?:```\\h*)?mermaid(?:\\h+کپی)?\\h*$");
    private static final Pattern RECOVERABLE_FENCE = Pattern.compile(
            "(?im)^\\h*```\\h*" + FLOW_FENCE.pattern() + "\\h*\\R\\s*(?:flowchart|graph)\\h+");
    private static final Pattern UNSAFE = Pattern.compile(
            "(?i)%%|[<>](?=[a-z/!])|\\b(click|href|link|links|callback|style|classDef|linkStyle|icon|img|image)\\b|(?:https?|javascript|data):|url\\s*\\(");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(8).maxNumberLength(32).maxStringLength(1200).build());
    }

    private final ChatBot bot;
    private final List<ReplyBlock> blocks = new ArrayList<>();
    private final StringBuilder line = new StringBuilder();
    private final StringBuilder body = new StringBuilder();
    private String fence;
    private int start;
    private int offset;
    private boolean thinking;
    private boolean bareDiagram;

    /** Keep all mutable state local to a single turn. */
    public RichReply(ChatBot bot) {
        this.bot = bot;
    }

    /** Recover previously rejected diagrams on read without rewriting stored answers. */
    public static String displayBlocks(ChatBot bot, ChatMessage message) {
        String stored = message.getRichBlocks();
        String visible = message.getDisplayContent();
        if (message.getRole() != ChatMessage.Role.ASSISTANT) return stored;
        boolean changed = !java.util.Objects.equals(visible, message.getContent());
        boolean recover = bot.isDiagramsEnabled() && (RECOVERABLE_FENCE.matcher(visible).find()
                || MERMAID_MARKER.matcher(visible).find());
        if (!changed && !recover) return stored;

        // Rebuild every range together so mixed replies keep their tables and charts in order.
        RichReply parser = new RichReply(bot);
        parser.feed(visible);
        var parsed = parser.finish();
        if (changed || parsed.stream().anyMatch(block -> block.type().equals("mermaid"))) {
            return serialize(parsed);
        }
        return stored;
    }

    /** Consume arbitrary token boundaries. Return newly closed blocks only. */
    public List<ReplyBlock> feed(String delta) {
        int before = blocks.size();
        for (int i = 0; i < delta.length() && blocks.size() < MAX_BLOCKS; i++) {
            char ch = delta.charAt(i);
            if (ch == '\r') continue;
            if (ch == '\n') {
                consumeLine();
                line.setLength(0);
            } else {
                line.append(ch);
            }
            offset++;
        }
        return List.copyOf(blocks.subList(before, blocks.size()));
    }

    /** A closing fence without a trailing newline is complete only at end of stream. */
    public List<ReplyBlock> finish() {
        if (!line.isEmpty() && blocks.size() < MAX_BLOCKS) consumeLine();
        line.setLength(0);
        if (bareDiagram && blocks.size() < MAX_BLOCKS) closeBlock();
        return List.copyOf(blocks);
    }

    /** Accept a standalone Mermaid label only when a diagram declaration follows it. */
    private void consumeLine() {
        String text = line.toString().strip();
        // A pasted code header can precede a second language fence. Consume both as one range.
        if (bareDiagram && body.isEmpty() && text.startsWith("```") && !text.equals("```")
                && FLOW_FENCE.matcher(text.substring(3).strip().toLowerCase(Locale.ROOT)).matches()) {
            fence = text.substring(3).strip().toLowerCase(Locale.ROOT);
            bareDiagram = false;
            return;
        }
        if (bareDiagram && text.startsWith("```") && !text.equals("```")) {
            int nextStart = offset - line.length();
            if (body.length() <= MAX_PAYLOAD) validate(body.toString().strip(), nextStart);
            bareDiagram = false;
            fence = null;
        }
        if (bareDiagram && body.isEmpty()) {
            if (text.isEmpty()) return;
            if (!DIAGRAM.matcher(text).find()) {
                bareDiagram = false;
                fence = null;
            }
        }
        if (fence == null) {
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.contains("<think>")) thinking = true;
            if (lower.contains("</think>")) thinking = false;
            if (!thinking && (text.startsWith("```") || BARE_LABEL.matcher(lower).matches())) {
                start = offset - line.length();
                bareDiagram = BARE_LABEL.matcher(lower).matches();
                fence = bareDiagram ? "mermaid" : lower.substring(3).strip();
                body.setLength(0);
            }
        } else if (text.equals("```")) {
            closeBlock();
        } else if (body.length() <= MAX_PAYLOAD) {
            body.append(line).append('\n');
        }
    }

    /** Finalize a block at its closing fence or at the end of an unfenced diagram. */
    private void closeBlock() {
        if (body.length() <= MAX_PAYLOAD) validate(body.toString().strip(), offset);
        fence = null;
        bareDiagram = false;
    }

    /** Drop ordinary comment lines and reject directives, interactive commands and unsafe styles. */
    private static String validatedDiagram(String source) {
        boolean flow = source.startsWith("flowchart") || source.startsWith("graph");
        var lines = new ArrayList<String>();
        for (String line : PLAIN_BREAK.matcher(source).replaceAll(" ").lines().toList()) {
            String trimmed = line.strip();
            if (flow && trimmed.startsWith("%%")) {
                if (trimmed.substring(2).stripLeading().startsWith("{")) return null;
                continue;
            }
            boolean declaration = flow && (NODE_STYLE.matcher(trimmed).matches()
                    || CLASS_ASSIGNMENT.matcher(trimmed).matches());
            if (!declaration && (UNSAFE.matcher(line).find() || flow && CLASS_TOKEN.matcher(line).find())) {
                return null;
            }
            lines.add(line);
        }
        return String.join("\n", lines).strip();
    }

    /** Fail closed to escaped Markdown for unsupported, disabled or malformed output. */
    private void validate(String source, int end) {
        if (source.isEmpty() || source.indexOf('\0') >= 0) return;
        if (bot.isDiagramsEnabled() && source.length() <= 8000 && source.lines().count() <= 120
                && DIAGRAM.matcher(source).find() && ("mermaid".equals(fence)
                || FLOW_FENCE.matcher(fence).matches() && FLOW_HEADER.matcher(source).find() && source.contains("-->"))) {
            String diagram = validatedDiagram(source);
            if (diagram != null) {
                blocks.add(new ReplyBlock("mermaid", start, end, diagram));
            }
            return;
        }
        boolean chart = "chart".equals(fence) && bot.isChartsEnabled();
        boolean table = "table".equals(fence) && bot.isTablesEnabled();
        if (!chart && !table) return;
        try {
            JsonNode data = JSON.readTree(source);
            if (data.isObject() && (!data.has("title") || label(data.get("title")))
                    && (chart ? validChart(data) : validTable(data))) {
                // Use plain maps for interoperability across the two Jackson generations.
                blocks.add(new ReplyBlock(fence, start, end, JSON.convertValue(data, Object.class)));
            }
        } catch (java.io.IOException | IllegalArgumentException ignored) {
            // Incomplete model syntax is ordinary text, not an application failure.
        }
    }

    /** Reject executable option objects, unexpected keys and PostgreSQL-incompatible strings. */
    private static boolean fields(JsonNode node, String... names) {
        var allowed = Set.of(names);
        return node.isObject() && node.properties().stream().allMatch(e -> allowed.contains(e.getKey()));
    }

    /** Ensure JSONB can represent escaped strings, including supplementary Unicode. */
    private static boolean text(JsonNode value, int max) {
        return value.isTextual() && value.asText().length() <= max &&
                value.asText().codePoints().noneMatch(c -> c == 0 || (c >= 0xd800 && c <= 0xdfff));
    }

    private static boolean label(JsonNode value) {
        return text(value, 160) && !value.asText().isBlank();
    }

    private static boolean array(JsonNode value, int max) {
        return value.isArray() && !value.isEmpty() && value.size() <= max;
    }

    /** Constrain the chart to rectangular finite series. Mixed charts select bar or line per series. */
    private static boolean validChart(JsonNode data) {
        String kind = data.path("chartType").asText();
        JsonNode categories = data.path("categories");
        JsonNode series = data.path("series");
        if (!fields(data, "title", "chartType", "unit", "categories", "series") || !CHARTS.contains(kind)
                || (data.has("unit") && !label(data.get("unit")))
                || !array(categories, MAX_POINTS) || !array(series, kind.equals("pie") ? 1 : 8)) return false;
        if (kind.equals("radar") && (categories.size() < 3 || categories.size() > 24)) return false;
        for (JsonNode category : categories) if (!label(category)) return false;
        for (JsonNode item : series) {
            if (!fields(item, "name", "type", "data") || !label(item.path("name"))
                    || !item.path("data").isArray() || item.get("data").size() != categories.size()) return false;
            if ((item.has("type") || kind.equals("mixed"))
                    && !Set.of("bar", "line").contains(item.path("type").asText())) return false;
            for (JsonNode number : item.get("data")) {
                if (!number.isNumber() || !Double.isFinite(number.doubleValue())
                        || (kind.equals("pie") && number.doubleValue() < 0)) return false;
            }
        }
        return true;
    }

    /** Table cells are scalar values, never HTML or formatter specifications. */
    private static boolean validTable(JsonNode data) {
        JsonNode columns = data.path("columns");
        if (!fields(data, "title", "columns", "rows") || !array(columns, MAX_COLUMNS)
                || !array(data.path("rows"), MAX_ROWS)) return false;
        for (JsonNode column : columns) if (!label(column)) return false;
        for (JsonNode row : data.get("rows")) {
            if (!row.isArray() || row.size() != columns.size()) return false;
            for (JsonNode cell : row) {
                if (!(text(cell, 1000) || cell.isBoolean() || cell.isNull()
                        || (cell.isNumber() && Double.isFinite(cell.doubleValue())))) return false;
            }
        }
        return true;
    }

    /** Persist only rich turns. Legacy consumers still receive the complete original answer. */
    public static String serialize(List<ReplyBlock> blocks) {
        if (blocks.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(blocks);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Cannot serialize validated reply", ex);
        }
    }

    /** Avoid modifying ordinary chat prompts when no visual output was requested. */
    public static String instructions(ChatBot bot, String prompt) {
        String request = prompt.toLowerCase(Locale.ROOT);
        if (!VISUAL_REQUEST.matcher(request).find()) return "";
        List<String> formats = new ArrayList<>();
        if (bot.isChartsEnabled()) formats.add("""
                chart: {"title":"Sales","chartType":"bar","categories":["A","B"],"series":[{"name":"Sales","data":[1,2]}]}
                Types: bar, line, pie (one series), radar (3+ categories), mixed (add type bar or line per series). Optional unit.""");
        if (bot.isTablesEnabled()) formats.add("""
                table: {"title":"Sales","columns":["Month","Sales"],"rows":[["A",1],["B",2]]}""");
        if (bot.isDiagramsEnabled()) formats.add("mermaid: plain flowchart, graph, sequenceDiagram, classDiagram, erDiagram, gantt, mindmap or architecture-beta source. Always label the fence mermaid. Use spaces instead of HTML line breaks. No HTML, URLs, actions or directives.");
        if (formats.isEmpty()) return "";
        return "For requested visuals use fenced Markdown. Start with three backticks plus the exact format name "
                + "on its own line, then the payload, then three backticks on a separate line. Use strict JSON for chart/table. "
                + "Use the user's language for labels. Never invent missing data. Examples of allowed formats:\n"
                + String.join("\n", formats);
    }

    private static final Pattern VISUAL_REQUEST = Pattern.compile(
            "نمودار|چارت|جدول|دیاگرام|فلوچارت|گراف|گانت|نقشه|ترسیم|بکش|رسم|تصویری|chart|plot|table|diagram|graph|mermaid|gantt|mindmap");
}

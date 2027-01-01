package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    private static final Set<String> CHARTS = Set.of(
            "bar", "horizontal_bar", "stacked_bar", "line", "pie", "radar", "mixed",
            "waterfall", "funnel", "gauge");
    /**
     * Diagram kinds compiled into {@code /js/vendor/mermaid/mermaid.min.js}.
     * Types absent from that file, such as ZenUML, stay plain text so the page never
     * tries to download an extra renderer. Longer names stay ahead of their prefixes.
     */
    private static final String DIAGRAM_NAME = "(?:flowchart|graph|sequenceDiagram|classDiagram|stateDiagram(?:-v2)?|"
            + "erDiagram|journey|gantt|pie|quadrantChart|requirementDiagram|gitGraph|mindmap|timeline|"
            + "sankey(?:-beta)?|xychart(?:-beta)?|block(?:-beta)?|packet(?:-beta)?|kanban|architecture(?:-beta)?|"
            + "treemap|radar(?:-beta)?|wardley(?:-beta)?|C4(?:Context|Container|Component|Dynamic|Deployment)|info)";
    private static final Pattern DIAGRAM = Pattern.compile("^" + DIAGRAM_NAME + "(?:\\s|$)");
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
    // Models often copy the one-line example instead of wrapping it in a fence.
    private static final Pattern PIE_HEADER = Pattern.compile("(?i)pie(?:\\h+showData)?");
    private static final Pattern PIE_TITLE = Pattern.compile("(?i)title\\h+(\\S.*)");
    private static final Pattern PIE_SLICE = Pattern.compile(
            "^\"([^\"\\n]{1,160})\"\\h*[:：]\\h*([+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+))\\h*$");
    private static final Pattern LABELED = Pattern.compile("(?i)^(chart|table)\\h*:\\h*(.*)$");
    private static final Pattern LABEL_PREFIX = Pattern.compile("(?i)^(chart|table)\\h*:\\h*");
    private static final Pattern RECOVERABLE_VISUAL = Pattern.compile(
            "(?im)^\\h*(?:```\\h*(?:chart|table|json)\\b|(?:chart|table)\\h*:)");
    // Stereotypes such as <<fork>> are legitimate. HTML, actions and any remote URL are not:
    // the diagram frame has no network access, and air-gapped hosts must not be given a URL to fetch.
    private static final Pattern UNSAFE = Pattern.compile(
            "(?i)(?<!<)</?[a-z][\\w:-]*|\\b(?:click|callback)\\b|\\bhref\\b|(?:https?|javascript|data):|url\\s*\\(");
    private static final Pattern FLOW_UNSAFE = Pattern.compile(
            "(?i)\\b(?:style|classDef|linkStyle|icon|img|image|link|links)\\b");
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
    /** Collects a chart:/table: object that was not wrapped in a closing fence. */
    private boolean loose;
    /** A bare mermaid pie stops at the first line that is not a title or a slice. */
    private boolean pieDiagram;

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
        boolean recoverDiagram = bot.isDiagramsEnabled() && (RECOVERABLE_FENCE.matcher(visible).find()
                || MERMAID_MARKER.matcher(visible).find());
        boolean recoverVisual = (bot.isChartsEnabled() || bot.isTablesEnabled())
                && RECOVERABLE_VISUAL.matcher(visible).find();
        if (!changed && !recoverDiagram && !recoverVisual) return stored;

        // Rebuild every range together so mixed replies keep their tables and charts in order.
        RichReply parser = new RichReply(bot);
        parser.feed(visible);
        var parsed = parser.finish();
        // A failed rescan must not hide widgets that were already validated at save time.
        if (parsed.isEmpty()) return stored;
        if (changed || recoverDiagram || recoverVisual) return serialize(parsed);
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
        if (loose && blocks.size() < MAX_BLOCKS && jsonShape(body.toString().strip()) == JsonShape.COMPLETE) {
            validate(body.toString().strip(), offset);
        }
        loose = false;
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
            if (text.isEmpty() || copyLabel(text)) return;
            if (PIE_HEADER.matcher(text).matches()) {
                pieDiagram = true;
            } else if (!DIAGRAM.matcher(text).find()) {
                bareDiagram = false;
                fence = null;
            }
        }
        // Keep the prose after the last slice outside the chart range.
        if (pieDiagram) {
            if (text.isEmpty() || body.isEmpty() || pieContinuation(text)) {
                if (body.length() <= MAX_PAYLOAD) body.append(line).append('\n');
                return;
            }
            int nextStart = offset - line.length();
            if (body.length() <= MAX_PAYLOAD) validate(body.toString().strip(), nextStart);
            pieDiagram = false;
            bareDiagram = false;
            fence = null;
            body.setLength(0);
        }
        // A rejected continuation is parsed again so a later fence on that line still opens.
        if (loose) {
            if (continueLoose(text)) return;
            loose = false;
            fence = null;
            body.setLength(0);
        }
        if (fence == null) {
            String lower = text.toLowerCase(Locale.ROOT);
            if (lower.contains("<think>")) thinking = true;
            if (lower.contains("</think>")) thinking = false;
            if (!thinking && tryLabeled(text)) return;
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

    /**
     * Accept {@code chart:} / {@code table:} followed by an object on the same line or the lines below.
     * Prose that only resembles the label stays ordinary Markdown.
     */
    private boolean tryLabeled(String text) {
        var labeled = LABELED.matcher(text);
        if (!labeled.matches()) return false;
        String payload = labeled.group(2).strip();
        if (!payload.isEmpty() && !payload.startsWith("{")) return false;
        start = offset - line.length();
        fence = labeled.group(1).toLowerCase(Locale.ROOT);
        body.setLength(0);
        if (payload.isEmpty()) {
            loose = true;
            return true;
        }
        JsonShape shape = jsonShape(payload);
        if (shape == JsonShape.REJECT) {
            fence = null;
            return false;
        }
        if (shape == JsonShape.COMPLETE) {
            validate(payload, offset);
            fence = null;
            return true;
        }
        loose = true;
        body.append(payload);
        return true;
    }

    /** Keep reading while the object is unfinished. A fence or a prose line ends the attempt. */
    private boolean continueLoose(String text) {
        if (text.startsWith("```")) return false;
        if (text.isEmpty()) return body.isEmpty();
        if (body.length() + line.length() + 1 > MAX_PAYLOAD) return false;
        String previous = body.toString();
        if (!body.isEmpty()) body.append('\n');
        body.append(line);
        JsonShape shape = jsonShape(body.toString().strip());
        if (shape == JsonShape.REJECT) {
            body.setLength(0);
            body.append(previous);
            return false;
        }
        if (shape == JsonShape.COMPLETE) {
            validate(body.toString().strip(), offset);
            loose = false;
            fence = null;
            body.setLength(0);
        }
        return true;
    }

    private enum JsonShape { COMPLETE, OPEN, REJECT }

    /** Split tokens stay open. Trailing prose and malformed objects are rejected. */
    private static JsonShape jsonShape(String source) {
        if (source.isEmpty() || source.indexOf('\0') >= 0) return JsonShape.REJECT;
        try {
            JSON.readTree(source);
            return JsonShape.COMPLETE;
        } catch (com.fasterxml.jackson.core.JsonParseException ex) {
            String message = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
            return message.contains("end-of-input") ? JsonShape.OPEN : JsonShape.REJECT;
        } catch (java.io.IOException ex) {
            return JsonShape.REJECT;
        }
    }

    /** Finalize a block at its closing fence or at the end of an unfenced diagram. */
    private void closeBlock() {
        if (body.length() <= MAX_PAYLOAD) validate(body.toString().strip(), offset);
        fence = null;
        bareDiagram = false;
        loose = false;
        pieDiagram = false;
    }

    /** The copy control's caption is sometimes emitted on its own line under the mermaid label. */
    private static boolean copyLabel(String text) {
        return text.equals("کپی") || text.equals("كپی") || text.equals("کپی کد") || text.equals("كپی کد");
    }

    private static boolean pieContinuation(String text) {
        return text.startsWith("%%") || PIE_TITLE.matcher(text).matches() || PIE_SLICE.matcher(text).matches();
    }

    /** Mermaid's bundled pie parser accepts zero and rejects a minus sign. */
    private static boolean negativePieSlice(String text) {
        var slice = PIE_SLICE.matcher(text);
        if (!slice.matches()) return false;
        try {
            double value = Double.parseDouble(slice.group(2));
            return !Double.isFinite(value) || value < 0;
        } catch (NumberFormatException ex) {
            return true;
        }
    }

    /** Drop ordinary comment lines and reject directives, interactive commands and unsafe styles. */
    private static String validatedDiagram(String source) {
        boolean flow = source.startsWith("flowchart") || source.startsWith("graph");
        var lines = new ArrayList<String>();
        for (String line : PLAIN_BREAK.matcher(source).replaceAll(" ").lines().toList()) {
            String trimmed = line.strip();
            // Comments are safe. An init directive is not, on any diagram type.
            if (trimmed.startsWith("%%")) {
                if (trimmed.substring(2).stripLeading().startsWith("{")) return null;
                continue;
            }
            boolean declaration = flow && (NODE_STYLE.matcher(trimmed).matches()
                    || CLASS_ASSIGNMENT.matcher(trimmed).matches());
            // A negative pie slice cannot be drawn by the local renderer, so keep the source as text.
            if (source.startsWith("pie") && negativePieSlice(trimmed)) return null;
            if (!declaration && (UNSAFE.matcher(line).find()
                    || flow && (FLOW_UNSAFE.matcher(line).find() || CLASS_TOKEN.matcher(line).find()))) {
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
        String payload = unlabeledJson(fence, source);
        String kind = visualKind(fence, payload);
        if (kind.isEmpty()) return;
        try {
            JsonNode data = JSON.readTree(payload);
            if ("chart".equals(kind)) {
                data = normalizeChart(data);
            }
            if (data.isObject() && (!data.has("title") || label(data.get("title")))
                    && ("chart".equals(kind) ? validChart(data) : validTable(data))) {
                // Use plain maps for interoperability across the two Jackson generations.
                blocks.add(new ReplyBlock(kind, start, end, JSON.convertValue(data, Object.class)));
            }
        } catch (java.io.IOException | IllegalArgumentException ignored) {
            // Incomplete model syntax is ordinary text, not an application failure.
        }
    }

    /** Drop a repeated chart:/table: prefix, including when the object continues on the next line. */
    private static String unlabeledJson(String fence, String source) {
        String trimmed = source.strip();
        var labeled = LABEL_PREFIX.matcher(trimmed);
        if (!labeled.lookingAt()) return trimmed;
        String declared = labeled.group(1).toLowerCase(Locale.ROOT);
        if (!"json".equals(fence) && !fence.equals(declared)) return trimmed;
        return trimmed.substring(labeled.end()).strip();
    }

    /**
     * A {@code json} fence is promoted only when the object matches a chart or table schema.
     * Other languages stay code so an example snippet is not turned into a widget by accident.
     */
    private String visualKind(String fence, String payload) {
        if ("chart".equals(fence) && bot.isChartsEnabled()) return "chart";
        if ("table".equals(fence) && bot.isTablesEnabled()) return "table";
        if (!"json".equals(fence)) return "";
        try {
            JsonNode data = JSON.readTree(payload);
            if (bot.isChartsEnabled() && validChart(normalizeChart(data))) return "chart";
            if (bot.isTablesEnabled() && validTable(data)) return "table";
        } catch (java.io.IOException ignored) {
            // Malformed JSON inside a json fence remains a code block.
        }
        return "";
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

    /**
     * Converts labeled point series (such as {@code ["Mehr", 120]} or {@code {"name":"Mehr","value":120}})
     * into the canonical {@code categories} + plain numeric {@code data} shape when {@code categories} is omitted.
     *
     * <p>Ambiguous payloads (unlabeled numbers, unexpected keys, or mismatched category lists across series)
     * are returned unchanged so {@link #validChart(JsonNode)} refuses them.
     */
    static JsonNode normalizeChart(JsonNode data) {
        if (data == null || !data.isObject()) return data;
        ObjectNode working = ((ObjectNode) data).deepCopy();

        // Normalize common chartType aliases (Phase 9.4 P4) and strip any untrusted computedTotal.
        working.remove("computedTotal");
        if (!working.has("chartType") && working.has("type") && working.get("type").isTextual()) {
            working.set("chartType", working.remove("type"));
        }
        if (!working.has("categories") && working.has("labels") && working.get("labels").isArray()) {
            working.set("categories", working.remove("labels"));
        }
        JsonNode rawSeries = working.get("series");
        if (rawSeries != null && rawSeries.isArray()) {
            for (JsonNode s : rawSeries) {
                if (s instanceof ObjectNode so && !so.has("data") && so.has("values") && so.get("values").isArray()) {
                    so.set("data", so.remove("values"));
                }
            }
        }
        String rawType = working.path("chartType").asText("").trim().toLowerCase(Locale.ROOT);
        String canonicalType = switch (rawType) {
            case "horizontal-bar", "horizontalbar", "hbar" -> "horizontal_bar";
            case "stacked-bar", "stackedbar", "stacked" -> "stacked_bar";
            default -> rawType;
        };
        if (!canonicalType.isEmpty() && !canonicalType.equals(working.path("chartType").asText(""))) {
            working.put("chartType", canonicalType);
        }

        // Gauge charts carry scalar value/target instead of categories/series.
        if ("gauge".equals(canonicalType)) {
            return working;
        }

        JsonNode existingCategories = working.get("categories");
        if (existingCategories == null || (existingCategories.isArray() && existingCategories.isEmpty())) {
            JsonNode series = working.get("series");
            if (series != null && series.isArray() && !series.isEmpty() && series.size() <= 8) {
                List<String> sharedCategories = null;
                ArrayNode normalizedSeries = JSON.createArrayNode();
                boolean allConverted = true;
                for (JsonNode item : series) {
                    if (!item.isObject() || !fields(item, "name", "type", "data")) {
                        allConverted = false;
                        break;
                    }
                    JsonNode points = item.get("data");
                    if (points == null || !points.isArray() || points.isEmpty() || points.size() > MAX_POINTS) {
                        allConverted = false;
                        break;
                    }
                    List<String> itemLabels = new ArrayList<>(points.size());
                    ArrayNode numericData = JSON.createArrayNode();
                    for (JsonNode point : points) {
                        JsonNode labelNode;
                        JsonNode valueNode;
                        if (point.isArray() && point.size() == 2) {
                            labelNode = point.get(0);
                            valueNode = point.get(1);
                        } else if (point.isObject() && fields(point, "name", "label", "value")
                                && point.has("value")
                                && (point.has("name") ^ point.has("label"))) {
                            labelNode = point.has("name") ? point.get("name") : point.get("label");
                            valueNode = point.get("value");
                        } else {
                            allConverted = false;
                            break;
                        }
                        if (!label(labelNode) || valueNode == null || !valueNode.isNumber()
                                || !Double.isFinite(valueNode.doubleValue())) {
                            allConverted = false;
                            break;
                        }
                        itemLabels.add(labelNode.asText());
                        numericData.add(valueNode);
                    }
                    if (!allConverted) break;
                    if (sharedCategories == null) {
                        sharedCategories = itemLabels;
                    } else if (!sharedCategories.equals(itemLabels)) {
                        allConverted = false;
                        break;
                    }
                    ObjectNode copyItem = ((ObjectNode) item).deepCopy();
                    copyItem.set("data", numericData);
                    normalizedSeries.add(copyItem);
                }
                if (allConverted && sharedCategories != null && !sharedCategories.isEmpty()) {
                    ArrayNode categoriesNode = JSON.createArrayNode();
                    sharedCategories.forEach(categoriesNode::add);
                    working.set("categories", categoriesNode);
                    working.set("series", normalizedSeries);
                }
            }
        }

        // Waterfall total is always calculated by the application using BigDecimal — never trusted from the model (Phase 9.4 P4).
        if ("waterfall".equals(canonicalType)) {
            JsonNode series = working.path("series");
            if (series.isArray() && series.size() == 1 && series.get(0).path("data").isArray()) {
                java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
                boolean ok = true;
                for (JsonNode n : series.get(0).path("data")) {
                    if (n == null || !n.isNumber() || !Double.isFinite(n.doubleValue())) {
                        ok = false;
                        break;
                    }
                    sum = sum.add(n.decimalValue());
                }
                if (ok) {
                    working.put("computedTotal", sum.stripTrailingZeros());
                }
            }
        }
        return working;
    }

    /** Constrain the chart to rectangular finite series (or scalar value/target for gauge). */
    private static boolean validChart(JsonNode data) {
        String kind = data.path("chartType").asText();
        if (!CHARTS.contains(kind)) return false;

        if ("gauge".equals(kind)) {
            if (!fields(data, "title", "chartType", "unit", "value", "target", "min", "max", "label")) return false;
            if (data.has("unit") && !label(data.get("unit"))) return false;
            if (data.has("label") && !label(data.get("label"))) return false;
            JsonNode val = data.get("value");
            if (val == null || !val.isNumber() || !Double.isFinite(val.doubleValue())) return false;
            for (String opt : List.of("target", "min", "max")) {
                if (data.has(opt) && (!data.get(opt).isNumber() || !Double.isFinite(data.get(opt).doubleValue()))) {
                    return false;
                }
            }
            if (data.has("min") && data.has("max") && data.get("min").doubleValue() >= data.get("max").doubleValue()) {
                return false;
            }
            return true;
        }

        JsonNode categories = data.path("categories");
        JsonNode series = data.path("series");
        boolean singleSeries = kind.equals("pie") || kind.equals("waterfall") || kind.equals("funnel");
        boolean nonNegative = kind.equals("pie") || kind.equals("funnel");
        if (!fields(data, "title", "chartType", "unit", "categories", "series", "computedTotal")
                || (data.has("unit") && !label(data.get("unit")))
                || !array(categories, MAX_POINTS) || !array(series, singleSeries ? 1 : 8)) return false;
        if (kind.equals("radar") && (categories.size() < 3 || categories.size() > 24)) return false;
        for (JsonNode category : categories) if (!label(category)) return false;
        for (JsonNode item : series) {
            if (!fields(item, "name", "type", "data") || !label(item.path("name"))
                    || !item.path("data").isArray() || item.get("data").size() != categories.size()) return false;
            if ((item.has("type") || kind.equals("mixed"))
                    && !Set.of("bar", "line").contains(item.path("type").asText())) return false;
            for (JsonNode number : item.get("data")) {
                if (!number.isNumber() || !Double.isFinite(number.doubleValue())
                        || (nonNegative && number.doubleValue() < 0)) return false;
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
        if (bot.isChartsEnabled()) {
            // Keep instructions concise: one type list line + at most one example tailored to what the user requested (Phase 9.4 P4).
            String tailoredExample = "";
            if (GAUGE_REQUEST.matcher(request).find()) {
                tailoredExample = "\nGauge example: ```chart\n{\"title\":\"KPI\",\"chartType\":\"gauge\",\"value\":78,\"target\":100,\"unit\":\"%\"}\n```";
            } else if (WATERFALL_REQUEST.matcher(request).find()) {
                tailoredExample = "\nWaterfall example (omit total; server calculates it): ```chart\n{\"title\":\"Budget\",\"chartType\":\"waterfall\",\"categories\":[\"Start\",\"Income\",\"Cost\"],\"series\":[{\"name\":\"Delta\",\"data\":[100,40,-25]}]}\n```";
            } else if (FUNNEL_REQUEST.matcher(request).find()) {
                tailoredExample = "\nFunnel example: ```chart\n{\"title\":\"Pipeline\",\"chartType\":\"funnel\",\"categories\":[\"Leads\",\"Qualified\",\"Won\"],\"series\":[{\"name\":\"Count\",\"data\":[120,45,12]}]}\n```";
            } else if (STACKED_REQUEST.matcher(request).find()) {
                tailoredExample = "\nStacked bar example: ```chart\n{\"title\":\"Sales\",\"chartType\":\"stacked_bar\",\"categories\":[\"Q1\",\"Q2\"],\"series\":[{\"name\":\"A\",\"data\":[10,20]},{\"name\":\"B\",\"data\":[15,25]}]}\n```";
            } else if (HBAR_REQUEST.matcher(request).find()) {
                tailoredExample = "\nHorizontal bar example: ```chart\n{\"title\":\"Units\",\"chartType\":\"horizontal_bar\",\"categories\":[\"Unit A\",\"Unit B\"],\"series\":[{\"name\":\"Count\",\"data\":[30,18]}]}\n```";
            } else if (PIE_REQUEST.matcher(request).find()) {
                tailoredExample = "\nPie example (categories is required): ```chart\n{\"title\":\"Share\",\"chartType\":\"pie\",\"categories\":[\"A\",\"B\"],\"series\":[{\"name\":\"Share\",\"data\":[60,40]}]}\n```";
            }
            formats.add("""
                ```chart
                {"title":"Sales","chartType":"bar","categories":["A","B"],"series":[{"name":"Sales","data":[1,2]}]}
                ```
                Same-line form: chart: {"title":"Sales","chartType":"bar","categories":["A","B"],"series":[{"name":"Sales","data":[1,2]}]}
                Types: bar, horizontal_bar, stacked_bar, line, pie (1 series), funnel (1 series), waterfall (1 series of deltas; app computes total), radar (3+ categories), mixed (series[].type bar|line), gauge (value, optional target/min/max/unit).""" + tailoredExample);
        }
        if (bot.isTablesEnabled()) formats.add("""
                ```table
                {"title":"Sales","columns":["Month","Sales"],"rows":[["A",1],["B",2]]}
                ```
                Same-line form: table: {"title":"Sales","columns":["Month","Sales"],"rows":[["A",1],["B",2]]}""");
        if (bot.isDiagramsEnabled()) formats.add("mermaid: any diagram the bundled renderer understands, including flowchart, sequenceDiagram, classDiagram, stateDiagram-v2, erDiagram, gantt, mindmap, timeline, journey, gitGraph, quadrantChart, xychart, block, sankey, architecture, C4 and pie. Always label the fence mermaid. Use spaces instead of HTML line breaks. No HTML, URLs, actions or directives.");
        if (formats.isEmpty()) return "";
        String labels = bot.isChartsEnabled() && bot.isTablesEnabled() ? "chart: or table:"
                : bot.isChartsEnabled() ? "chart:" : "table:";
        String sameLine = bot.isChartsEnabled() || bot.isTablesEnabled()
                ? "A single line beginning with " + labels + " followed by one JSON object is also accepted. "
                + "Use strict JSON. "
                : "";
        return "For requested visuals, prefer fenced Markdown: three backticks plus the exact format name "
                + "on its own line, then the payload, then three backticks on a separate line. "
                + sameLine
                + "Use the user's language for labels. Never invent missing data. "
                + "Examples of allowed formats:\n"
                + String.join("\n", formats);
    }

    private static final Pattern VISUAL_REQUEST = Pattern.compile(
            "نمودار|چارت|جدول|دیاگرام|فلوچارت|گراف|گانت|نقشه|ترسیم|بکش|رسم|تصویری|آبشاری|قیفی|عقربه|شاخص|انباشته|افقی|chart|plot|table|diagram|graph|mermaid|gantt|mindmap|waterfall|funnel|gauge|stacked|horizontal");
    private static final Pattern PIE_REQUEST = Pattern.compile(
            "دایره|پای|سهم|درصد|pie|donut|doughnut");
    private static final Pattern GAUGE_REQUEST = Pattern.compile("عقربه|گیج|شاخص تحقق|gauge|kpi");
    private static final Pattern WATERFALL_REQUEST = Pattern.compile("آبشاری|ابشاری|waterfall");
    private static final Pattern FUNNEL_REQUEST = Pattern.compile("قیفی|قیف|funnel");
    private static final Pattern STACKED_REQUEST = Pattern.compile("انباشته|پشته|stacked");
    private static final Pattern HBAR_REQUEST = Pattern.compile("افقی|horizontal");
}

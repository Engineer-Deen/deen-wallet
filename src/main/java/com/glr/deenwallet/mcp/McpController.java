package com.glr.deenwallet.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A public, read-only MCP server (Model Context Protocol, Streamable HTTP, no sessions) at /mcp.
 * AI tools such as Claude, Cursor or VS Code can add it to read the DeenWallet Partner API documentation while a developer builds.
 * It exposes only documentation: no account data, no keys and no way to move money.
 * The text comes from resources/mcp/deenwallet-api.md (the same words as the API documentation in the Agents app).
 */
@RestController
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    private static final List<String> VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");
    private static final String DOC_URI = "deenwallet://docs/api";
    private static final String INSTRUCTIONS = "DeenWallet Partner API documentation. Use list_sections to see the topics, search_docs to find "
            + "what you need and get_section to read one topic in full. Amounts are in SLE with up to two decimals. Never put a secret key in browser or app code.";

    private final ObjectMapper mapper = new ObjectMapper();
    private final String full;
    private final List<String[]> sections = new ArrayList<>();   // {title, body}

    public McpController() {
        String text;
        try (var in = new ClassPathResource("mcp/deenwallet-api.md").getInputStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (Exception e) {
            log.warn("MCP: documentation file could not be read: {}", e.toString());
            text = "# DeenWallet Partner API\n\nDocumentation is not available right now.\n";
        }
        this.full = text;
        String[] parts = text.split("\n## ");
        for (int i = 1; i < parts.length; i++) {
            int nl = parts[i].indexOf('\n');
            String title = (nl < 0 ? parts[i] : parts[i].substring(0, nl)).trim();
            String body = nl < 0 ? "" : parts[i].substring(nl + 1).trim();
            sections.add(new String[]{title, body});
        }
    }

    /** The streamable-HTTP spec lets a server refuse the optional event stream with 405. */
    @GetMapping("/mcp")
    public ResponseEntity<String> stream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "POST").body("Use POST for the DeenWallet MCP server.");
    }

    @PostMapping(value = "/mcp", consumes = MediaType.ALL_VALUE)
    public ResponseEntity<?> handle(@RequestBody String raw) {
        JsonNode root;
        try {
            root = mapper.readTree(raw);
        } catch (Exception e) {
            return json(error(null, -32700, "Parse error"));
        }
        if (root == null || root.isMissingNode()) return json(error(null, -32700, "Parse error"));
        if (root.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode n : root) {
                ObjectNode r = one(n);
                if (r != null) out.add(r);
            }
            return out.isEmpty() ? ResponseEntity.accepted().build() : json(out);
        }
        ObjectNode r = one(root);
        return r == null ? ResponseEntity.accepted().build() : json(r);
    }

    /** The reply is written out as text here: the web layer would otherwise describe the JSON object instead of writing it. */
    private ResponseEntity<String> json(JsonNode body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body.toString());
    }

    /** One JSON-RPC message. Returns null for notifications and replies (nothing to answer). */
    private ObjectNode one(JsonNode msg) {
        if (msg == null || !msg.isObject()) return error(null, -32600, "Invalid request");
        JsonNode id = msg.get("id");
        JsonNode method = msg.get("method");
        if (method == null || !method.isTextual()) return null;          // a reply or something we do not need to answer
        if (id == null || id.isNull()) return null;                      // notification (for example notifications/initialized)
        JsonNode params = msg.get("params");
        try {
            switch (method.asText()) {
                case "initialize": return ok(id, initialize(params));
                case "ping": return ok(id, mapper.createObjectNode());
                case "tools/list": return ok(id, toolList());
                case "tools/call": return ok(id, callTool(params));
                case "resources/list": return ok(id, resourceList());
                case "resources/read": return readResource(id, params);
                case "prompts/list": return ok(id, mapper.createObjectNode().set("prompts", mapper.createArrayNode()));
                default: return error(id, -32601, "Method not found");
            }
        } catch (IllegalArgumentException e) {
            return error(id, -32602, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("MCP: {} failed: {}", method.asText(), e.toString());
            return error(id, -32603, "Internal error");
        }
    }

    private ObjectNode initialize(JsonNode params) {
        String asked = params != null && params.hasNonNull("protocolVersion") ? params.get("protocolVersion").asText() : "";
        ObjectNode r = mapper.createObjectNode();
        r.put("protocolVersion", VERSIONS.contains(asked) ? asked : VERSIONS.get(0));
        ObjectNode caps = r.putObject("capabilities");
        caps.putObject("tools").put("listChanged", false);
        caps.putObject("resources").put("listChanged", false).put("subscribe", false);
        ObjectNode info = r.putObject("serverInfo");
        info.put("name", "deenwallet-docs");
        info.put("title", "DeenWallet Transfer API documentation");
        info.put("version", "1.0.0");
        r.put("instructions", INSTRUCTIONS);
        return r;
    }

    private ObjectNode toolList() {
        ObjectNode r = mapper.createObjectNode();
        ArrayNode tools = r.putArray("tools");
        tools.add(tool("list_sections", "List the topics of the DeenWallet Partner API documentation.", null, null));
        tools.add(tool("search_docs", "Search the DeenWallet Partner API documentation and return the best matching sections.", "query",
                "Words to look for, for example: webhook signature, create deposit, test mode"));
        tools.add(tool("get_section", "Read one section of the DeenWallet Partner API documentation in full.", "title",
                "The section title (see list_sections), for example: Webhooks"));
        tools.add(tool("get_full_docs", "Return the complete DeenWallet Partner API documentation as one text.", null, null));
        return r;
    }

    private ObjectNode tool(String name, String description, String arg, String argDesc) {
        ObjectNode t = mapper.createObjectNode();
        t.put("name", name);
        t.put("description", description);
        ObjectNode schema = t.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        if (arg != null) {
            props.putObject(arg).put("type", "string").put("description", argDesc);
            schema.putArray("required").add(arg);
        }
        t.putObject("annotations").put("readOnlyHint", true).put("destructiveHint", false).put("openWorldHint", false);
        return t;
    }

    private ObjectNode callTool(JsonNode params) {
        if (params == null || !params.hasNonNull("name")) throw new IllegalArgumentException("Missing tool name");
        String name = params.get("name").asText();
        JsonNode args = params.get("arguments");
        switch (name) {
            case "list_sections": {
                StringBuilder sb = new StringBuilder("DeenWallet Partner API documentation sections:\n");
                for (String[] s : sections) sb.append("- ").append(s[0]).append('\n');
                return text(sb.toString(), false);
            }
            case "get_full_docs":
                return text(full, false);
            case "get_section": {
                String title = arg(args, "title");
                for (String[] s : sections) {
                    if (s[0].equalsIgnoreCase(title.trim())) return text("## " + s[0] + "\n\n" + s[1], false);
                }
                String q = title.trim().toLowerCase(Locale.ROOT);
                for (String[] s : sections) {
                    if (s[0].toLowerCase(Locale.ROOT).contains(q) && !q.isEmpty()) return text("## " + s[0] + "\n\n" + s[1], false);
                }
                return text("No section called \"" + title + "\". Use list_sections to see the titles.", true);
            }
            case "search_docs": {
                String query = arg(args, "query");
                List<String> words = new ArrayList<>();
                for (String w : query.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+")) if (w.length() > 1) words.add(w);
                if (words.isEmpty()) return text("Give at least one word to search for.", true);
                List<Object[]> scored = new ArrayList<>();
                for (String[] s : sections) {
                    String title = s[0].toLowerCase(Locale.ROOT), body = s[1].toLowerCase(Locale.ROOT);
                    int score = 0;
                    for (String w : words) {
                        if (title.contains(w)) score += 5;
                        int at = 0;
                        while ((at = body.indexOf(w, at)) >= 0) { score++; at += w.length(); }
                    }
                    if (score > 0) scored.add(new Object[]{score, s});
                }
                scored.sort((a, b) -> Integer.compare((Integer) b[0], (Integer) a[0]));
                if (scored.isEmpty()) return text("Nothing found for \"" + query + "\". Use list_sections to see the topics.", false);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(3, scored.size()); i++) {
                    String[] s = (String[]) scored.get(i)[1];
                    sb.append("## ").append(s[0]).append("\n\n").append(s[1]).append("\n\n");
                }
                return text(sb.toString().trim(), false);
            }
            default:
                throw new IllegalArgumentException("Unknown tool: " + name);
        }
    }

    private static String arg(JsonNode args, String key) {
        if (args == null || !args.hasNonNull(key) || !args.get(key).isTextual()) throw new IllegalArgumentException("Missing argument: " + key);
        String v = args.get(key).asText();
        return v.length() > 300 ? v.substring(0, 300) : v;
    }

    private ObjectNode text(String body, boolean isError) {
        ObjectNode r = mapper.createObjectNode();
        r.putArray("content").addObject().put("type", "text").put("text", body);
        r.put("isError", isError);
        return r;
    }

    private ObjectNode resourceList() {
        ObjectNode r = mapper.createObjectNode();
        r.putArray("resources").addObject()
                .put("uri", DOC_URI).put("name", "deenwallet-api")
                .put("title", "DeenWallet Partner API documentation")
                .put("description", "Everything about collecting payments with the DeenWallet API.")
                .put("mimeType", "text/markdown");
        return r;
    }

    private ObjectNode readResource(JsonNode id, JsonNode params) {
        if (params == null || !DOC_URI.equals(params.path("uri").asText())) return error(id, -32002, "Resource not found");
        ObjectNode r = mapper.createObjectNode();
        r.putArray("contents").addObject().put("uri", DOC_URI).put("mimeType", "text/markdown").put("text", full);
        return ok(id, r);
    }

    private ObjectNode ok(JsonNode id, JsonNode result) {
        ObjectNode r = mapper.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("result", result);
        return r;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode r = mapper.createObjectNode();
        r.put("jsonrpc", "2.0");
        if (id == null) r.putNull("id"); else r.set("id", id);
        r.putObject("error").put("code", code).put("message", message);
        return r;
    }
}

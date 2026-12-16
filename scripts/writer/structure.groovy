import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer structure (read): text content, paragraph count/outline/paragraph,
 *  range. Ported from mcp-libre. get_paragraph is track-changes-aware (adds
 *  visible_content when recording). */
class WriterStructure {

    @McpTool(name = "get_text_content", description = "Full document text (raw, includes tracked-deletion text).")
    def get_text_content(args) {
        def req = U.requireDoc(); if (req.error) return req
        try { return U.ok([content: req.doc.getText().getString()]) } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_paragraph_count", description = "Number of paragraphs.")
    def get_paragraph_count(args) {
        def req = U.requireDoc(); if (req.error) return req
        return U.ok([paragraph_count: U.paragraphs(req.doc).size()])
    }

    @McpTool(name = "get_document_outline", description = "Heading outline: [{paragraph,level,text}], heading_count, paragraph_count.")
    def get_document_outline(args) {
        def req = U.requireDoc(); if (req.error) return req
        def paras = U.paragraphs(req.doc)
        def outline = []
        paras.eachWithIndex { p, i ->
            def style = ""
            try { style = p.paraStyleName ?: "" } catch (ignored) {}
            if (style.toLowerCase().startsWith("heading")) {
                def level = 1
                def m = (style =~ /(\d+)/)
                if (m.find()) level = m.group(1) as int
                def t = p.string
                outline << [paragraph: i + 1, level: level, text: t.length() > 200 ? t.substring(0, 200) : t]
            }
        }
        return U.ok([outline: outline, heading_count: outline.size(), paragraph_count: paras.size()])
    }

    @McpTool(name = "get_paragraph", description = "One paragraph (1-indexed). Includes visible_content (track-changes filtered) when track changes are recording.", write = false)
    @McpToolArgument(name = "paragraph", type = "number", description = "1-indexed paragraph number", required = true)
    def get_paragraph(args) {
        def req = U.requireDoc(); if (req.error) return req
        def n = (args.paragraph as int)
        def paras = U.paragraphs(req.doc)
        if (n < 1 || n > paras.size()) return U.err("Paragraph $n out of range (1..${paras.size()})")
        def p = paras[n - 1]
        def out = [number: n, content: p.string]
        try {
            if (U.trackChangesStatus(req.doc).recording) out.visible_content = U.filterTrackedDeletions(p, req.doc)
        } catch (ignored) {}
        try { out.style = p.paraStyleName } catch (ignored) {}
        return U.ok(out)
    }

    @McpTool(name = "get_paragraphs_range", description = "Paragraphs in a 1-indexed range [{number,content}] (raw, not track-changes filtered).")
    @McpToolArgument(name = "start", type = "number", description = "1-indexed start", required = true)
    @McpToolArgument(name = "end", type = "number", description = "1-indexed end (inclusive by default)", required = true)
    def get_paragraphs_range(args) {
        def req = U.requireDoc(); if (req.error) return req
        def s = args.start as int, e = args.end as int
        boolean inclusive = args.inclusive == null ? true : (args.inclusive as boolean)
        if (!inclusive) e -= 1
        def paras = U.paragraphs(req.doc)
        def out = []
        for (int i = s; i <= e; i++) {
            if (i >= 1 && i <= paras.size()) out << [number: i, content: paras[i - 1].string]
        }
        return U.ok([paragraphs: out, count: out.size()])
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

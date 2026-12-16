import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer selection operations. Ported from mcp-libre. */
class WriterSelection {

    @McpTool(name = "select_paragraph", description = "Select a whole paragraph (1-indexed); returns the selected text.", write = true)
    @McpToolArgument(name = "paragraph", type = "number", description = "1-indexed paragraph", required = true)
    def select_paragraph(args) {
        def req = U.requireDoc(); if (req.error) return req
        def n = args.paragraph as int
        def paras = U.paragraphs(req.doc)
        if (n < 1 || n > paras.size()) return U.err("Paragraph $n out of range (1..${paras.size()})")
        try {
            def vc = U.viewCursor(req.doc)
            def p = paras[n - 1]
            vc.gotoRange(p.getStart(), false)
            vc.gotoRange(p.getEnd(), true)
            return U.ok([selected_text: p.string, paragraph: n])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "select_text_range", description = "Select chars [start,end) by 0-indexed offset; mirrors onto the view cursor.", write = true)
    @McpToolArgument(name = "start", type = "number", description = "0-indexed start", required = true)
    @McpToolArgument(name = "end", type = "number", description = "0-indexed end (exclusive)", required = true)
    def select_text_range(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        def s = args.start as int, e = args.end as int
        try {
            def tc = U.textCursor(doc)
            tc.gotoStart(false)
            def m1 = tc.goRight(s, false)
            def m2 = tc.goRight(e - s, true)
            U.viewCursor(doc).gotoRange(tc, false)
            return U.ok([selected_text: tc.getString(), start: s, end: e, length: tc.getString().length()])
        } catch (ex) { return U.err(msg(ex)) }
    }

    @McpTool(name = "delete_selection", description = "Delete the current selection; returns deleted text.", write = true)
    def delete_selection(args) {
        def req = U.requireDoc(); if (req.error) return req
        def sel = U.selection(req.doc)
        if (sel == null) return U.err("No text selected")
        try {
            def deleted = sel.getString()
            sel.setString("")
            return U.ok([deleted_text: deleted])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "replace_selection", description = "Replace the current selection with new text.", write = true)
    @McpToolArgument(name = "text", type = "string", description = "replacement text", required = true)
    def replace_selection(args) {
        def req = U.requireDoc(); if (req.error) return req
        def sel = U.selection(req.doc)
        if (sel == null) return U.err("No text selected")
        try {
            def oldText = sel.getString()
            sel.setString(args.text as String)
            return U.ok([old_text: oldText, new_text: args.text, old_length: oldText.length(), new_length: (args.text as String).length()])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

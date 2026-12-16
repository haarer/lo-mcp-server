import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer cursor navigation. Ported from mcp-libre. */
class WriterCursor {

    @McpTool(name = "goto_paragraph", description = "Move the view cursor to the start of a paragraph (1-indexed).", write = true)
    @McpToolArgument(name = "paragraph", type = "number", description = "1-indexed paragraph", required = true)
    def goto_paragraph(args) {
        def req = U.requireDoc(); if (req.error) return req
        def n = args.paragraph as int
        def paras = U.paragraphs(req.doc)
        if (n < 1 || n > paras.size()) return U.err("Paragraph $n out of range (1..${paras.size()})")
        try {
            U.viewCursor(req.doc).gotoRange(paras[n - 1].getStart(), false)
            return U.ok([paragraph: n, position: U.charOffset(req.doc, paras[n - 1].getStart())])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "goto_position", description = "Move the view cursor to a 0-indexed char position; returns the actual position reached.", write = true)
    @McpToolArgument(name = "position", type = "number", description = "0-indexed char offset", required = true)
    def goto_position(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        def pos = args.position as int
        try {
            def tc = U.textCursor(doc)
            tc.gotoStart(false)
            def moved = tc.goRight(pos, false)   // number of chars actually moved
            U.viewCursor(doc).gotoRange(tc, false)
            def actual = U.charOffset(doc, U.viewCursor(doc))
            return U.ok([position: actual, requested_position: pos, moved: moved])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_cursor_position", description = "Current view-cursor char position and 1-indexed paragraph.")
    def get_cursor_position(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            def vc = U.viewCursor(doc)
            def pos = U.charOffset(doc, vc)
            def paras = U.paragraphs(doc)
            return U.ok([position: pos, paragraph: (pos >= 0) ? U.paragraphAtOffset(paras, pos) : -1])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_context_around_cursor", description = "Text before and after the cursor (default 100 chars each side).")
    @McpToolArgument(name = "chars", type = "number", description = "chars each side (default 100)")
    def get_context_around_cursor(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        int chars = (args.chars ?: 100) as int
        try {
            def vc = U.viewCursor(doc)
            def text = doc.getText()
            def backRng = text.createTextCursorByRange(vc.getStart())
            def backMoved = backRng.goLeft(chars, true)
            def before = backRng.getString()
            def fwdRng = text.createTextCursorByRange(vc.getEnd())
            def fwdMoved = fwdRng.goRight(chars, true)
            def after = fwdRng.getString()
            return U.ok([before: before, after: after, position: U.charOffset(doc, vc), chars_requested: chars])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

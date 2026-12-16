import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer text insertion + character formatting. Ported from mcp-libre. */
class WriterText {

    @McpTool(name = "insert_text", description = "Insert text. position omitted -> at end of document; else insert at 0-indexed char position.", write = true)
    @McpToolArgument(name = "text", type = "string", description = "text to insert", required = true)
    @McpToolArgument(name = "position", type = "number", description = "0-indexed char position; omit for end of document")
    def insert_text(args) {
        def req = U.requireDoc(); if (req.error) return req
        if (args.text == null) return U.err("text is required")
        def doc = req.doc
        def text = doc.getText()
        try {
            def cursor
            if (args.position == null) {
                cursor = text.createTextCursorByRange(text.getEnd())   // mcp-libre: gotoEnd
            } else {
                cursor = text.createTextCursorByRange(text.getStart())
                cursor.gotoStart(false)
                cursor.goRight(args.position as int, false)
            }
            text.insertString(cursor, args.text as String, false)
            return U.ok([inserted: args.text, at: args.position == null ? "end" : (args.position as int)])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "format_text", description = "Character-format the current selection: bold,italic,underline (bool), font_size (number), font_name (string).")
    @McpToolArgument(name = "bold", type = "boolean", description = "bold on/off")
    @McpToolArgument(name = "italic", type = "boolean", description = "italic on/off")
    @McpToolArgument(name = "underline", type = "boolean", description = "underline on/off")
    @McpToolArgument(name = "font_size", type = "number", description = "font size in points")
    @McpToolArgument(name = "font_name", type = "string", description = "font family name")
    def format_text(args) {
        def req = U.requireDoc(); if (req.error) return req
        def sel = U.selection(req.doc)
        if (sel == null) return U.err("No text selected")
        try {
            U.applyCharProps(sel, args)
            return U.ok([formatted: true, applied: args.findAll { k, v -> v != null }.keySet() as List])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

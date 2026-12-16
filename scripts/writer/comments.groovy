import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer comments/annotations. Ported from mcp-libre get_comments/add_comment
 *  (com.sun.star.text.TextField.Annotation). */
class WriterComments {

    @McpTool(name = "get_comments", description = "List comments/annotations: [{author,text,anchor_text,date?}].")
    def get_comments(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        def out = []
        try {
            def fields = doc.getTextFields()
            fields.refresh()
            def en = fields.createEnumeration()
            while (en.hasMoreElements()) {
                def f = en.nextElement()
                try {
                    if (f.supportsService("com.sun.star.text.TextField.Annotation")) {
                        def e = [:]
                        // Annotation exposes Content/Author/Date/Anchor via XPropertySet;
                        // 'string' is empty for annotations — read 'content'.
                        try { e.author = f.author } catch (ignored) {}
                        try { e.content = f.content } catch (ignored) {}
                        try { e.date = f.dateTime } catch (ignored) {}
                        try { e.anchor_text = (f.anchor.string.length() > 100 ? f.anchor.string.substring(0, 100) : f.anchor.string) } catch (ignored) {}
                        out << e
                    }
                } catch (ignored) {}
            }
        } catch (e) { return U.err(msg(e)) }
        return U.ok([comments: out, count: out.size()])
    }

    @McpTool(name = "add_comment", description = "Add a comment anchored to the current selection (falls back to cursor).", write = true)
    @McpToolArgument(name = "text", type = "string", required = true, description = "comment text")
    @McpToolArgument(name = "author", type = "string", description = "author name (default Claude)")
    def add_comment(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            def sel = U.selection(doc)
            def range = (sel != null) ? sel : U.viewCursor(doc)
            def ann = doc.createInstance("com.sun.star.text.TextField.Annotation")
            try { ann.setPropertyValue("Content", args.text as String) } catch (ignored) {}
            try { ann.setPropertyValue("Author", (args.author ?: "Claude") as String) } catch (ignored) {}
            def cursor = doc.getText().createTextCursorByRange(range)
            doc.getText().insertTextContent(cursor, ann, false)
            return U.ok([added: true, author: (args.author ?: "Claude")])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer paragraph-style read/write. Ported from mcp-libre (paragraph-styles
 *  family). Styles live in the ParagraphStyles style family. */
class WriterStyles {

    private static stylesFamily(doc) { doc.getStyleFamilies().getByName("ParagraphStyles") }

    @McpTool(name = "list_paragraph_styles", description = "List paragraph style names.")
    def list_paragraph_styles(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            def names = stylesFamily(req.doc).getElementNames().toList().sort()
            return U.ok([styles: names, count: names.size()])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_style_properties", description = "Read a paragraph style's properties.")
    @McpToolArgument(name = "style_name", type = "string", required = true, description = "paragraph style name")
    def get_style_properties(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            def s = stylesFamily(req.doc).getByName(args.style_name as String)
            def w = 100.0; try { w = s.charWeight } catch (ignored) {}
            def out = [style: args.style_name, font_name: s.charFontName, font_size: s.charHeight,
                       bold: (w as double) > 120.0, italic: ((s.charPosture as int) == 2),
                       underline: ((s.charUnderline as int) != 0),
                       alignment: U.REVERSE_ALIGN[s.paraAdjust as int]]
            try { out.parent = s.parentStyleName } catch (ignored) {}
            return U.ok(out)
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "format_paragraph", description = "Apply a paragraph style to paragraph N (1-indexed), or to the current selection if no paragraph given.", write = true)
    @McpToolArgument(name = "style_name", type = "string", required = true, description = "existing paragraph style name")
    @McpToolArgument(name = "paragraph", type = "number", description = "1-indexed paragraph; omit for current selection")
    def format_paragraph(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            if (!stylesFamily(doc).hasByName(args.style_name as String))
                return U.err("Unknown style: ${args.style_name}")
            def sel
            if (args.paragraph != null) {
                def n = args.paragraph as int
                def paras = U.paragraphs(doc)
                if (n < 1 || n > paras.size()) return U.err("Paragraph $n out of range (1..${paras.size()})")
                def vc = U.viewCursor(doc); def p = paras[n - 1]
                vc.gotoRange(p.getStart(), false); vc.gotoRange(p.getEnd(), true)
                sel = U.selection(doc)
            } else {
                sel = U.selection(doc)
                if (sel == null) return U.err("No text selected and no paragraph given")
            }
            sel.paraStyleName = args.style_name as String
            return U.ok([applied: args.style_name])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "create_paragraph_style", description = "Create a new paragraph style.", write = true)
    @McpToolArgument(name = "style_name", type = "string", required = true, description = "new style name")
    @McpToolArgument(name = "parent_style", type = "string", description = "parent style (default Standard)")
    @McpToolArgument(name = "font_name", type = "string", description = "")
    @McpToolArgument(name = "font_size", type = "number", description = "")
    @McpToolArgument(name = "bold", type = "boolean", description = "")
    @McpToolArgument(name = "italic", type = "boolean", description = "")
    @McpToolArgument(name = "underline", type = "boolean", description = "")
    @McpToolArgument(name = "alignment", type = "string", description = "left|right|center|justify")
    def create_paragraph_style(args) {
        def req = U.requireDoc(); if (req.error) return req
        def fam = stylesFamily(req.doc)
        if (fam.hasByName(args.style_name as String)) return U.err("Style already exists: ${args.style_name}")
        try {
            def s = req.doc.createInstance("com.sun.star.style.ParagraphStyle")
            applyStyleProps(s, args)
            fam.insertByName(args.style_name as String, s)
            return U.ok([created: args.style_name])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "edit_paragraph_style", description = "Change properties of an existing paragraph style.", write = true)
    @McpToolArgument(name = "style_name", type = "string", required = true, description = "")
    @McpToolArgument(name = "font_name", type = "string", description = "")
    @McpToolArgument(name = "font_size", type = "number", description = "")
    @McpToolArgument(name = "bold", type = "boolean", description = "")
    @McpToolArgument(name = "italic", type = "boolean", description = "")
    @McpToolArgument(name = "underline", type = "boolean", description = "")
    @McpToolArgument(name = "alignment", type = "string", description = "left|right|center|justify")
    def edit_paragraph_style(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            def s = stylesFamily(req.doc).getByName(args.style_name as String)
            applyStyleProps(s, args)
            return U.ok([edited: args.style_name])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "delete_paragraph_style", description = "Delete a paragraph style.", write = true)
    @McpToolArgument(name = "style_name", type = "string", required = true, description = "")
    def delete_paragraph_style(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            def fam = stylesFamily(req.doc)
            if (!fam.hasByName(args.style_name as String)) return U.err("Unknown style: ${args.style_name}")
            fam.removeByName(args.style_name as String)
            return U.ok([deleted: args.style_name])
        } catch (e) { return U.err(msg(e)) }
    }

    private static applyStyleProps(s, args) {
        try { if (args.parent_style) s.parentStyleName = args.parent_style as String } catch (ignored) {}
        U.applyCharProps(s, args)
        if (args.alignment != null && U.ALIGN[args.alignment] != null) s.paraAdjust = U.ALIGN[args.alignment]
    }
    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

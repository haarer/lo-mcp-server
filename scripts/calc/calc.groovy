import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Calc / spreadsheet tools. Ported from mcp-libre. Active sheet if sheet_name
 *  omitted and the address has no "Sheet." prefix. */
class CalcTools {

    private static sheets(doc) { doc.getSheets() }
    private static activeSheetName(doc) { doc.getCurrentController().getActiveSheet().getName() }

    /** Resolve (sheet, address). If sheet_name blank and address contains ".",
     *  split once (mcp-libre duality). */
    private static resolve(doc, String address, sheetName) {
        String addr = address as String
        if ((sheetName == null || (sheetName as String).isEmpty()) && addr.contains(".")) {
            def parts = addr.split("\\.", 2)
            sheetName = parts[0]; addr = parts[1]
        }
        def sheet = (sheetName == null || (sheetName as String).isEmpty())
            ? doc.getCurrentController().getActiveSheet()
            : sheets(doc).getByName(sheetName as String)
        return [sheet, addr]
    }

    private static requireCalc(req) { U.docType(req.doc) == "calc" ? null : U.err("Not a Calc document") }

    @McpTool(name = "get_cell_value", description = "Read a cell (value|formula|string). address like A1 or Sheet1.B5.")
    @McpToolArgument(name = "address", type = "string", required = true, description = "A1 or Sheet1.B5")
    @McpToolArgument(name = "sheet_name", type = "string", description = "optional sheet (else from address/active)")
    def get_cell_value(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def r = resolve(req.doc, args.address, args.sheet_name); def sheet = r[0], addr = r[1]
            def cell = sheet.getCellRangeByName(addr).getCellByPosition(0, 0)
            // getType() returns a CellContentType value object (com.sun.star.uno.
            // Enum subclass — pyuno gave the string here); compare against the
            // static constants rather than casting to int.
            def t = cell.getType()
            def ct = com.sun.star.table.CellContentType
            def tn = (t == ct.VALUE) ? 'value' : (t == ct.FORMULA) ? 'formula' : (t == ct.EMPTY) ? 'empty' : 'text'
            def value = (t == ct.VALUE) ? cell.getValue() : (t == ct.FORMULA) ? cell.getFormula() : cell.getString()
            return U.ok([cell: addr, sheet: sheet.getName(), value: value, type: tn])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "set_cell_value", description = "Write a cell. Numeric -> value; string -> formula (so \"=...\" works).", write = true)
    @McpToolArgument(name = "address", type = "string", required = true, description = "A1 or Sheet1.B5")
    @McpToolArgument(name = "value", type = "string", required = true, description = "number or string (\"=...\" for formula)")
    @McpToolArgument(name = "sheet_name", type = "string", description = "optional sheet")
    def set_cell_value(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def r = resolve(req.doc, args.address, args.sheet_name); def sheet = r[0], addr = r[1]
            def cell = sheet.getCellRangeByName(addr).getCellByPosition(0, 0)
            def v = args.value
            def num = null
            try { num = (v as String).toDouble() } catch (ignored) {}
            if (num != null) cell.setValue(num) else cell.setFormula(v as String)
            return U.ok([cell: addr, sheet: sheet.getName(), set: v])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_cell_range", description = "Read a range as a matrix. address like A1:B10.")
    @McpToolArgument(name = "address", type = "string", required = true, description = "A1:B10")
    @McpToolArgument(name = "sheet_name", type = "string", description = "")
    def get_cell_range(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def r = resolve(req.doc, args.address, args.sheet_name); def sheet = r[0], addr = r[1]
            def data = sheet.getCellRangeByName(addr).getDataArray()
            def rows = data.collect { it as List }
            return U.ok([range: addr, sheet: sheet.getName(),
                         rows: rows.size(), cols: rows ? rows[0].size() : 0, data: rows])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "set_cell_range", description = "Write a rectangular block. data is an array of arrays (number|string); all rows must have equal width.", write = true)
    @McpToolArgument(name = "address", type = "string", required = true, description = "top-left, e.g. A1 (range sized by data)")
    @McpToolArgument(name = "data", type = "array", required = true, description = "array of arrays (number|string)")
    @McpToolArgument(name = "sheet_name", type = "string", description = "")
    def set_cell_range(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def sheet = resolve(req.doc, args.address, args.sheet_name)[0]
            def data = args.data as List
            if (data.any { !(it instanceof List) })
                return U.err("data must be an array of arrays (one array per row)")
            int rows = data.size(); int cols = data ? (data[0] as List).size() : 0
            def widths = data.collect { (it as List).size() }.unique()
            if (widths.size() > 1)
                return U.err("data must be rectangular: rows have differing widths ${widths}")
            def converted = data.collect { row ->
                (row as List).collect { c -> (c instanceof Number) ? (c as double) : (c as String) } as Object[]
            } as Object[][]
            // Size the range from the top-left cell to rows x cols.
            // getRangeAddress() returns a CellRangeAddress (fields Sheet,
            // StartRow, StartColumn, EndRow, EndColumn — not Start/Row/Column).
            def ra = sheet.getCellRangeByName(args.address as String).getRangeAddress()
            def range = sheet.getCellRangeByPosition(ra.StartColumn, ra.StartRow,
                    ra.StartColumn + cols - 1, ra.StartRow + rows - 1)
            range.setDataArray(converted)
            return U.ok([range: args.address, sheet: sheet.getName(), rows: rows, cols: cols])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "format_cell_range", description = "Format a range: formatting{bold,italic,underline,font_size,font_name,background_color,border}. background_color is an RGB int or 6-digit hex string (\"FF8800\"/\"#FF8800\").", write = true)
    @McpToolArgument(name = "address", type = "string", required = true, description = "A1:B10")
    @McpToolArgument(name = "formatting", type = "object", required = true, description = "formatting map")
    @McpToolArgument(name = "sheet_name", type = "string", description = "")
    def format_cell_range(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        def fmt = args.formatting as Map
        try {
            def r = resolve(req.doc, args.address, args.sheet_name); def sheet = r[0], addr = r[1]
            def range = sheet.getCellRangeByName(addr)
            U.applyCharProps(range, fmt)
            if (fmt.background_color != null) range.cellBackColor = U.toColor(fmt.background_color)
            if (fmt.border != null) {
                boolean on = fmt.border as boolean
                for (key in ["TopBorder", "BottomBorder", "LeftBorder", "RightBorder"]) {
                    def b = com.sun.star.table.BorderLine2.create()
                    if (on) { b.LineStyle = 1; b.LineWidth = 26; b.Color = 0 }   // SOLID 0.26pt (mcp-libre drew nothing; intentional fix)
                    range.setPropertyValue(key, b)
                }
            }
            return U.ok([formatted: addr, sheet: sheet.getName(), applied: fmt.keySet() as List])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "merge_cells", description = "Merge (or unmerge) a range; optionally center.", write = true)
    @McpToolArgument(name = "address", type = "string", required = true, description = "A1:B2")
    @McpToolArgument(name = "unmerge", type = "boolean", description = "true to unmerge (default merge)")
    @McpToolArgument(name = "center", type = "boolean", description = "horizontally center content")
    @McpToolArgument(name = "sheet_name", type = "string", description = "")
    def merge_cells(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def r = resolve(req.doc, args.address, args.sheet_name); def sheet = r[0], addr = r[1]
            def range = sheet.getCellRangeByName(addr)
            boolean unmerge = (args.unmerge ?: false) as boolean
            range.merge(!unmerge)
            if ((args.center ?: false) as boolean) range.horiJustify = 2   // CellHoriJustify.CENTER
            return U.ok([range: addr, sheet: sheet.getName(), merged: !unmerge])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "list_sheets", description = "List sheets {sheets,active,count}.")
    def list_sheets(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def s = sheets(req.doc)
            def names = (0..<s.count).collect { s.getByIndex(it).getName() }
            return U.ok([sheets: names, active: activeSheetName(req.doc), count: names.size()])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "rename_sheet", description = "Rename a sheet.", write = true)
    @McpToolArgument(name = "sheet_name", type = "string", required = true, description = "current name")
    @McpToolArgument(name = "new_name", type = "string", required = true, description = "new name")
    def rename_sheet(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def s = sheets(req.doc)
            if (!s.hasByName(args.sheet_name as String)) return U.err("No such sheet: ${args.sheet_name}")
            if (args.sheet_name != args.new_name && s.hasByName(args.new_name as String)) return U.err("Name exists: ${args.new_name}")
            s.getByName(args.sheet_name as String).setName(args.new_name as String)
            return U.ok([renamed: [args.sheet_name, args.new_name]])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "duplicate_sheet", description = "Copy a sheet to a new name (position 0-based, default end).", write = true)
    @McpToolArgument(name = "sheet_name", type = "string", required = true, description = "source sheet")
    @McpToolArgument(name = "new_name", type = "string", required = true, description = "target name")
    @McpToolArgument(name = "position", type = "number", description = "0-based insert position (default end)")
    def duplicate_sheet(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def s = sheets(req.doc)
            if (!s.hasByName(args.sheet_name as String)) return U.err("No such sheet: ${args.sheet_name}")
            if (s.hasByName(args.new_name as String)) return U.err("Target exists: ${args.new_name}")
            int pos = (args.position != null) ? (args.position as int) : s.count
            if (pos < 0) pos = 0; if (pos > s.count) pos = s.count
            s.copyByName(args.sheet_name as String, args.new_name as String, pos)
            return U.ok([copied: [args.sheet_name, args.new_name], position: pos])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "delete_sheet", description = "Delete a sheet (refuses if it's the last).", write = true)
    @McpToolArgument(name = "sheet_name", type = "string", required = true, description = "sheet to delete")
    def delete_sheet(args) {
        def req = U.requireDoc(); if (req.error) return req
        def bad = requireCalc(req); if (bad) return bad
        try {
            def s = sheets(req.doc)
            if (s.count <= 1) return U.err("Cannot delete the last sheet")
            if (!s.hasByName(args.sheet_name as String)) return U.err("No such sheet: ${args.sheet_name}")
            s.removeByName(args.sheet_name as String)
            return U.ok([deleted: args.sheet_name])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

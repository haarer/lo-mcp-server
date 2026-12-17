package com.lo.scripts.lib

import com.haarer.lomcp.Host

/**
 * Shared UNO helpers for the lo-mcp-server Groovy tool scripts — the successor
 * to mcp-libre's uno_bridge.py (the 2.8k-line engine). Dynamic (untyped) Groovy,
 * like pyuno: no com.sun.star imports, so this file parses offline and every
 * UNO call is resolved at runtime on the office thread.
 *
 * Every method runs on the office thread: the GroovyScriptScanner wraps each
 * tool body in OfficeDispatcher.submit(...), so UNO is touched there and only
 * there (R1). Call Host.service("...") to instantiate UNO services.
 *
 * UNO API drift is guarded here (R9): helpers swallow version-specific methods
 * and expose stable maps back to the family tools.
 */
class UnoLib {

    // Every UNO object handed to a script is wrapped in UnoDynamic.Dyn so the
    // pyuno-style property/method calls in tool bodies resolve across interface
    // boundaries (closes R3). Dyn re-wraps each returned hop, so one wrap at the
    // entry point keeps the whole chain dynamic. Non-proxies pass through untouched.
    private static dyn(Object v) { UnoDyn.wrap(v) }

    // ---- document resolution (mirrors mcp-libre get_active_document / Desktop) ----

    static getDesktop() {
        dyn(Host.service("com.sun.star.frame.Desktop"))
    }

    /** Active document, or null if none open (mcp-libre: desktop.getCurrentComponent()). */
    static getDoc() {
        return dyn(getDesktop().currentComponent)
    }

    /** All open component models via frames (list_open_documents). */
    static listDocs() {
        def out = []
        try {
            def frames = getDesktop().frames
            for (int i = 0; i < frames.count; i++) {
                def f = frames.getByIndex(i)
                try { def m = f.controller.model; if (m != null) out << dyn(m) } catch (ignored) {}
            }
        } catch (ignored) {}
        return out
    }

    static String docType(doc) {
        if (doc == null) return null
        if (doc.supportsService("com.sun.star.text.TextDocument")) return "writer"
        if (doc.supportsService("com.sun.star.sheet.SpreadsheetDocument")) return "calc"
        if (doc.supportsService("com.sun.star.presentation.PresentationDocument")) return "impress"
        if (doc.supportsService("com.sun.star.drawing.DrawingDocument")) return "draw"
        try { if (doc.hasText) return "writer" } catch (ignored) {}
        return "unknown"
    }

    /** Returns [error: "..."] shaped result when there is no doc, else null. */
    static def requireDoc() {
        def doc = getDoc()
        (doc == null) ? [success: false, error: "No active document. Open or create one first."] : [doc: doc]
    }

    // ---- track-changes-aware visible text (mcp-libre _is_in_tracked_deletion /
    //      _filter_tracked_deletions). visible = full string minus portions inside
    //      "Delete" redlines. Inserted-then-deleted text vanishes too. ----

    /**
     * Redline type name, lower-case ("insert"/"delete"). The redline proxy
     * answers XPropertySet and "RedlineType" comes back as a String ("Delete");
     * the numeric-constant form the pyuno port assumed does not exist at
     * runtime (com.sun.star.text.RedlineType is absent — measured), so this is
     * the only shape and is passed through as a lower-cased string.
     */
    static String redlineTypeName(Object typeVal) {
        return typeVal == null ? null : typeVal.toString().toLowerCase()
    }

    /**
     * Raw-text [start,end) character intervals covered by "Delete" tracked
     * changes, computed by walking every paragraph's portions once (the same
     * Redline-marker signal filterTrackedDeletions uses) and accumulating raw
     * portion lengths. Offsets are raw (count deleted chars + paragraph breaks),
     * matching charOffset()/getString() so search matches can be tested against
     * them. The redline objects themselves are not usable range operands over
     * the Java bridge (compareRegion* throws), hence this offset approach.
     */
    static List deletionSpans(doc) {
        def spans = []
        try {
            def en = doc.text.createEnumeration()
            int off = 0
            boolean drop = false; int dropStart = 0
            while (en.hasMoreElements()) {
                def block = en.nextElement()
                boolean isPara = false
                try { isPara = block.supportsService("com.sun.star.text.Paragraph") } catch (ignored) {}
                if (!isPara) { off += 1; continue }    // count paragraph break
                def pe = block.createEnumeration()
                while (pe.hasMoreElements()) {
                    def po = pe.nextElement()
                    def tt = safeGet { po.textPortionType }
                    if (tt != null && tt.toString() == "Redline") {
                        def rt = safeGet { po.redlineType }
                        if (rt != null && rt.toString().equalsIgnoreCase("delete")) {
                            if (!drop) { drop = true; dropStart = off }
                            else       { drop = false; spans << [dropStart, off] }
                        }
                        continue
                    }
                    def s = safeGet { po.string }
                    off += (s == null ? 0 : s.toString().length())
                }
                off += 1    // paragraph break
            }
            if (drop) spans << [dropStart, off]
        } catch (ignored) {}
        return spans
    }

    /** Whether a text range (search hit / cursor) falls inside a tracked delete. */
    static boolean isInTrackedDeletion(range, doc) {
        try {
            def spans = deletionSpans(doc)
            if (spans.isEmpty()) return false
            int start = charOffset(doc, range)
            if (start < 0) return false
            return spans.any { start >= (it[0] as int) && start < (it[1] as int) }
        } catch (ignored) { return false }
    }
    /**
     * Visible paragraph text = raw text minus tracked deletions (insertions are
     * kept), i.e. what the user sees as the final accepted text.
     *
     * Bridge-safe signal (measured): Writer emits an empty portion with
     * textPortionType == "Redline" at each side of every tracked change, and
     * that marker portion exposes a "RedlineType" property = "Delete" | "Insert"
     * (via XPropertySet — the redline objects from doc.redlines themselves are
     * NOT usable as XTextRange for compareRegion* over the Java bridge; they
     * throw a native RuntimeException). So we walk the paragraph's portions,
     * toggling a drop flag across each Delete-redline pair and skipping the
     * bracketed text. Insertions leave the flag clear, so inserted text stays.
     */
    static String filterTrackedDeletions(para, doc) {
        try {
            def sb = new StringBuilder()
            def en = para.createEnumeration()
            boolean drop = false
            boolean sawRedline = false
            while (en.hasMoreElements()) {
                def portion = en.nextElement()
                def tt = safeGet { portion.textPortionType }
                if (tt != null && tt.toString() == "Redline") {
                    sawRedline = true
                    def rt = safeGet { portion.redlineType }   // "Delete" | "Insert"
                    if (rt != null && rt.toString().equalsIgnoreCase("delete")) {
                        drop = !drop        // opening Delete starts, closing ends
                    } else {
                        drop = false        // insertion (or unknown): keep text
                    }
                    continue                 // marker itself is empty
                }
                if (!drop) sb.append(safeGet { portion.string } ?: "")
            }
            if (!sawRedline) { return (para.string ?: "") }   // nothing to filter
            return sb.toString()
        } catch (ignored) {
            try { return para.string } catch (ignored2) { return "" }
        }
    }

    private static Object safeGet(Closure c) {
        try { def v = c(); return v } catch (ignored) { return null }
    }

    /**
     * The list of tracked changes [{type, text}], derived from the bridge-safe
     * TextPortion "Redline" marker signal (same one filterTrackedDeletions
     * uses), NOT from the doc.redlines objects. The marker path is stable
     * across LibreOffice versions; the redline OBJECT property reads
     * (RedlineType/anchor/...) resolve differently per version (measured: a
     * redline that reports type="delete" on 26.8 reports type=null and throws
     * on anchor/RedlineDateTime on 7.6), so reading them directly yields a
     * shape-dependent, sometimes-empty list (the CI failure).
     *
     * Writer brackets every tracked change with an empty Redline marker portion
     * of the change's type on each side; text between a Delete pair is the
     * deleted text, between an Insert pair the inserted text. Walk paragraph
     * portions in document order and pair markers of matching type.
     */
    static List trackedChangesList(doc) {
        def changes = []
        String openType = null
        StringBuilder buf = new StringBuilder()
        for (para in paragraphs(doc)) {
            def pen
            try { pen = para.createEnumeration() } catch (ignored) { continue }
            while (pen.hasMoreElements()) {
                def portion = pen.nextElement()
                def tt = safeGet { portion.textPortionType }
                if (tt != null && tt.toString() == "Redline") {
                    def rt = safeGet { portion.redlineType }
                    def t = (rt == null ? "" : rt.toString()).toLowerCase()
                    if (t == "delete" || t == "insert") {
                        if (openType == null)          { openType = t; buf.setLength(0) }
                        else if (openType == t)        { changes << [type: t, text: buf.toString()]; openType = null; buf.setLength(0) }
                        else                           { changes << [type: openType, text: buf.toString()]; openType = t; buf.setLength(0) }
                    }
                    continue
                }
                if (openType != null) buf.append(safeGet { portion.string } ?: "")
            }
        }
        if (openType != null) changes << [type: openType, text: buf.toString()]  // unterminated marker pair
        return changes
    }

    static def trackChangesStatus(doc) {
        def rec = false, show = false, pending = 0
        try { rec = doc.getPropertyValue("RecordChanges") as boolean } catch (ignored) {}
        try { show = doc.getPropertyValue("ShowChanges") as boolean } catch (ignored) {}
        try { pending = doc.redlines.count } catch (ignored) {}
        return [recording: rec, showing: show, pending_count: pending]
    }

    // ---- paragraph / range traversal helpers shared by writer families ----

    /** Enumerate the paragraphs of a Writer doc as a List of XTextRange. */
    static List paragraphs(doc) {
        def out = []
        def en = doc.text.createEnumeration()
        while (en.hasMoreElements()) {
            def e = en.nextElement()
            try { if (e.supportsService("com.sun.star.text.Paragraph")) out << e } catch (ignored) {}
        }
        return out
    }

    /** Character offset of a text range's start from the document start
     *  (mcp-libre position calc). XText.createTextRangeByPositions(start,end)
     *  yields the span; its string length is the offset. */
    static int charOffset(doc, range) {
        try {
            def spanning = doc.text.createTextRangeByPositions(doc.text.start, range.start)
            return spanning.string.length()
        } catch (ignored) { return -1 }
    }

    // ---- controller / cursor / selection idioms shared by writer families ----

    static controller(doc) { return doc.getCurrentController() }

    static viewCursor(doc) { return controller(doc).getViewCursor() }

    /** A text cursor over the whole text body. */
    static textCursor(doc) { return doc.getText().createTextCursorByRange(doc.getText().getStart()) }

    /** The current text selection as an XTextRange, or null. (mcp-libre does
     *  getSelection().getByIndex(0); Writer's selection is itself a text range.) */
    static selection(doc) {
        def sel
        try { sel = controller(doc).getSelection() } catch (ignored) { return null }
        if (sel == null) return null
        // XTextSelection: its content is a single range; try getString() directly.
        try { sel.string; return sel } catch (ignored) {}
        try { return sel.getByIndex(0) } catch (ignored) { return null }
    }

    /** Find paragraph index (1-based) containing a 0-based char offset, by
     *  cumulative paragraph length walk (mcp-libre get_cursor_position). */
    static int paragraphAtOffset(List paras, int offset) {
        int acc = 0
        for (int i = 0; i < paras.size(); i++) {
            acc += paras[i].string.length() + 1   // +1 for paragraph break
            if (offset < acc) return i + 1
        }
        return paras.size()
    }

    // ---- formatting maps (mcp-libre _ALIGNMENT_VALUES etc.) ----
    static final Map ALIGN = [left: 0, right: 1, center: 2, justify: 3]
    static final Map REVERSE_ALIGN = [0: "left", 1: "right", 2: "center", 3: "justify"]

    static applyCharProps(obj, Map fmt) {
        if (fmt.bold != null)   obj.charWeight   = fmt.bold ? 150.0 : 100.0
        if (fmt.italic != null) obj.charPosture  = fmt.italic ? 2 : 0
        if (fmt.underline != null) obj.charUnderline = fmt.underline ? 1 : 0
        if (fmt.font_size != null)  obj.charHeight = (fmt.font_size as double)
        if (fmt.font_name != null)  obj.charFontName = fmt.font_name as String
    }

    // ---- .uno: dispatch (accept/reject tracked changes; no API method exists) ----
    /**
     * Fire a .uno command at the document frame on the office thread. Used for
     * AcceptAllTrackedChanges / RejectAllTrackedChanges etc., for which LibreOffice
     * exposes NO programmatic method (verified: the doc proxy has no acceptRedline).
     */
    static void dispatch(doc, String command) {
        def controller = doc.getCurrentController()
        def frame = controller.getFrame()
        def frameRaw = (frame instanceof com.lo.scripts.lib.Dyn) ? frame.target : frame
        def provider = com.sun.star.uno.UnoRuntime.queryInterface(
            com.sun.star.frame.XDispatchProvider, frameRaw)
        def helper = com.sun.star.frame.DispatchHelper.create(Host.context())
        // searchFlags 0 = the provider resolves the frame itself
        helper.executeDispatch(provider, command, "_self", 0, new com.sun.star.beans.PropertyValue[0])
    }

    /** Move the view cursor onto a range (for cursor-scoped .uno commands). */
    static void cursorToRange(doc, range) {
        def vc = viewCursor(doc)
        def raw = (range instanceof com.lo.scripts.lib.Dyn) ? range.target : range
        def xtr = com.sun.star.uno.UnoRuntime.queryInterface(com.sun.star.text.XTextRange, raw)
        vc.gotoRange((xtr != null) ? xtr : raw, false)
    }

    /**
     * Parse a color argument into a LibreOffice RGB int (0x00RRGGBB).
     * Accepts a JSON number (14540253), or a hex string ("FF8800",
     * "#FF8800", "0xFF8800"). Returns null for null. Throws
     * IllegalArgumentException with an actionable message on anything else,
     * so a typo surfaces as a tool error rather than "For input string".
     */
    static Integer toColor(val) {
        if (val == null) return null
        if (val instanceof Number) return (val as int)
        String s = (val as String).trim()
        if (s.startsWith("#")) s = s.substring(1)
        if (s.toLowerCase().startsWith("0x")) s = s.substring(2)
        if (!s.matches("(?i)[0-9a-f]{6}")) {
            throw new IllegalArgumentException(
                "color must be an RGB int or 6-digit hex string (e.g. \"FF8800\" or \"#FF8800\"); got: ${val}")
        }
        return Integer.parseInt(s, 16)
    }

    static def err(String msg) { return [success: false, error: msg] }
    static def ok(Map fields) { return ([success: true] + fields) }
}

import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer track-changes control. Ported from mcp-libre. Redline index is
 *  0-based into doc.getRedlines(). Accept/reject-all iterate in reverse so the
 *  shrinking list stays aligned (index shift). */
class WriterTrackChanges {

    @McpTool(name = "get_track_changes_status", description = "Track-changes status: {recording,showing,pending_count}.")
    def get_track_changes_status(args) {
        def req = U.requireDoc(); if (req.error) return req
        return U.ok(U.trackChangesStatus(req.doc))
    }

    @McpTool(name = "set_track_changes", description = "Turn recording on/off; optionally ShowChanges (default true).", write = true)
    @McpToolArgument(name = "enabled", type = "boolean", required = true, description = "record changes?")
    @McpToolArgument(name = "show", type = "boolean", description = "show changes (default true)")
    def set_track_changes(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            req.doc.setPropertyValue("RecordChanges", args.enabled as boolean)
            def show = args.show == null ? true : (args.show as boolean)
            req.doc.setPropertyValue("ShowChanges", show)
            return U.ok([recording: args.enabled as boolean, showing: show])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "get_tracked_changes", description = "List tracked changes: [{index,type,text,author,date,description}].")
    def get_tracked_changes(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        // type+text come from the version-stable TextPortion "Redline" marker
        // walk (U.trackedChangesList); the doc.redlines objects are read only to
        // best-effort enrich author/date/description, because those object
        // property reads resolve differently per LibreOffice version (their type/
        // text came back empty on 7.6 — the CI failure). A missing redline
        // object or a property that throws simply leaves that field absent.
        try {
            def markers = U.trackedChangesList(doc)
            int rlCount = 0
            try { rlCount = doc.redlines.count } catch (ignored) {}
            def out = []
            for (int i = 0; i < markers.size(); i++) {
                def m = markers[i]
                def text = m.text as String
                def entry = [index: i, type: m.type, text: text.length() > 500 ? text.substring(0, 500) : text]
                try {
                    def r = doc.redlines.getByIndex(i)
                    try { def a = r.redlineAuthor; if (a != null) entry.author = a } catch (ignored) {}
                    try { def d = r.redlineDateTime; if (d != null) entry.date = fmtDate(d) } catch (ignored) {}
                    try { def c = r.redlineComment; if (c != null) entry.description = c } catch (ignored) {}
                } catch (ignored) {}
                out << entry
            }
            // Marker walk found nothing but redlines exist (older shape): fall
            // back to the object properties so the count at least matches.
            if (out.isEmpty() && rlCount > 0) {
                for (int i = 0; i < rlCount; i++) {
                    def r
                    try { r = doc.redlines.getByIndex(i) } catch (ignored) { continue }
                    def entry = [index: i]
                    try { entry.type = U.redlineTypeName(r.redlineType) } catch (ignored) {}
                    try { def s = r.anchor.string; entry.text = s.length() > 500 ? s.substring(0, 500) : s } catch (ignored) {}
                    try { entry.author = r.redlineAuthor } catch (ignored) {}
                    try { entry.date = fmtDate(r.redlineDateTime) } catch (ignored) {}
                    try { entry.description = r.redlineComment } catch (ignored) {}
                    out << entry
                }
            }
            return U.ok([changes: out, count: out.size()])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "accept_tracked_change", description = "Accept one tracked change by 0-based index.", write = true)
    @McpToolArgument(name = "index", type = "number", required = true, description = "0-based redline index")
    def accept_tracked_change(args) {
        def req = U.requireDoc(); if (req.error) return req
        def idx = args.index as int
        try {
            def rl = req.doc.redlines
            if (idx < 0 || idx >= rl.count) return U.err("Index $idx out of range (0..${rl.count - 1})")
            // LibreOffice exposes no acceptRedline() method (verified); accept via
            // the cursor-scoped .uno command after placing the view cursor on the
            // redline (the redline proxy IS its XTextRange).
            U.cursorToRange(req.doc, rl.getByIndex(idx))
            U.dispatch(req.doc, ".uno:AcceptTrackedChange")
            return U.ok([accepted: idx])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "reject_tracked_change", description = "Reject one tracked change by 0-based index.", write = true)
    @McpToolArgument(name = "index", type = "number", required = true, description = "0-based redline index")
    def reject_tracked_change(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            def rl = req.doc.redlines
            def idx = args.index as int
            if (idx < 0 || idx >= rl.count) return U.err("Index $idx out of range (0..${rl.count - 1})")
            U.cursorToRange(req.doc, rl.getByIndex(idx))
            U.dispatch(req.doc, ".uno:RejectTrackedChange")
            return U.ok([rejected: idx])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "accept_all_changes", description = "Accept all tracked changes. Returns accepted count.", write = true)
    def accept_all_changes(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            int n = req.doc.redlines.count
            U.dispatch(req.doc, ".uno:AcceptAllTrackedChanges")
            return U.ok([accepted_count: n])
        } catch (e) { return U.err(msg(e)) }
    }
    @McpTool(name = "reject_all_changes", description = "Reject all tracked changes. Returns rejected count.", write = true)
    def reject_all_changes(args) {
        def req = U.requireDoc(); if (req.error) return req
        try {
            int n = req.doc.redlines.count
            U.dispatch(req.doc, ".uno:RejectAllTrackedChanges")
            return U.ok([rejected_count: n])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String fmtDate(d) {
        // com.sun.star.util.DateTime struct -> ISO-ish
        def pad = { int x -> x < 10 ? "0$x" : "$x" }
        return "${d.year}-${pad(d.month)}-${pad(d.day)}T${pad(d.hours)}:${pad(d.minutes)}:${pad(d.seconds)}"
    }
    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

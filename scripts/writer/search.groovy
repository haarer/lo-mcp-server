import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Writer search / replace, track-changes aware. Ported from mcp-libre.
 *  When recording/showing changes, matches inside Delete-redlines are skipped. */
class WriterSearch {

    private static boolean tcActive(doc) {
        def r = false, s = false
        try { r = doc.getPropertyValue("RecordChanges") as boolean } catch (ignored) {}
        try { s = doc.getPropertyValue("ShowChanges") as boolean } catch (ignored) {}
        return r || s
    }

    @McpTool(name = "find_text", description = "Find all occurrences of query; returns [{position,text}] (track-changes-aware).")
    @McpToolArgument(name = "query", type = "string", required = true, description = "text to search for")
    def find_text(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            def desc = doc.createSearchDescriptor()
            desc.searchRegularExpression = false
            desc.searchString = args.query as String
            def found = doc.findAll(desc)
            def tc = tcActive(doc)
            def matches = []
            if (found != null) {
                for (int i = 0; i < found.count; i++) {
                    def m
                    try { m = found.getByIndex(i) } catch (ignored) { continue }
                    if (tc && U.isInTrackedDeletion(m, doc)) continue
                    matches << [position: U.charOffset(doc, m), text: m.getString()]
                }
            }
            return U.ok([matches: matches, count: matches.size(), query: args.query, track_changes_active: tc])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "find_and_replace", description = "Replace the first (track-changes-aware) match.", write = true)
    @McpToolArgument(name = "old_text", type = "string", required = true, description = "text to find")
    @McpToolArgument(name = "new_text", type = "string", required = true, description = "replacement")
    def find_and_replace(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            def desc = doc.createSearchDescriptor()
            desc.searchString = args.old_text as String
            def tc = tcActive(doc)
            def found = doc.findFirst(desc)
            int guard = 0
            while (found != null && tc && U.isInTrackedDeletion(found, doc) && guard++ < 1000)
                found = doc.findNext(found.getEnd(), desc)
            if (found == null) return U.ok([replaced: false, old: args.old_text, new: args.new_text])
            def pos = U.charOffset(doc, found)
            found.setString(args.new_text as String)
            return U.ok([replaced: true, position: pos, old: args.old_text, new: args.new_text])
        } catch (e) { return U.err(msg(e)) }
    }

    @McpTool(name = "find_and_replace_all", description = "Replace all (track-changes-aware) matches; returns replacement count.", write = true)
    @McpToolArgument(name = "old_text", type = "string", required = true, description = "text to find")
    @McpToolArgument(name = "new_text", type = "string", required = true, description = "replacement")
    def find_and_replace_all(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        def tc = tcActive(doc)
        try {
            if (!tc) {   // native fast path
                def rep = doc.createReplaceDescriptor()
                rep.searchString = args.old_text as String
                rep.replaceString = args.new_text as String
                return U.ok([replaced_count: doc.replaceAll(rep), query: args.old_text])
            }
            int count = 0, guard = 0
            while (guard++ < 100000) {
                def desc = doc.createSearchDescriptor()
                desc.searchString = args.old_text as String
                def found = doc.findFirst(desc)
                while (found != null && U.isInTrackedDeletion(found, doc)) found = doc.findNext(found.getEnd(), desc)
                if (found == null) break
                found.setString(args.new_text as String)
                count++
            }
            return U.ok([replaced_count: count, query: args.old_text])
        } catch (e) { return U.err(msg(e)) }
    }

    private static String msg(e) { try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() } }
}

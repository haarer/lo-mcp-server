import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.lo.scripts.lib.UnoLib as U

/** Document lifecycle: create / info / list / save / export. Ported from
 *  mcp-libre (create_document_live, get_document_info_live, list_open_documents,
 *  save_document_live, export_document_live). Runs on the office thread. */
class DocumentTools {

    @McpTool(name = "create_document", description = "Create a new blank document. type: writer|calc|impress|draw.", write = true)
    @McpToolArgument(name = "type", type = "string", description = "writer|calc|impress|draw (default writer)")
    def create_document(args) {
        def t = (args.type ?: "writer") as String
        def url = [writer: "private:factory/swriter", calc: "private:factory/scalc",
                   impress: "private:factory/simpress", draw: "private:factory/sdraw"][t]
        if (url == null) return U.err("Unknown type: $t (writer|calc|impress|draw)")
        def desktop = U.getDesktop()
        def doc = desktop.loadComponentFromURL(url, "_blank", 0, new com.sun.star.beans.PropertyValue[0])
        return U.ok(infoFields(doc))
    }

    @McpTool(name = "get_document_info", description = "Info about the active document: type, title, url, modified, word/char counts, track-changes status.")
    def get_document_info(args) {
        def req = U.requireDoc(); if (req.error) return req
        return U.ok(infoFields(req.doc))
    }

    @McpTool(name = "list_documents", description = "List all open documents (title, type, url, modified).")
    def list_documents(args) {
        def docs = U.listDocs()
        def out = docs.collect { infoFields(it) }
        return U.ok([documents: out, count: out.size()])
    }

    @McpTool(name = "save_document", description = "Save the active document. If file_path given, save-as to it (file system path); else save in place.", write = true)
    @McpToolArgument(name = "file_path", type = "string", description = "Optional filesystem path; omit to save in place")
    def save_document(args) {
        def req = U.requireDoc(); if (req.error) return req
        def doc = req.doc
        try {
            if (args.file_path) {
                def fileUrl = toFileUrl(args.file_path as String)
                doc.storeAsURL(fileUrl, new com.sun.star.beans.PropertyValue[0])
                return U.ok([saved: args.file_path, url: doc.getURL()])
            } else if (doc.hasLocation()) {
                doc.store()
                return U.ok([saved: doc.getURL()])
            } else {
                return U.err("Document has no location; specify file_path")
            }
        } catch (e) { return U.err(saveMsg(e)) }
    }

    @McpTool(name = "export_document", description = "Export the active Writer document to another format.", write = true)
    @McpToolArgument(name = "format", type = "string", description = "pdf|docx|doc|odt|txt|rtf|html", required = true)
    @McpToolArgument(name = "file_path", type = "string", description = "Output filesystem path", required = true)
    def export_document(args) {
        def req = U.requireDoc(); if (req.error) return req
        def f = (args.format ?: "") as String
        def filters = [pdf: "writer_pdf_Export", docx: "MS Word 2007 XML", doc: "MS Word 97",
                       odt: "writer8", txt: "Text", rtf: "Rich Text Format", html: "HTML (StarWriter)"]
        def filter = filters[f]
        if (filter == null) return U.err("Unknown export format: $f")
        if (!args.file_path) return U.err("file_path is required")
        try {
            def props = [prop("FilterName", filter), prop("Overwrite", true)] as com.sun.star.beans.PropertyValue[]
            req.doc.storeToURL(toFileUrl(args.file_path as String), props)
            return U.ok([exported: args.file_path, format: f, filter: filter])
        } catch (e) { return U.err(saveMsg(e)) }
    }

    // ---- helpers ----
    private static prop(name, value) {
        def p = new com.sun.star.beans.PropertyValue()
        p.Name = name; p.Value = value; return p
    }
    /** Filesystem path -> file:// URL. Percent-encodes spaces; assumes an
     *  absolute path (mcp-libre relies on pyuno's systemPathToFileUrl, which is
     *  unavailable without a uno module in our in-process Groovy). */
    private static String toFileUrl(String path) {
        String p = path.replace("\\", "/")
        if (!p.startsWith("/")) p = "/$p"
        def segs = p.split("/", -1).collect { it.replace(" ", "%20") }
        return "file://" + segs.join("/")
    }
    private static String saveMsg(e) {
        try { return e.Message ?: e.toString() } catch (ignored) { return e.toString() }
    }

    private static Map infoFields(doc) {
        def out = [type: U.docType(doc)]
        try { out.url = doc.getURL() } catch (ignored) {}
        try { out.modified = doc.isModified() } catch (ignored) {}
        try { out.title = doc.title } catch (ignored) {}
        def t = U.docType(doc)
        if (t == "writer") {
            try {
                def text = doc.getText().getString()
                out.character_count = text.length()
                out.word_count = text.trim().isEmpty() ? 0 : text.trim().split(/\s+/).length
                out.track_changes = U.trackChangesStatus(doc)
            } catch (ignored) {}
            try { def sel = doc.getCurrentController().getSelection(); out.has_selection = (sel != null) } catch (ignored) {}
        } else if (t == "calc") {
            try {
                def sheets = doc.getSheets()
                out.sheet_count = sheets.count
                out.sheet_names = (0..<sheets.count).collect { sheets.getByIndex(it).name }
            } catch (ignored) {}
        }
        return out
    }
}

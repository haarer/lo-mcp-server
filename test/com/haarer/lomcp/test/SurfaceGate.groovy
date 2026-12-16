import com.fasterxml.jackson.databind.ObjectMapper
import com.haarer.lomcp.dispatch.DirectMarshaller
import com.haarer.lomcp.handlers.GroovyScriptScanner

/** M2 offline gate: the full Groovy surface must PARSE and DISCOVER with no
 *  LibreOffice present (dynamic Groovy: com.sun.star refs resolve at runtime, so
 *  bodies never execute here — only @McpTool metadata). A file that fails to
 *  compile is silently dropped by the scanner, so we assert the exact tool count
 *  AND a representative tool + schema from every family; a whole-family drop
 *  cannot hide. Run with libreoffice.jar on the classpath (mirrors the Java2
 *  loader runtime classpath; also lets inline com.sun.star.* struct refs
 *  compile at parse time). Exit 0 pass / 1 fail. */
class SurfaceGate {
    static int checks = 0, fails = 0
    static void check(String name, boolean cond, String detail = "") {
        checks++; if (cond) println "  ok   $name"
        else { fails++; println "  FAIL $name  -- $detail" }
    }
    // family -> [count, representative tool names]
    static Map EXPECT = [
        core        : [2,  ["echo", "echo_write"]],
        document    : [5,  ["create_document", "get_document_info", "list_documents", "save_document", "export_document"]],
        writer      : [33, ["get_text_content","get_paragraph_count","get_document_outline","get_paragraph","get_paragraphs_range",
                            "insert_text","format_text","goto_paragraph","goto_position","get_cursor_position","get_context_around_cursor",
                            "select_paragraph","select_text_range","delete_selection","replace_selection",
                            "list_paragraph_styles","get_style_properties","format_paragraph","create_paragraph_style","edit_paragraph_style","delete_paragraph_style",
                            "find_text","find_and_replace","find_and_replace_all",
                            "get_track_changes_status","set_track_changes","get_tracked_changes","accept_tracked_change","reject_tracked_change","accept_all_changes","reject_all_changes",
                            "get_comments","add_comment"]],
        calc        : [10, ["get_cell_value","set_cell_value","get_cell_range","set_cell_range","format_cell_range",
                            "merge_cells","list_sheets","rename_sheet","duplicate_sheet","delete_sheet"]],
    ]

    static void main(String[] a) {
        def scriptsDir = a.length > 0 ? a[0] : "scripts"
        def scanner = new GroovyScriptScanner(scriptsDir, new ObjectMapper(), new DirectMarshaller(), 5000)
        def res = scanner.scan()
        def byName = res.tools().collectEntries { [(it.name()): it] }
        def famCount = res.tools().groupBy { it.family() }.collectEntries { k, v -> [(k): v.size()] }
        println "discovered ${res.tools().size()} tools; per-family=${famCount}"

        def totalExpected = EXPECT.values().collect { it[0] as int }.sum() as int
        check("total tool count", res.tools().size() == totalExpected, "got ${res.tools().size()} expected $totalExpected")

        EXPECT.each { fam, spec ->
            def (cnt, names) = spec
            check("family $fam count", (famCount[fam] ?: 0) == cnt, "got ${famCount[fam]} expected $cnt")
            names.each { n ->
                def t = byName[n]
                check("$fam/${n} present", t != null, "missing tool $n")
                if (t != null) check("$fam/${n} family label", t.family() == fam, "family=${t.family()}")
            }
        }

        // spot-check argument schemas survived parsing
        check("create_document has type arg",
            byName["create_document"]?.inputSchema()?.get("properties")?.get("type") != null)
        check("get_paragraph requires paragraph",
            byName["get_paragraph"]?.inputSchema()?.get("required")?.contains("paragraph"))
        check("set_cell_range requires data",
            byName["set_cell_range"]?.inputSchema()?.get("required")?.contains("data"))
        // write-tier flagging on mutating tools
        check("insert_text is write-tier", byName["insert_text"]?.write() == true)
        check("accept_all_changes is write-tier", byName["accept_all_changes"]?.write() == true)
        // find_text only reads (searches); the mutators are the replace tools.
        check("find_text is read", byName["find_text"]?.write() == false)
        check("find_and_replace_all is write-tier", byName["find_and_replace_all"]?.write() == true)
        check("get_text_content is read", byName["get_text_content"]?.write() == false)

        println "\n$checks checks, $fails failed"
        System.exit(fails == 0 ? 0 : 1)
    }
}

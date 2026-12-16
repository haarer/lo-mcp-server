package com.haarer.lomcp.test

import com.fasterxml.jackson.databind.ObjectMapper
import com.haarer.lomcp.dispatch.DirectMarshaller
import com.haarer.lomcp.handlers.GroovyScriptScanner
import com.haarer.lomcp.protocol.McpProtocolHandler
import com.haarer.lomcp.protocol.McpSession

/** Offline verification of the Java core, NO LibreOffice required: scanner ->
 *  @McpTool discovery -> JSON-RPC tools/list + tools/call -> result, with a
 *  DirectMarshaller (runs the Groovy body on the calling thread).
 *  Exit 0 = pass, 1 = fail. */
class OfflineTest {

    static int checks = 0, fails = 0
    static void check(String name, boolean cond, String detail) {
        checks++
        if (cond) { println "  ok   $name" }
        else { fails++; println "  FAIL $name  -- $detail" }
    }

    static void main(String[] a) {
        def scriptsDir = a.length > 0 ? a[0] : "scripts"
        def mapper = new ObjectMapper()
        def scanner = new GroovyScriptScanner(scriptsDir, mapper, new DirectMarshaller(), 5000)
        def result = scanner.scan()
        println "scanned ${result.tools().size()} tools, ${result.resources().size()} resources"

        // R3/R4: Groovy ran (tool parsed+instantiated) and Jackson serialized
        check("scanner found the echo tool",
            result.tools().any { it.name() == "echo" }, "tools=${result.tools()*.name()}")
        check("echo tool schema built",
            result.tools().find{ it.name()=="echo" }?.inputSchema()?.get("properties") != null,
            "no inputSchema for echo")
        check("family is the subdir (core)",
            result.tools().find{ it.name()=="echo" }?.family() == "core",
            "family=${result.tools().find{it.name()=="echo"}?.family()}")
        check("write tool flagged write-tier",
            result.tools().find{ it.name()=="echo_write" }?.write() == true,
            "echo_write not write-tier")

        // drive the protocol directly
        def mgr = new McpSession.Manager()
        mgr.setLatestScan(result)
        def handler = new McpProtocolHandler(mapper, mgr)

        // initialize
        def initReq = mapper.readTree('{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}')
        def initRes = handler.handleRequest(null, null, initReq)
        def initJson = mapper.readTree(initRes.json())
        def sid = initRes.sessionId()
        check("initialize returns session id", sid != null, "no session id")
        check("initialize protocolVersion",
            initJson.get("result").get("protocolVersion").asText() == "2024-11-05",
            initJson.toString())
        check("initialize serverInfo.name",
            initJson.get("result").get("serverInfo").get("name").asText() == "lo-mcp-server",
            initJson.toString())

        def session = mgr.get(sid)
        check("session synced from scan", session.tools.find{ it.name()=="echo" } != null, "no echo in session")

        // tools/list
        def listReq = mapper.readTree('{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}')
        def listJson = mapper.readTree(handler.handleRequest(sid, session, listReq).json())
        def toolNames = []
        listJson.get("result").get("tools").each { toolNames << it.get("name").asText() }
        check("tools/list includes echo", toolNames.contains("echo"), "list=$toolNames")

        // tools/call echo (round-trip a Groovy body through the marshaller)
        def callReq = mapper.readTree('{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hello-blue-red"}}}')
        def callJson = mapper.readTree(handler.handleRequest(sid, session, callReq).json())
        def callText = callJson.get("result").get("content").get(0).get("text").asText()
        check("tools/call echo ran Groovy + returned text",
            callText.contains("hello-blue-red"), "text=$callText")
        check("tools/call no error",
            !callJson.get("result").has("isError") || !callJson.get("result").get("isError").asBoolean(),
            callJson.toString())

        // write-busy path exists: echo_write is write-tier and should also succeed standalone
        def writeReq = mapper.readTree('{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"echo_write","arguments":{"message":"mutate"}}}')
        def writeJson = mapper.readTree(handler.handleRequest(sid, session, writeReq).json())
        check("tools/call write-tier tool runs",
            writeJson.get("result").get("content").get(0).get("text").asText().contains("mutate"),
            writeJson.toString())

        // enabled-tools filter (admin gate): disable everything, echo hidden
        McpSession.disableAllTools()
        def filtered = mapper.readTree(handler.handleRequest(sid, session, listReq).json())
        def filteredNames = []
        filtered.get("result").get("tools").each { filteredNames << it.get("name").asText() }
        check("disableAllTools hides all tools", filteredNames.isEmpty(), "still listed=$filteredNames")
        McpSession.clearEnabledTools()

        println "\n$checks checks, $fails failed"
        System.exit(fails == 0 ? 0 : 1)
    }
}

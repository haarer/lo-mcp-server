import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument
import com.haarer.lomcp.handlers.McpResource

/** Core liveness/self-management tools. M1 scope: prove the scanner, JSON schema,
 *  and the blue->RED marshaller round-trip with the simplest possible bodies.
 *  Runs ON LibreOffice's office thread (the scanner marshals every body). */

@McpTool(name = "echo", description = "Liveness probe; returns the input back. Proves the MCP pipeline end-to-end.")
@McpToolArgument(name = "message", type = "string", description = "text to echo back")
def echo(args) {
    return [ok: true, echoed: args.message, note: "ran on office thread"]
}

// write-tier variant: exercises the @McpTool(write=true) HTTP-side gate path.
@McpTool(name = "echo_write", description = "Write-tier echo; used to verify the write-gate.", write = true)
@McpToolArgument(name = "message", type = "string", description = "text to echo back")
def echo_write(args) {
    return [ok: true, echoed: args.message, tier: "write"]
}

@McpResource(uri = "lo-mcp://status", name = "server status",
             description = "Static status resource.")
def statusResource(args) {
    return "lo-mcp-server online"
}

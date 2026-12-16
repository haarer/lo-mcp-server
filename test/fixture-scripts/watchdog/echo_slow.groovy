import com.haarer.lomcp.handlers.McpTool
import com.haarer.lomcp.handlers.McpToolArgument

// Test fixture (NOT deployed in production scripts/): drives the office-thread
// watchdog. wd_sleep blocks the office thread on Thread.sleep so the caller's
// bound (lo.mcp.call.timeout.ms) trips OfficeBusyException; wd_ping proves the
// queue is not starved afterwards.
@McpTool(name = "wd_sleep", description = "fixture: block office thread")
@McpToolArgument(name = "ms", type = "number", description = "sleep ms", required = true)
def wd_sleep(args) {
    def ms = (args.ms ?: 1) as long
    Thread.sleep(ms)
    return [slept: ms, callTimeout: System.getProperty("lo.mcp.call.timeout.ms", "?")]
}

@McpTool(name = "wd_ping", description = "fixture: fast office-thread probe")
def wd_ping(args) {
    return [ok: true, callTimeout: System.getProperty("lo.mcp.call.timeout.ms", "?")]
}

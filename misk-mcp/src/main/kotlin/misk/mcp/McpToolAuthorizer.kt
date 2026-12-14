package misk.mcp

import kotlin.reflect.KFunction
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi

/**
 * Decides which callers may list and call an MCP tool, as an [misk.ApplicationInterceptor] does for a web action.
 *
 * Bind factories with `multibind<McpToolAuthorizer.Factory>()`, typically to enforce annotations on [McpTool.handle]. A
 * caller may use a tool only if every authorizer created for it allows them. The web action hosting the MCP endpoint
 * still authorizes every request first.
 *
 * Tools the caller is not authorized for are omitted from `tools/list` and answered as unknown tools on `tools/call`,
 * unless [misk.mcp.config.McpToolConfig.list_unauthorized] is set.
 */
@ExperimentalMiskApi
interface McpToolAuthorizer {
  /** Whether [caller] may list and call the tool. [caller] is null if the request was not authenticated. */
  fun isAuthorized(caller: MiskCaller?): Boolean

  interface Factory {
    /**
     * Returns an authorizer for [tool], or null if this factory does not restrict it. [handle] is the function MCP
     * invokes for the tool: `handle(input)`, or `handle()` or `handle(input, meta)` for the bridge base classes. Called
     * once per tool when the server is created.
     */
    fun create(tool: McpTool<*>, handle: KFunction<*>): McpToolAuthorizer?
  }
}

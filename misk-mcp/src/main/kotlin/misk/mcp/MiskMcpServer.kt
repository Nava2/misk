package misk.mcp

import com.google.inject.Provider
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.logging.getLogger
import misk.mcp.config.McpServerConfig
import misk.mcp.config.asIcon
import misk.mcp.config.asPrompts
import misk.mcp.config.asResources
import misk.mcp.config.asTools
import misk.mcp.internal.McpClientConnection
import misk.mcp.internal.McpSessionCaller
import misk.mcp.internal.McpToolEntryPoint
import misk.mcp.internal.build
import misk.scope.ActionScoped

/**
 * Misk implementation of a Model Context Protocol (MCP) server.
 *
 * This class extends the MCP Kotlin SDK's [Server] class to provide MCP server capabilities within the Misk framework.
 * It handles both client-to-server events (tool calls, resource reads, prompt requests) and server-to-client events
 * (resource update notifications, logging).
 *
 * The Misk dependency injection system automatically configures the server with registered tools, resources, and
 * prompts, and the server exposes them to MCP clients through JSON-RPC 2.0 messages over Server-Sent Events (SSE).
 *
 * ## Key Features
 * - **Tool Execution**: Handles client requests to execute registered [McpTool] implementations
 * - **Resource Access**: Serves registered [McpResource] content to clients
 * - **Prompt Templates**: Provides registered [McpPrompt] templates for client use
 * - **Capability Negotiation**: The server automatically configures capabilities based on registered components
 * - **Session Management**: Manages multiple concurrent client sessions through SSE connections
 * - **Metrics Integration**: Automatically wires up all registered tools to [McpMetrics] for monitoring tool execution
 *   latency and outcomes
 * - **Per-Tool Access Control**: See [McpToolAuthorizer]
 *
 * ## Client-to-Server Events
 *
 * The server handles these incoming client requests:
 * - `tools/call` - Execute a registered tool with provided arguments
 * - `resources/read` - Read content from a registered resource
 * - `prompts/get` - Retrieve a prompt template with optional arguments
 * - `resources/subscribe` - Subscribe to resource update notifications (if enabled)
 *
 * ## Server-to-Client Events
 *
 * The server can send these events to clients:
 * - `resources/updated` - Notify clients of resource changes (when subscriptions are enabled)
 * - `logging` - Send log messages to clients for debugging
 *
 * ## Usage
 *
 * [McpServerModule] typically creates and manages the server, and web actions access it through
 * [misk.mcp.action.McpStreamManager]:
 * ```kotlin
 * class MyMcpWebAction @Inject constructor(
 *   private val mcpStreamManager: McpStreamManager
 * ) : WebAction {
 *
 *   @McpPost
 *   suspend fun handleMcpRequest(
 *     @RequestBody message: JSONRPCMessage,
 *     sendChannel: SendChannel<ServerSentEvent>
 *   ) {
 *     mcpStreamManager.withSseChannel(sendChannel) {
 *       // 'this' is MiskMcpServer - handle the client message
 *       handleMessage(message)
 *     }
 *   }
 * }
 * ```
 *
 * ## Configuration
 *
 * The server automatically determines capabilities from the [McpServerConfig] and registered components:
 * - The server enables tools capability if any [McpTool] implementations are registered
 * - The server enables resources capability if any [McpResource] or [McpResourceTemplate] implementations are registered
 * - The server enables prompts capability if any [McpPrompt] implementations are registered
 *
 * @param name The unique name identifier for this MCP server instance
 * @param config Configuration settings including version and capability flags
 * @param tools Set of tool implementations to register with the server
 * @param resources Set of resource implementations to register with the server
 * @param resourceTemplates Set of resource template implementations to register with the server
 * @param prompts Set of prompt implementations to register with the server
 * @param instructionsProvider Optional provider for server instructions text
 * @param caller The caller of the request that opens each session; required if any tool is restricted
 * @param toolAuthorizerFactories Factories for the [McpToolAuthorizer]s that restrict tools
 * @see misk.mcp.action.McpStreamManager For managing SSE streams and server lifecycle
 * @see McpTool For implementing executable tools
 * @see McpResource For implementing accessible resources
 * @see McpResourceTemplate For implementing parameterized resource templates
 * @see McpPrompt For implementing prompt templates
 */
@ExperimentalMiskApi
class MiskMcpServer
internal constructor(
  val name: String,
  val version: String,
  val config: McpServerConfig,
  tools: Set<McpTool<*>>,
  resources: Set<McpResource>,
  resourceTemplates: Set<McpResourceTemplate>,
  prompts: Set<McpPrompt>,
  instructionsProvider: Provider<String>? = null,
  private val mcpMetrics: McpMetrics,
  private val caller: ActionScoped<MiskCaller?>? = null,
  toolAuthorizerFactories: Collection<McpToolAuthorizer.Factory> = emptyList(),
) :
  Server(
    Implementation(
      name = name,
      version = version,
      icons = config.icons.map { it.asIcon() }.ifEmpty { null },
    ),
    ServerOptions(
      capabilities =
        ServerCapabilities(
          experimental = null,
          completions = null,
          logging = null,
          prompts = if (prompts.isNotEmpty()) config.prompts.asPrompts() else null,
          resources = if (resources.isNotEmpty() || resourceTemplates.isNotEmpty()) config.resources.asResources() else null,
          tools = if (tools.isNotEmpty()) config.tools.asTools() else null,
        ),
      enforceStrictCapabilities = config.enforce_strict_capabilities,
    ),
    instructionsProvider = instructionsProvider?.let { { it.get() } },
  ) {

  private val toolAuthorizers: Map<String, List<McpToolAuthorizer>> =
    tools.associate { tool ->
      val handle = McpToolEntryPoint.of(tool::class)
      tool.name to toolAuthorizerFactories.mapNotNull { it.create(tool, handle) }
    }

  private val hasRestrictedTools: Boolean = toolAuthorizers.values.any { it.isNotEmpty() }

  init {
    check(!hasRestrictedTools || caller != null) {
      "MCP server '$name' has tools restricted by McpToolAuthorizers, but no " +
        "ActionScoped<MiskCaller?> is bound. Install the modules that authenticate callers, such as " +
        "AccessControlModule and a MiskCallerAuthenticator."
    }

    prompts.forEach { prompt ->
      addPrompt(
        name = prompt.name,
        description = prompt.description,
        arguments = prompt.arguments,
        promptProvider = { request ->
          withContext(McpClientConnection(this)) { prompt.handler(request) }
        },
      )
    }

    resources.forEach { resource ->
      addResource(
        uri = resource.uri,
        name = resource.name,
        description = resource.description,
        mimeType = resource.mimeType,
        readHandler = { request ->
          withContext(McpClientConnection(this)) { resource.handler(request) }
        },
      )
    }

    resourceTemplates.forEach { template ->
      addResourceTemplate(
        uriTemplate = template.uriTemplate,
        name = template.name,
        description = template.description,
        mimeType = template.mimeType,
        readHandler = { request, variables ->
          withContext(McpClientConnection(this)) { template.handler(request, variables) }
        },
      )
    }

    tools.forEach { tool ->
      addTool(
        tool =
          Tool.build(tool.name, tool.inputSchema) {
            description = tool.description
            tool.outputSchema?.let { outputSchema = it }
            annotations =
              ToolAnnotations.build {
                title = tool.title
                readOnlyHint = tool.readOnlyHint
                destructiveHint = tool.destructiveHint
                idempotentHint = tool.idempotentHint
                openWorldHint = tool.openWorldHint
              }
            tool.meta?.let { meta = it }
          },
        handler = metricReportingHandler(tool.name, tool::handler),
      )
    }

    if (hasRestrictedTools && !config.tools.list_unauthorized) {
      // The SDK cannot hide tools, so replace its tools/list and tools/call handlers as each session connects.
      // Marking a session only after replacing them means a concurrent connect cannot skip a session that still has
      // the SDK's.
      val filteredSessionIds = ConcurrentHashMap.newKeySet<String>()
      onConnect {
        for (session in sessions.values) {
          if (session.sessionId !in filteredSessionIds) {
            session.setRequestHandler<ListToolsRequest>(Method.Defined.ToolsList) { _, _ ->
              val caller = currentCaller()
              ListToolsResult(
                tools = this.tools.values.map { it.tool }.filter { isAuthorized(it.name, caller) },
                nextCursor = null,
              )
            }
            // Unlike the SDK, answers unknown tools with the protocol error the MCP spec requires, so that hidden
            // tools, which metricReportingHandler answers with the same error, are indistinguishable from unknown ones.
            session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, _ ->
              val tool = this.tools[request.name] ?: throw unknownTool(request.name)
              try {
                tool.handler(clientConnection(session.sessionId), request)
              } catch (e: McpException) {
                throw e
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                logger.error(e) { "Error executing tool ${request.name}" }
                CallToolResult(
                  content = listOf(TextContent("Error executing tool ${request.name}: ${e.message}")),
                  isError = true,
                )
              }
            }
            if (filteredSessionIds.add(session.sessionId)) {
              session.onClose { filteredSessionIds.remove(session.sessionId) }
            }
          }
        }
      }
    }
  }

  /**
   * Resolves the caller for a new session. Call this while the HTTP request or WebSocket upgrade that opens the session
   * is in action scope, and add the result to the coroutine context that handles the session's messages.
   */
  internal fun sessionCallerContext(): CoroutineContext =
    if (hasRestrictedTools) McpSessionCaller(caller?.getIfInScope()) else EmptyCoroutineContext

  private suspend fun currentCaller(): MiskCaller? {
    val sessionCaller = currentCoroutineContext()[McpSessionCaller] ?: return caller?.getIfInScope()
    return sessionCaller.caller
  }

  private fun isAuthorized(toolName: String, caller: MiskCaller?): Boolean =
    toolAuthorizers[toolName].orEmpty().all { it.isAuthorized(caller) }

  private fun unknownTool(toolName: String) = McpException(RPCError.ErrorCode.INVALID_PARAMS, "Unknown tool: $toolName")

  private fun metricReportingHandler(
    toolName: String,
    handler: suspend (CallToolRequest) -> CallToolResult,
  ): suspend ClientConnection.(CallToolRequest) -> CallToolResult {
    return { request ->
      val mark = TimeSource.Monotonic.markNow()
      var outcome = McpMetrics.ToolCallOutcome.Success

      try {
        val caller = if (toolAuthorizers[toolName].isNullOrEmpty()) null else currentCaller()
        if (!isAuthorized(toolName, caller)) {
          logger.warn { "${caller ?: "Unauthenticated caller"} is not allowed to call MCP tool '$toolName'" }
          outcome = McpMetrics.ToolCallOutcome.Unauthorized
          if (!config.tools.list_unauthorized) throw unknownTool(request.name)
          CallToolResult(content = listOf(TextContent("Not authorized to call tool $toolName")), isError = true)
        } else {
          withContext(McpClientConnection(this)) { handler(request) }
            .also { result ->
              outcome =
                if (result.isError == true) McpMetrics.ToolCallOutcome.Error else McpMetrics.ToolCallOutcome.Success
            }
        }
      } catch (ex: McpException) {
        throw ex
      } catch (ex: Exception) {
        outcome = McpMetrics.ToolCallOutcome.Exception
        throw ex
      } finally {
        val duration = mark.elapsedNow()
        mcpMetrics.mcpToolHandlerLatency(duration, name, version, toolName, outcome)
      }
    }
  }

  companion object {
    private val logger = getLogger<MiskMcpServer>()
  }
}

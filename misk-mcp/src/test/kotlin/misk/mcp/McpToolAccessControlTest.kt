@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.RequestResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.prometheus.client.CollectorRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.mcp.config.McpServerConfig
import misk.mcp.config.McpToolConfig
import misk.metrics.summaryCount
import misk.metrics.v2.Metrics
import misk.scope.ActionScoped
import misk.security.authz.AccessAnnotationEntry
import misk.security.authz.Authenticated
import misk.security.authz.Unauthenticated

class McpToolAccessControlTest {
  @Serializable data class Input(val target: String)

  @Retention(AnnotationRetention.RUNTIME) annotation class OperatorAccess

  @Retention(AnnotationRetention.RUNTIME) annotation class UnregisteredAccess

  private class PublicTool : McpToolEmptyInput() {
    override val name = "public"
    override val description = "public"

    override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class AllCapabilitiesTool : McpTool<Input>() {
    override val name = "all"
    override val description = "all"
    override val requiredCapabilities = setOf(OPERATOR, AUDIT)

    override suspend fun handle(input: Input) = ToolResult(TextContent(input.target))
  }

  private class AnyCapabilityTool : MetaAwareMcpTool<Input>() {
    override val name = "any"
    override val description = "any"

    @Authenticated(capabilities = [ADMIN], services = [DEPLOY_SERVICE])
    override suspend fun handle(input: Input, meta: RequestMeta?) = ToolResult(TextContent("ok"))
  }

  private class CustomAccessTool : McpToolEmptyInput() {
    override val name = "custom"
    override val description = "custom"

    @OperatorAccess override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private open class AdminTool : McpToolEmptyInput() {
    override val name = "admin"
    override val description = "admin"

    @Authenticated(capabilities = [ADMIN]) override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class InheritedAdminTool : AdminTool()

  private class UnauthenticatedOverrideTool : AdminTool() {
    @Unauthenticated override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  @Test
  fun `tools are listed and callable only by authorized callers`() = runTest {
    val tools = arrayOf(PublicTool(), AllCapabilitiesTool(), AnyCapabilityTool(), CustomAccessTool())

    assertEquals(listOf("public"), server(*tools, caller = null).listToolNames())
    assertEquals(listOf("public", "custom"), server(*tools, caller = user(OPERATOR)).listToolNames())
    assertEquals(listOf("public", "all", "custom"), server(*tools, caller = user(OPERATOR, AUDIT)).listToolNames())
    assertEquals(listOf("public", "any"), server(*tools, caller = MiskCaller(service = DEPLOY_SERVICE)).listToolNames())
    assertEquals(4, server(*tools, caller = MiskCaller(user = "a", allowAll = true)).listToolNames().size)
    assertEquals("prod", server(*tools, caller = user(OPERATOR, AUDIT)).callText("all", """{"target": "prod"}"""))
  }

  @Test
  fun `unauthorized calls look like unknown tools, skip decoding, and record a metric`() = runTest {
    val registry = CollectorRegistry()
    val server = server(AllCapabilitiesTool(), caller = user(OPERATOR), registry = registry)

    val denied = server.callTool("all", """{"target": 42}""")

    assertEquals(server.callTool("unknown").copy(content = listOf(TextContent("Tool all not found"))), denied)
    assertEquals(
      1.0,
      registry.summaryCount(
        "mcp_tool_handler_latency",
        "server_name" to SERVER_NAME,
        "server_version" to "1.0.0",
        "tool_name" to "all",
        "tool_outcome" to "Unauthorized",
      ),
    )
  }

  @Test
  fun `list_unauthorized lists every tool but still rejects calls`() = runTest {
    val config = McpServerConfig(version = "1.0.0", tools = McpToolConfig(list_unauthorized = true))
    val server = server(AllCapabilitiesTool(), caller = user(OPERATOR), config = config)

    assertEquals(listOf("all"), server.listToolNames())
    assertEquals(
      "Not authorized to call tool all",
      (server.callTool("all", """{"target": "x"}""").content.single() as TextContent).text,
    )
  }

  @Test
  fun `the most-derived handle decides`() = runTest {
    assertEquals(emptyList(), server(InheritedAdminTool(), caller = user(AUDIT)).listToolNames())
    assertEquals("ok", server(UnauthenticatedOverrideTool(), caller = null).callText("admin"))
  }

  @Test
  fun `unrestricted servers never resolve the caller`() = runTest {
    val caller =
      object : ActionScoped<MiskCaller?> {
        override fun get(): MiskCaller? = error("caller must not be resolved")
      }

    assertEquals("ok", server(PublicTool(), caller = caller).callText("public"))
  }

  @Test
  fun `startup fails on misconfigured access control`() {
    class Contradictory : McpToolEmptyInput() {
      override val name = "a"
      override val description = "a"

      @Unauthenticated @Authenticated(capabilities = [ADMIN]) override suspend fun handle() = ToolResult()
    }

    class AnnotatedHelper : McpToolEmptyInput() {
      override val name = "b"
      override val description = "b"

      override suspend fun handle() = helper()

      @Authenticated(capabilities = [ADMIN]) fun helper() = ToolResult()
    }

    class Unregistered : McpToolEmptyInput() {
      override val name = "c"
      override val description = "c"

      @UnregisteredAccess override suspend fun handle() = ToolResult()
    }

    class DroppedOverride : AdminTool() {
      override suspend fun handle() = ToolResult()
    }

    for (tool in listOf(Contradictory(), AnnotatedHelper(), Unregistered(), DroppedOverride())) {
      assertFailsWith<IllegalStateException>(tool::class.simpleName) { server(tool, caller = null) }
    }
    assertFailsWith<IllegalStateException> {
      MiskMcpServer(
        name = SERVER_NAME,
        version = "1.0.0",
        config = McpServerConfig(version = "1.0.0"),
        tools = setOf(AdminTool()),
        resources = emptySet(),
        resourceTemplates = emptySet(),
        prompts = emptySet(),
        mcpMetrics = McpMetrics(Metrics.factory(CollectorRegistry())),
      )
    }
  }

  private fun server(
    vararg tools: McpTool<*>,
    caller: MiskCaller?,
    registry: CollectorRegistry = CollectorRegistry(),
    config: McpServerConfig = McpServerConfig(version = "1.0.0"),
  ) = server(*tools, caller = ActionScoped.of(caller), registry = registry, config = config)

  private fun server(
    vararg tools: McpTool<*>,
    caller: ActionScoped<MiskCaller?>,
    registry: CollectorRegistry = CollectorRegistry(),
    config: McpServerConfig = McpServerConfig(version = "1.0.0"),
  ) =
    MiskMcpServer(
      name = SERVER_NAME,
      version = "1.0.0",
      config = config,
      tools = tools.toCollection(LinkedHashSet()),
      resources = emptySet(),
      resourceTemplates = emptySet(),
      prompts = emptySet(),
      mcpMetrics = McpMetrics(Metrics.factory(registry)),
      caller = caller,
      accessAnnotationEntries = listOf(AccessAnnotationEntry<OperatorAccess>(capabilities = listOf(OPERATOR))),
    )

  private fun user(vararg capabilities: String) = MiskCaller(user = "alice", capabilities = capabilities.toSet())

  private suspend fun MiskMcpServer.listToolNames(): List<String> =
    dispatch<ListToolsResult>("""{"jsonrpc": "2.0", "id": 1, "method": "tools/list"}""").tools.map { it.name }

  private suspend fun MiskMcpServer.callTool(name: String, arguments: String = "{}"): CallToolResult =
    dispatch(
      """{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "$name", "arguments": $arguments}}"""
    )

  private suspend fun MiskMcpServer.callText(name: String, arguments: String = "{}"): String {
    val result = callTool(name, arguments)
    assertEquals(false, result.isError ?: false, result.toString())
    return (result.content.single() as TextContent).text
  }

  private suspend inline fun <reified T : RequestResult> MiskMcpServer.dispatch(request: String): T {
    val transport = InMemoryTransport()
    val session = createSession(transport)
    try {
      return transport.receive(McpJson.decodeFromString<JSONRPCMessage>(request)) as T
    } finally {
      session.close()
    }
  }

  private class InMemoryTransport : AbstractTransport() {
    private val responses = mutableListOf<JSONRPCMessage>()

    override suspend fun start() = Unit

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
      responses += message
    }

    override suspend fun close() = invokeOnCloseCallback()

    suspend fun receive(request: JSONRPCMessage): RequestResult? {
      _onMessage(request)
      return responses.filterIsInstance<JSONRPCResponse>().single().result
    }
  }

  private companion object {
    const val SERVER_NAME = "access-control-unit-test"
    const val ADMIN = "admin"
    const val OPERATOR = "operator"
    const val AUDIT = "audit"
    const val DEPLOY_SERVICE = "deploy-bot"
  }
}

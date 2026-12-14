@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.prometheus.client.CollectorRegistry
import kotlin.reflect.KFunction
import kotlin.reflect.full.findAnnotation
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
import misk.scope.ActionScoped

class McpToolAuthorizerTest {
  @Serializable data class Input(val target: String)

  /** A service-specific annotation, enforced through the [McpToolAuthorizer] extension point. */
  @Retention(AnnotationRetention.RUNTIME) annotation class RequiresAll(vararg val capabilities: String)

  object RequiresAllFactory : McpToolAuthorizer.Factory {
    override fun create(tool: McpTool<*>, handle: KFunction<*>): McpToolAuthorizer? {
      val required = handle.findAnnotation<RequiresAll>()?.capabilities?.toSet() ?: return null
      return object : McpToolAuthorizer {
        override fun isAuthorized(caller: MiskCaller?) =
          caller != null && (caller.allowAll || caller.capabilities.containsAll(required))
      }
    }
  }

  private class PublicTool : McpToolEmptyInput() {
    override val name = "public"
    override val description = "public"

    override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class AllCapabilitiesTool : McpTool<Input>() {
    override val name = "all"
    override val description = "all"

    @RequiresAll(OPERATOR, AUDIT) override suspend fun handle(input: Input) = ToolResult(TextContent(input.target))
  }

  private class MetaAwareAdminTool : MetaAwareMcpTool<Input>() {
    override val name = "meta"
    override val description = "meta"

    @RequiresAll(ADMIN) override suspend fun handle(input: Input, meta: RequestMeta?) = ToolResult(TextContent("ok"))
  }

  private open class AdminTool : McpToolEmptyInput() {
    override val name = "admin"
    override val description = "admin"

    @RequiresAll(ADMIN) override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  private class InheritedAdminTool : AdminTool()

  private class OperatorOverrideTool : AdminTool() {
    @RequiresAll(OPERATOR) override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  @Test
  fun `tools are listed and callable only by authorized callers`() = runTest {
    val tools = arrayOf(PublicTool(), AllCapabilitiesTool(), MetaAwareAdminTool())

    assertEquals(listOf("public"), server(*tools, caller = null).listToolNames())
    assertEquals(listOf("public"), server(*tools, caller = user(OPERATOR)).listToolNames())
    assertEquals(listOf("public", "all"), server(*tools, caller = user(OPERATOR, AUDIT)).listToolNames())
    assertEquals(listOf("public", "meta"), server(*tools, caller = user(ADMIN)).listToolNames())
    assertEquals("prod", server(*tools, caller = user(OPERATOR, AUDIT)).callText("all", """{"target": "prod"}"""))
  }

  @Test
  fun `unauthorized calls get the unknown tool protocol error, skip decoding, and record a metric`() = runTest {
    val registry = CollectorRegistry()
    val server = server(AllCapabilitiesTool(), caller = user(OPERATOR), registry = registry)

    assertEquals(
      RPCError(RPCError.ErrorCode.INVALID_PARAMS, "Unknown tool: all"),
      server.callError("all", """{"target": 42}"""),
    )
    assertEquals(RPCError(RPCError.ErrorCode.INVALID_PARAMS, "Unknown tool: other"), server.callError("other"))
    assertEquals(
      1.0,
      registry.summaryCount(
        "mcp_tool_handler_latency",
        "server_name" to TEST_SERVER_NAME,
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
  fun `authorizers see the most-derived handle`() = runTest {
    assertEquals(emptyList(), server(InheritedAdminTool(), caller = user(OPERATOR)).listToolNames())
    assertEquals(listOf("admin"), server(InheritedAdminTool(), caller = user(ADMIN)).listToolNames())
    assertEquals(listOf("admin"), server(OperatorOverrideTool(), caller = user(OPERATOR)).listToolNames())
  }

  @Test
  fun `unrestricted servers never resolve the caller`() = runTest {
    val caller =
      object : ActionScoped<MiskCaller?> {
        override fun get(): MiskCaller? = error("caller must not be resolved")
      }

    assertEquals(
      "ok",
      testServer(PublicTool(), factories = listOf(RequiresAllFactory), caller = caller).callText("public"),
    )
  }

  @Test
  fun `startup fails if tools are restricted but no caller is bound`() {
    assertFailsWith<IllegalStateException> {
      testServer(AdminTool(), factories = listOf(RequiresAllFactory), caller = null)
    }
  }

  private fun server(
    vararg tools: McpTool<*>,
    caller: MiskCaller?,
    registry: CollectorRegistry = CollectorRegistry(),
    config: McpServerConfig = McpServerConfig(version = "1.0.0"),
  ) =
    testServer(
      *tools,
      factories = listOf(RequiresAllFactory),
      caller = ActionScoped.of(caller),
      registry = registry,
      config = config,
    )

  private companion object {
    const val ADMIN = "admin"
    const val OPERATOR = "operator"
    const val AUDIT = "audit"
  }
}

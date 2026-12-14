@file:OptIn(ExperimentalMiskApi::class)

package misk.mcp

import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.mcp.internal.AccessAnnotationMcpToolAuthorizer
import misk.scope.ActionScoped
import misk.security.authz.AccessAnnotationEntry
import misk.security.authz.Authenticated
import misk.security.authz.Unauthenticated

class AccessAnnotationMcpToolAuthorizerTest {
  @Serializable data class Input(val target: String)

  @Retention(AnnotationRetention.RUNTIME) annotation class OperatorAccess

  @Retention(AnnotationRetention.RUNTIME) annotation class UnregisteredAccess

  private class AnyOfTool : McpToolEmptyInput() {
    override val name = "any"
    override val description = "any"

    @Authenticated(capabilities = [ADMIN], services = [DEPLOY_SERVICE])
    override suspend fun handle() = ToolResult(TextContent("ok"))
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

  private class UnauthenticatedOverrideTool : AdminTool() {
    @Unauthenticated override suspend fun handle() = ToolResult(TextContent("ok"))
  }

  @Test
  fun `access annotations follow web action rules`() = runTest {
    val tools = arrayOf(AnyOfTool(), CustomAccessTool())
    suspend fun allowedTools(caller: MiskCaller?) =
      server(*tools, caller = caller).let { server ->
        listOf("any", "custom").filter { server.callTool(it).isError != true }
      }

    assertEquals(emptyList(), allowedTools(null))
    assertEquals(listOf("any"), allowedTools(user(ADMIN)))
    assertEquals(listOf("any"), allowedTools(MiskCaller(service = DEPLOY_SERVICE)))
    assertEquals(listOf("custom"), allowedTools(user(OPERATOR)))
    assertEquals(listOf("any", "custom"), allowedTools(MiskCaller(user = "a", allowAll = true)))
    assertEquals("Not authorized to call tool any", server(*tools, caller = null).callDenial("any"))
  }

  @Test
  fun `Unauthenticated on an override removes the restriction`() = runTest {
    assertEquals("ok", server(UnauthenticatedOverrideTool(), caller = null).callText("admin"))
  }

  @Test
  fun `startup fails on misplaced or contradictory annotations`() {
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

    class AnnotatedHandleHelper : McpTool<Input>() {
      override val name = "d"
      override val description = "d"

      override suspend fun handle(input: Input) = handle()

      @Authenticated(capabilities = [ADMIN]) private fun handle() = ToolResult()
    }

    class Unregistered : McpToolEmptyInput() {
      override val name = "c"
      override val description = "c"

      @UnregisteredAccess override suspend fun handle() = ToolResult()
    }

    class DroppedOverride : AdminTool() {
      override suspend fun handle() = ToolResult()
    }

    for (tool in
      listOf(Contradictory(), AnnotatedHelper(), AnnotatedHandleHelper(), Unregistered(), DroppedOverride())) {
      assertFailsWith<IllegalStateException>(tool::class.simpleName) { server(tool, caller = null) }
    }
  }

  private fun server(vararg tools: McpTool<*>, caller: MiskCaller?) =
    testServer(
      *tools,
      factories =
        listOf(
          AccessAnnotationMcpToolAuthorizer.Factory(
            listOf(AccessAnnotationEntry<OperatorAccess>(capabilities = listOf(OPERATOR))),
            emptyList(),
          )
        ),
      caller = ActionScoped.of(caller),
    )

  private companion object {
    const val ADMIN = "admin"
    const val OPERATOR = "operator"
    const val DEPLOY_SERVICE = "deploy-bot"
  }
}

package misk.mcp.internal

import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import kotlin.reflect.KClass
import kotlin.reflect.KClassifier
import kotlin.reflect.KFunction
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.javaMethod
import misk.annotation.ExperimentalMiskApi
import misk.mcp.McpTool
import misk.mcp.McpToolEmptyInput
import misk.mcp.MetaAwareMcpTool
import misk.mcp.MetaAwareStructuredMcpTool
import misk.mcp.MetaAwareTool
import misk.mcp.StructuredMcpTool
import misk.mcp.StructuredMcpToolEmptyInput

/** Finds the `handle` function that [McpTool] invokes for a tool class. */
@OptIn(ExperimentalMiskApi::class)
internal object McpToolEntryPoint {
  val BASE_TOOL_CLASSES: Set<KClass<*>> =
    setOf(
      Any::class,
      McpTool::class,
      StructuredMcpTool::class,
      McpToolEmptyInput::class,
      StructuredMcpToolEmptyInput::class,
      MetaAwareMcpTool::class,
      MetaAwareStructuredMcpTool::class,
      MetaAwareTool::class,
    )

  /** The most-derived override of `handle(input)`, `handle()` or `handle(input, meta)` that the tool implements. */
  fun of(toolClass: KClass<*>): KFunction<*> {
    val inputType = inputType(toolClass)
    return toolClass.memberFunctions
      .filter { isEntryPoint(it, inputType) && it.javaMethod?.declaringClass?.kotlin !in BASE_TOOL_CLASSES }
      .singleOrNull() ?: error("Cannot find the handle() that MCP invokes for ${toolClass.qualifiedName}")
  }

  fun inputType(toolClass: KClass<*>): KClassifier? =
    toolClass.allSupertypes.firstOrNull { it.classifier == McpTool::class }?.arguments?.singleOrNull()?.type?.classifier

  /** Whether [function] is a `handle` overload that MCP may invoke, rather than an unrelated overload. */
  fun isEntryPoint(function: KFunction<*>, inputType: KClassifier?): Boolean {
    if (function.name != "handle") return false
    val parameters = function.valueParameters
    fun isInput(index: Int): Boolean {
      val classifier = parameters[index].type.classifier
      return classifier == inputType || classifier is KTypeParameter
    }
    return when (parameters.size) {
      0 -> true
      1 -> isInput(0)
      2 -> isInput(0) && parameters[1].type.classifier == RequestMeta::class
      else -> false
    }
  }
}

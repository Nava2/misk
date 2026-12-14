package misk.mcp.internal

import io.modelcontextprotocol.kotlin.sdk.types.RequestMeta
import kotlin.reflect.KClass
import kotlin.reflect.KClassifier
import kotlin.reflect.KFunction
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.declaredFunctions
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.valueParameters
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.logging.getLogger
import misk.mcp.McpTool
import misk.mcp.McpToolEmptyInput
import misk.mcp.MetaAwareMcpTool
import misk.mcp.MetaAwareStructuredMcpTool
import misk.mcp.MetaAwareTool
import misk.mcp.StructuredMcpTool
import misk.mcp.StructuredMcpToolEmptyInput
import misk.security.authz.AccessAnnotationEntry
import misk.security.authz.AccessAnnotationPolicy
import misk.security.authz.Authenticated
import misk.security.authz.Unauthenticated

/**
 * Authorizes callers for one tool: access annotations on [McpTool.handle], evaluated by [AccessAnnotationPolicy], and
 * every capability in [McpTool.requiredCapabilities]. Tools with neither are left to the hosting web action.
 */
@OptIn(ExperimentalMiskApi::class)
internal class McpToolAccessPolicy
private constructor(
  private val toolName: String,
  private val annotationPolicy: AccessAnnotationPolicy?,
  private val requiredCapabilities: Set<String>,
) {
  val isRestricted: Boolean = annotationPolicy != null || requiredCapabilities.isNotEmpty()

  fun isAuthorized(caller: MiskCaller?): Boolean {
    if (!isRestricted) return true
    if (caller == null) return false
    if (caller.allowAll) return true
    if (annotationPolicy != null && !annotationPolicy.isAuthorized(caller)) return false
    return caller.capabilities.containsAll(requiredCapabilities)
  }

  fun checkCallAuthorized(caller: MiskCaller?): Boolean {
    val authorized = isAuthorized(caller)
    if (!authorized) {
      logger.warn { "${caller ?: "Unauthenticated caller"} is not allowed to call MCP tool '$toolName'" }
    }
    return authorized
  }

  companion object {
    private val logger = getLogger<McpToolAccessPolicy>()

    fun forTool(
      tool: McpTool<*>,
      registeredEntries: Collection<AccessAnnotationEntry>,
      excludeFromAllowAnyService: Set<String>,
    ): McpToolAccessPolicy {
      val toolClass = tool::class
      val toolDescription = "MCP tool '${tool.name}' (${toolClass.qualifiedName})"
      val registeredAnnotations = registeredEntries.map { it.annotation }.toSet()

      validateAccessAnnotationPlacement(toolClass, toolDescription, registeredAnnotations)

      val handleAnnotations = toolClass.handleFunctions().flatMap { it.annotations }
      handleAnnotations
        .firstOrNull { it.isConventionalAccessAnnotation() && it.annotationClass !in registeredAnnotations }
        ?.let { annotation ->
          error(
            "$toolDescription is annotated with @${annotation.annotationClass.qualifiedName}, but no " +
              "AccessAnnotationEntry is registered for it. Register one with " +
              "multibind<AccessAnnotationEntry>().toInstance(AccessAnnotationEntry<" +
              "${annotation.annotationClass.simpleName}>(capabilities = ..., services = ...))"
          )
        }

      val entries = AccessAnnotationPolicy.entriesFor(handleAnnotations, registeredEntries)
      val unauthenticated = handleAnnotations.any { it is Unauthenticated }

      check(!unauthenticated || (entries.isEmpty() && tool.requiredCapabilities.isEmpty())) {
        "$toolDescription is annotated with @${Unauthenticated::class.qualifiedName}, but also declares access " +
          "annotations or requiredCapabilities. This is a contradiction."
      }

      val annotationPolicy =
        entries.takeIf { it.isNotEmpty() }?.let { AccessAnnotationPolicy(it, excludeFromAllowAnyService) }
      if (annotationPolicy?.deniesAll == true) {
        logger.warn { "$toolDescription has an empty set of allowed services and capabilities. Access will be denied." }
      }

      return McpToolAccessPolicy(
        toolName = tool.name,
        annotationPolicy = annotationPolicy,
        requiredCapabilities = tool.requiredCapabilities.toSet(),
      )
    }

    /** The most-derived overrides of the `handle` functions that [McpTool] invokes; other overloads are excluded. */
    private fun KClass<*>.handleFunctions(): List<KFunction<*>> {
      val inputType = inputTypeClassifier()
      return memberFunctions.filter { it.isHandleEntryPoint(inputType) }
    }

    private fun KClass<*>.inputTypeClassifier(): KClassifier? =
      allSupertypes.firstOrNull { it.classifier == McpTool::class }?.arguments?.singleOrNull()?.type?.classifier

    private fun KFunction<*>.isHandleEntryPoint(inputType: KClassifier?): Boolean {
      if (name != HANDLE) return false
      val parameters = valueParameters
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

    /** Fails on access annotations that would otherwise be ignored. */
    private fun validateAccessAnnotationPlacement(
      toolClass: KClass<*>,
      toolDescription: String,
      registeredAnnotations: Set<KClass<out Annotation>>,
    ) {
      val handleAnnotations = toolClass.handleFunctions().flatMap { it.annotations }
      val handleIsAnnotated = handleAnnotations.any { it.isAccessAnnotation(registeredAnnotations) }
      val inputType = toolClass.inputTypeClassifier()
      val userClasses = (listOf(toolClass) + toolClass.allSuperclasses).filterNot { it in BASE_TOOL_CLASSES }
      for (clazz in userClasses) {
        clazz.annotations
          .firstOrNull { it.isAccessAnnotation(registeredAnnotations) }
          ?.let { annotation ->
            error(
              "$toolDescription has @${annotation.annotationClass.simpleName} on ${clazz.qualifiedName}. MCP tool " +
                "access annotations must be placed on handle()."
            )
          }
        for (function in clazz.declaredFunctions) {
          val annotation = function.annotations.firstOrNull { it.isAccessAnnotation(registeredAnnotations) } ?: continue
          check(function.isHandleEntryPoint(inputType)) {
            "$toolDescription has @${annotation.annotationClass.simpleName} on ${function.name}(). MCP tool " +
              "access annotations must be placed on handle()."
          }
          check(handleIsAnnotated) {
            "$toolDescription overrides handle() without access annotations, but ${clazz.qualifiedName}.handle() " +
              "has @${annotation.annotationClass.simpleName}. Annotations are not inherited: repeat them on the " +
              "override, or annotate it with @${Unauthenticated::class.simpleName} to remove the restriction."
          }
        }
      }
    }

    private fun Annotation.isAccessAnnotation(registeredAnnotations: Set<KClass<out Annotation>>): Boolean =
      this is Authenticated ||
        this is Unauthenticated ||
        annotationClass in registeredAnnotations ||
        isConventionalAccessAnnotation()

    private fun Annotation.isConventionalAccessAnnotation(): Boolean =
      annotationClass.simpleName?.endsWith(ACCESS_ANNOTATION_SUFFIX) == true

    private const val HANDLE = "handle"
    private const val ACCESS_ANNOTATION_SUFFIX = "Access"

    private val BASE_TOOL_CLASSES: Set<KClass<*>> =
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
  }
}

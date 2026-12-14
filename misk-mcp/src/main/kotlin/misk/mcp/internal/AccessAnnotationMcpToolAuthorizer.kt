package misk.mcp.internal

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlin.reflect.KClass
import kotlin.reflect.KFunction
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.declaredFunctions
import misk.MiskCaller
import misk.annotation.ExperimentalMiskApi
import misk.logging.getLogger
import misk.mcp.McpTool
import misk.mcp.McpToolAuthorizer
import misk.security.authz.AccessAnnotationEntry
import misk.security.authz.AccessAnnotationPolicy
import misk.security.authz.Authenticated
import misk.security.authz.ExcludeFromAllowAnyService
import misk.security.authz.Unauthenticated

/** Applies Misk access annotations on a tool's `handle` with [AccessAnnotationPolicy], as web actions do. */
@OptIn(ExperimentalMiskApi::class)
internal class AccessAnnotationMcpToolAuthorizer private constructor(private val policy: AccessAnnotationPolicy) :
  McpToolAuthorizer {
  override fun authorize(caller: MiskCaller?): McpToolAuthorizer.Decision =
    if (caller != null && policy.isAuthorized(caller)) McpToolAuthorizer.Decision.ALLOW
    else McpToolAuthorizer.Decision.DENY

  @Singleton
  class Factory
  @Inject
  constructor(
    private val registeredEntries: List<AccessAnnotationEntry>,
    @ExcludeFromAllowAnyService private val excludeFromAllowAnyService: List<String>,
  ) : McpToolAuthorizer.Factory {
    private val registeredAnnotations = registeredEntries.map { it.annotation }.toSet()

    override fun create(tool: McpTool<*>, handle: KFunction<*>): McpToolAuthorizer? {
      val toolDescription = "MCP tool '${tool.name}' (${tool::class.qualifiedName})"
      validatePlacement(tool::class, handle, toolDescription)

      handle.annotations
        .firstOrNull { it.isConventionalAccessAnnotation() && it.annotationClass !in registeredAnnotations }
        ?.let { annotation ->
          error(
            "$toolDescription is annotated with @${annotation.annotationClass.qualifiedName}, but no " +
              "AccessAnnotationEntry is registered for it. Register one with " +
              "multibind<AccessAnnotationEntry>().toInstance(AccessAnnotationEntry<" +
              "${annotation.annotationClass.simpleName}>(capabilities = ..., services = ...))"
          )
        }

      val entries = AccessAnnotationPolicy.entriesFor(handle.annotations, registeredEntries)
      check(entries.isEmpty() || handle.annotations.none { it is Unauthenticated }) {
        "$toolDescription is annotated with @${Unauthenticated::class.qualifiedName} and other access " +
          "annotations. This is a contradiction."
      }
      if (entries.isEmpty()) return null

      val policy = AccessAnnotationPolicy(entries, excludeFromAllowAnyService.toSet())
      if (policy.deniesAll) {
        logger.warn { "$toolDescription has an empty set of allowed services and capabilities. Access will be denied." }
      }
      return AccessAnnotationMcpToolAuthorizer(policy)
    }

    /**
     * Fails on access annotations that would otherwise be ignored: on the class, on functions other than the `handle`
     * that MCP invokes, and on a superclass `handle` whose override drops them.
     */
    private fun validatePlacement(toolClass: KClass<*>, handle: KFunction<*>, toolDescription: String) {
      val handleIsAnnotated = handle.annotations.any { it.isAccessAnnotation() }
      val inputType = McpToolEntryPoint.inputType(toolClass)
      val userClasses =
        (listOf(toolClass) + toolClass.allSuperclasses).filterNot { it in McpToolEntryPoint.BASE_TOOL_CLASSES }
      for (clazz in userClasses) {
        clazz.annotations
          .firstOrNull { it.isAccessAnnotation() }
          ?.let { annotation ->
            error(
              "$toolDescription has @${annotation.annotationClass.simpleName} on ${clazz.qualifiedName}. MCP tool " +
                "access annotations must be placed on handle()."
            )
          }
        for (function in clazz.declaredFunctions) {
          val annotation = function.annotations.firstOrNull { it.isAccessAnnotation() } ?: continue
          val isInvokedHandle =
            McpToolEntryPoint.isEntryPoint(function, inputType) && function.parameters.size == handle.parameters.size
          check(isInvokedHandle) {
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

    private fun Annotation.isAccessAnnotation(): Boolean =
      this is Authenticated ||
        this is Unauthenticated ||
        annotationClass in registeredAnnotations ||
        isConventionalAccessAnnotation()

    private fun Annotation.isConventionalAccessAnnotation(): Boolean =
      annotationClass.simpleName?.endsWith("Access") == true
  }

  companion object {
    private val logger = getLogger<AccessAnnotationMcpToolAuthorizer>()
  }
}

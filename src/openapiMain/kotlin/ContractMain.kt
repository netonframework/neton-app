@file:OptIn(neton.core.annotations.InternalNetonApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package appcontract

import neton.core.Neton
import applicationModules
import neton.core.http.HttpMethod
import neton.core.http.RouteEndpoint
import neton.http.adapter.OpenApiProfile
import neton.http.adapter.assembleOpenApi
import neton.routing.RoutingComponent
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import startNetonApplication

fun main(args: Array<String>) {
    if (args.firstOrNull() != "export-openapi") {
        startNetonApplication(args)
        return
    }
    require(args.size == 3 && args[2].startsWith("--env="))
    val routing = RoutingComponent.contractProfile(arrayOf(args[2]))
    val html = RouteEndpoint(HttpMethod.GET, "/", null, "/")
    val document = assembleOpenApi("Neton App", Neton.VERSION, applicationModules(), OpenApiProfile(
        routing.groups, routing.mounts, routing.security,
        securityEnabled = false, // The standard Neton App startup does not install security.
        exclusions = mapOf(html to "HTML landing page written through HttpContext"),
    ))
    val file = checkNotNull(fopen(args[1], "w")) { "Cannot write OpenAPI document" }
    try {
        check(fputs(document.toString(), file) >= 0)
    } finally {
        check(fclose(file) == 0)
    }
}

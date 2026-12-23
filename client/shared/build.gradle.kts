import groovy.json.JsonSlurper
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val repoRoot = rootProject.projectDir.parentFile
val openApiFile = repoRoot.resolve("docs/openapi.json")
val generatedApiKotlinDir = layout.buildDirectory.dir("generated/api/commonMain/kotlin")
val generatedApiManifest = layout.buildDirectory.file("generated/api/contract-manifest.txt")
val generatedApiFile = generatedApiKotlinDir.map {
    it.file("io/muzimi/studio/shared/api/generated/ApiDtos.kt")
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        getByName("commonMain").kotlin.srcDir(generatedApiKotlinDir.get().asFile)
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        getByName("androidMain").dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.okhttp)
            implementation(libs.androidx.media3.exoplayer)
            implementation(libs.androidx.media3.ui)
            implementation(libs.androidx.media3.datasource.okhttp)
        }
        getByName("desktopMain").dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.okhttp)
            implementation(libs.jna)
            implementation(libs.jna.platform)
        }
        getByName("desktopTest").dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.ktor.client.mock)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}

val generateApiDtos = tasks.register("generateApiDtos") {
    group = "contract"
    description = "Generate shared DTOs from the checked-in docs/openapi.json."
    inputs.file(openApiFile)
    outputs.dir(generatedApiKotlinDir.get().asFile)
    outputs.file(generatedApiManifest.get().asFile)
    doLast {
        val spec = JsonSlurper().parse(openApiFile) as Map<*, *>
        @Suppress("UNCHECKED_CAST")
        val specMap = spec as Map<String, Any?>
        val generator = OpenApiDtoGenerator(specMap)
        val dtoFile = generatedApiFile.get().asFile
        dtoFile.parentFile.mkdirs()
        dtoFile.writeText(generator.generate(), Charsets.UTF_8)
        val manifestFile = generatedApiManifest.get().asFile
        manifestFile.parentFile.mkdirs()
        manifestFile.writeText(generator.manifestText(), Charsets.UTF_8)
    }
}

tasks.matching { it.name.startsWith("compile") && it.name.contains("Kotlin") }.configureEach {
    dependsOn(generateApiDtos)
}

val verifyApiContract = tasks.register("verifyApiContract") {
    group = "verification"
    description = "Verify generated DTOs, routes, and handwritten contract-facing fields against docs/openapi.json."
    dependsOn(generateApiDtos, "compileKotlinDesktop")
    inputs.file(openApiFile)
    inputs.file(repoRoot.resolve("client/shared/src/commonMain/kotlin/io/muzimi/studio/shared/net/ApiRoutes.kt"))
    inputs.file(repoRoot.resolve("client/shared/src/commonMain/kotlin/io/muzimi/studio/shared/contract/DraftSummary.kt"))
    doLast {
        fun fail(message: String): Nothing = throw GradleException("verifyApiContract: $message")

        val spec = JsonSlurper().parse(openApiFile) as Map<*, *>
        if (!spec["openapi"].toString().startsWith("3.1")) {
            fail("docs/openapi.json must be OpenAPI 3.1, got ${spec["openapi"]}")
        }
        val paths = (spec["paths"] as? Map<*, *>) ?: fail("missing paths")
        val httpVerbs = setOf("get", "post", "put", "patch", "delete")
        val specOps = mutableSetOf<String>()
        for ((rawPath, rawOps) in paths) {
            val ops = rawOps as? Map<*, *> ?: continue
            for ((rawMethod, _) in ops) {
                val method = rawMethod.toString().lowercase()
                if (method in httpVerbs) specOps += "${method.uppercase()} $rawPath"
            }
        }
        if (specOps.size != 53) {
            fail("expected 53 Contract A + Extension B operations, found ${specOps.size}")
        }

        val routesFile = repoRoot.resolve("client/shared/src/commonMain/kotlin/io/muzimi/studio/shared/net/ApiRoutes.kt")
        if (!routesFile.isFile) fail("missing ${routesFile.path}")
        val routeRegex = Regex("""ApiRoute\(\s*HttpMethod\.(Get|Post|Put|Patch|Delete)\s*,\s*"([^"]+)"\s*,\s*(true|false)\s*\)""")
        val routes = routeRegex.findAll(routesFile.readText(Charsets.UTF_8)).map { match ->
            val method = match.groupValues[1].uppercase()
            val path = match.groupValues[2]
            val auth = match.groupValues[3].toBoolean()
            Triple(method, path, auth)
        }.toList()
        if (routes.isEmpty()) fail("no ApiRoute entries found in ApiRoutes.kt")
        val routeOps = routes.map { "${it.first} ${it.second}" }.toSet()
        if (routeOps.size != routes.size) fail("duplicate ApiRoute entries")
        val missing = specOps - routeOps
        val extra = routeOps - specOps
        if (missing.isNotEmpty()) fail("routes missing from ApiRoutes.kt: ${missing.sorted()}")
        if (extra.isNotEmpty()) fail("routes not present in docs/openapi.json: ${extra.sorted()}")
        routes.forEach { (method, path, auth) ->
            val expectedAuth = !(method == "GET" && path == "/api/v1/health")
            if (auth != expectedAuth) fail("wrong auth flag for $method $path (expected $expectedAuth)")
        }
        if (routes.none { it.first == "GET" && it.second == "/api/v1/health" && !it.third }) {
            fail("health route must be public")
        }

        val schemas = ((spec["components"] as? Map<*, *>)?.get("schemas") as? Map<*, *>)
            ?: fail("missing component schemas")
        val manifestFile = generatedApiManifest.get().asFile
        if (!manifestFile.isFile) fail("missing generated manifest; run generateApiDtos")
        val manifestSchemas = mutableSetOf<String>()
        val manifestProperties = mutableMapOf<String, MutableSet<String>>()
        manifestFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|")
            when (parts.first()) {
                "schema" -> manifestSchemas += parts[1]
                "property" -> manifestProperties.getOrPut(parts[1]) { mutableSetOf() } += parts[2]
            }
        }
        if (schemas.size != 76) {
            fail("expected 76 Contract A + Extension B schemas, found ${schemas.size}")
        }
        val specSchemaNames = schemas.keys.map { it.toString() }.toSet()
        if (!manifestSchemas.containsAll(specSchemaNames)) {
            fail("generated schemas missing from docs/openapi.json coverage: ${specSchemaNames - manifestSchemas}")
        }
        for ((rawName, rawSchema) in schemas) {
            val name = rawName.toString()
            val props = ((rawSchema as Map<*, *>)["properties"] as? Map<*, *>)?.keys?.map { it.toString() }?.toSet() ?: emptySet()
            if ((manifestProperties[name] ?: emptySet()) != props) {
                fail("generated fields for $name drift from docs/openapi.json")
            }
        }

        val generatedFile = generatedApiFile.get().asFile
        if (!generatedFile.isFile) fail("missing generated DTO file")
        val generatedSource = generatedFile.readText(Charsets.UTF_8)
        val requiredSchemas = listOf(
            "HealthResponse", "StatusResponse", "DraftListResponse", "DraftSummary",
            "DraftDetailResponse", "DraftMediaUrls", "PackListResponse", "PackDetailResponse",
            "JobListResponse", "JobOut", "DraftTemplatePreviewRequest", "DraftTemplatePreviewResponse",
            "DraftTemplateLockedFields", "AnalyticsImportRequest", "AnalyticsImportResponse",
            "AnalyticsImportItemResult", "AnalyticsQueryResponse", "AnalyticsSnapshotInput",
            "AnalyticsSnapshotOut", "AnalyticsEntityAggregate", "AnalyticsSuggestRequest",
            "AnalyticsSuggestResponse", "AnalyticsSuggestion",
        )
        requiredSchemas.forEach { name ->
            if (!Regex("""(?:data\s+)?class\s+$name\b""").containsMatchIn(generatedSource)) {
                fail("generated DTO missing $name")
            }
        }

        fun camel(wire: String): String {
            val parts = wire.split('_')
            return parts.first() + parts.drop(1).joinToString("") { part ->
                part.replaceFirstChar { ch -> ch.uppercaseChar() }
            }
        }
        val summaryFile = repoRoot.resolve("client/shared/src/commonMain/kotlin/io/muzimi/studio/shared/contract/DraftSummary.kt")
        val summarySource = summaryFile.readText(Charsets.UTF_8)
        for (schemaName in listOf("DraftSummary", "DraftMediaUrls")) {
            val schema = schemas[schemaName] as? Map<*, *> ?: fail("missing schema $schemaName")
            val props = ((schema["properties"] as? Map<*, *>)?.keys ?: emptySet<Any?>()).map { it.toString() }
            for (wire in props) {
                val field = camel(wire)
                if (!Regex("""val\s+$field\s*:""").containsMatchIn(summarySource)) {
                    fail("contract/DraftSummary.kt missing field $field for $schemaName.$wire")
                }
            }
        }
        logger.lifecycle("verifyApiContract: ${specOps.size} operations and ${schemas.size} schemas verified; generated DTOs compiled.")
    }
}

android {
    namespace = "io.muzimi.studio.shared"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

/** Minimal generic OpenAPI 3.1 component-schema -> kotlinx.serialization DTO generator. */
class OpenApiDtoGenerator(spec: Map<String, Any?>) {
    private val schemas: Map<String, Any?> =
        ((spec["components"] as? Map<*, *>)?.get("schemas") as? Map<*, *>)
            ?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
    private val schemaNames: Set<String> = schemas.keys
    private val usedNames: MutableSet<String> = schemaNames.toMutableSet()
    private val inlineSchemas: MutableMap<String, Map<String, Any?>> = linkedMapOf()
    private val renderedClasses: MutableList<String> = mutableListOf()
    private val manifestLines: MutableList<String> = mutableListOf()

    private fun mapOfAny(value: Any?): Map<String, Any?> =
        (value as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()

    private fun listOfAny(value: Any?): List<Any?> = value as? List<*> ?: emptyList()

    private fun kotlinString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> { append('\\'); append('\\') }
                '"' -> { append('\\'); append('"') }
                '$' -> { append('\\'); append('$') }
                '\n' -> { append('\\'); append('n') }
                '\r' -> { append('\\'); append('r') }
                '\t' -> { append('\\'); append('t') }
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun pascal(raw: String): String {
        val parts = raw.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        val joined = parts.joinToString("") { it.replaceFirstChar { ch -> ch.uppercaseChar() } }.ifEmpty { "Nested" }
        return if (joined.first().isDigit()) "N$joined" else joined
    }

    private fun camel(raw: String): String {
        val parts = raw.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "field"
        val first = parts.first().replaceFirstChar { it.lowercaseChar() }
        var name = first + parts.drop(1).joinToString("") { it.replaceFirstChar { ch -> ch.uppercaseChar() } }
        if (name.first().isDigit()) name = "f$name"
        val keywords = setOf(
            "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if",
            "in", "interface", "is", "null", "object", "package", "return", "super", "this",
            "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while",
        )
        if (name in keywords) name = name + "Field"
        return name
    }

    private fun schemaTypeName(schema: Map<String, Any?>): String? {
        val value = schema["type"]
        return when (value) {
            is String -> if (value == "null") null else value
            is List<*> -> value.firstOrNull { it.toString() != "null" }?.toString()
            else -> null
        }
    }

    private fun isNullableSchema(schema: Map<String, Any?>): Boolean {
        val typeValue = schema["type"]
        if (typeValue == "null") return true
        if (typeValue is List<*> && typeValue.any { it.toString() == "null" }) return true
        val anyOf = schema["anyOf"] as? List<*>
        return anyOf?.any { mapOfAny(it)["type"] == "null" } == true
    }

    private fun inlineClassName(owner: String, prop: String): String {
        val base = owner + pascal(prop)
        var candidate = base
        var index = 2
        while (candidate in usedNames) {
            candidate = base + index
            index += 1
        }
        usedNames += candidate
        return candidate
    }

    private fun refName(ref: String): String {
        val name = ref.substringAfterLast("/")
        if (name !in schemaNames) error("Unresolved schema ref: $ref")
        return name
    }

    private fun typeCode(owner: String, prop: String, schema: Map<String, Any?>): String {
        val ref = schema["\$ref"] as? String
        if (ref != null) return refName(ref)
        val anyOf = schema["anyOf"] as? List<*>
        if (anyOf != null) {
            val branches = anyOf.map { mapOfAny(it) }
            val nullable = branches.any { it["type"] == "null" }
            val nonNull = branches.filter { it["type"] != "null" }
            val inner = when (nonNull.size) {
                0 -> "JsonElement"
                1 -> typeCode(owner, prop, nonNull.first())
                else -> "JsonElement"
            }
            return if (nullable && !inner.endsWith("?")) "$inner?" else inner
        }
        if (schema["properties"] is Map<*, *> && mapOfAny(schema["properties"]).isNotEmpty()) {
            val className = inlineClassName(owner, prop)
            inlineSchemas[className] = schema
            return className
        }
        return when (schemaTypeName(schema)) {
            "string" -> "String"
            "integer" -> "Int"
            "number" -> "Double"
            "boolean" -> "Boolean"
            "array" -> {
                val items = mapOfAny(schema["items"])
                "List<${typeCode(owner, prop + "Item", items)}>"
            }
            "object" -> {
                val additional = schema["additionalProperties"]
                when (additional) {
                    is Boolean -> if (additional) "JsonObject" else "JsonObject"
                    is Map<*, *> -> {
                        val valueSchema = mapOfAny(additional)
                        if (valueSchema.isEmpty()) "JsonObject"
                        else "Map<String, ${typeCode(owner, prop + "Value", valueSchema)}>"
                    }
                    else -> "JsonObject"
                }
            }
            else -> "JsonElement"
        }
    }

    private fun isOptionalRefLike(owner: String, prop: String, schema: Map<String, Any?>): Boolean {
        val ref = schema["\$ref"]
        if (ref is String) return true
        val anyOf = schema["anyOf"] as? List<*>
        if (anyOf != null) {
            val nonNull = anyOf.map { mapOfAny(it) }.filter { it["type"] != "null" }
            return nonNull.size == 1 && isOptionalRefLike(owner, prop, nonNull.first())
        }
        return schema["properties"] is Map<*, *> && mapOfAny(schema["properties"]).isNotEmpty()
    }

    private fun defaultValueFor(type: String): String {
        val plain = type.removeSuffix("?")
        return when {
            plain == "String" -> "\"\""
            plain == "Int" -> "0"
            plain == "Double" -> "0.0"
            plain == "Boolean" -> "false"
            plain.startsWith("List<") -> "emptyList()"
            plain.startsWith("Map<") -> "emptyMap()"
            plain == "JsonObject" -> "JsonObject(emptyMap())"
            plain == "JsonElement" -> "JsonNull"
            else -> "null"
        }
    }

    private fun literalFor(type: String, value: Any?): String? {
        val plain = type.removeSuffix("?")
        return when {
            plain == "String" -> if (value is String) kotlinString(value) else null
            plain == "Int" -> when (value) {
                is Number -> value.toLong().toString()
                is String -> value.toIntOrNull()?.toString()
                else -> null
            }
            plain == "Double" -> when (value) {
                is Number -> {
                    val d = value.toDouble()
                    if (d == d.toLong().toDouble()) "${d.toLong()}.0" else d.toString()
                }
                is String -> value.toDoubleOrNull()?.let { d ->
                    if (d == d.toLong().toDouble()) "${d.toLong()}.0" else d.toString()
                }
                else -> null
            }
            plain == "Boolean" -> when (value) {
                is Boolean -> value.toString()
                is String -> value.toBooleanStrictOrNull()?.toString()
                else -> null
            }
            else -> null
        }
    }

    private fun resolveProperty(owner: String, wire: String, schema: Map<String, Any?>, required: Boolean): Pair<String, String?> {
        val baseType = typeCode(owner, wire, schema)
        if (required) return baseType to null
        val nullable = isNullableSchema(schema) || baseType.endsWith("?")
        if (nullable) {
            val type = if (baseType.endsWith("?")) baseType else "$baseType?"
            val rawDefault = schema["default"] ?: schema["const"] ?: (schema["enum"] as? List<*>)?.firstOrNull()
            val literal = rawDefault?.let { literalFor(type, it) }
            return type to (literal ?: "null")
        }
        if (isOptionalRefLike(owner, wire, schema)) {
            return "$baseType?" to "null"
        }
        val rawDefault = schema["default"] ?: schema["const"] ?: (schema["enum"] as? List<*>)?.firstOrNull()
        val literal = rawDefault?.let { literalFor(baseType, it) } ?: defaultValueFor(baseType)
        return baseType to literal
    }

    private fun renderClass(name: String, schema: Map<String, Any?>): String {
        val props = mapOfAny(schema["properties"])
        manifestLines += "schema|$name"
        val required = (schema["required"] as? List<*>)?.map { it.toString() }?.toSet() ?: emptySet()
        if (props.isEmpty()) return "@Serializable\nclass $name"
        val usedProps = mutableSetOf<String>()
        val lines = mutableListOf<String>()
        for ((wire, rawProp) in props) {
            val propSchema = mapOfAny(rawProp)
            val isRequired = wire in required
            var propName = camel(wire)
            if (!usedProps.add(propName)) {
                var suffix = 2
                while (!usedProps.add(propName + suffix)) suffix += 1
                propName = propName + suffix
            }
            val (type, defaultExpr) = resolveProperty(name, wire, propSchema, isRequired)
            manifestLines += "property|$name|$wire"
            val defaultClause = if (defaultExpr != null) " = $defaultExpr" else ""
            lines += "    @SerialName(${kotlinString(wire)})\n    val $propName: $type$defaultClause,"
        }
        return "@Serializable\ndata class $name(\n${lines.joinToString("\n")}\n)"
    }

    fun generate(): String {
        val queue = ArrayDeque<Pair<String, Map<String, Any?>>>()
        schemaNames.sorted().forEach { name ->
            queue.addLast(name to mapOfAny(schemas[name]))
        }
        while (queue.isNotEmpty()) {
            val (name, schema) = queue.removeFirst()
            renderedClasses += renderClass(name, schema)
            while (inlineSchemas.isNotEmpty()) {
                val iterator = inlineSchemas.entries.iterator()
                val (inlineName, inlineSchema) = iterator.next()
                iterator.remove()
                queue.addLast(inlineName to inlineSchema)
            }
        }
        return buildString {
            appendLine("// Generated by :shared:generateApiDtos from docs/openapi.json (Contract A + Extension B). Do not edit.")
            appendLine("package io.muzimi.studio.shared.api.generated")
            appendLine()
            appendLine("import kotlinx.serialization.SerialName")
            appendLine("import kotlinx.serialization.Serializable")
            appendLine("import kotlinx.serialization.json.JsonElement")
            appendLine("import kotlinx.serialization.json.JsonNull")
            appendLine("import kotlinx.serialization.json.JsonObject")
            appendLine()
            appendLine(renderedClasses.joinToString("\n\n"))
        }
    }

    fun manifestText(): String = manifestLines.sorted().joinToString("\n", postfix = "\n")
}

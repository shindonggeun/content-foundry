package foundry.support

import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.dataformat.yaml.YAMLMapper
import java.io.File

/** 저장소 루트의 `contracts/`. */
object Contracts {
    val dir = File(System.getProperty("contracts.dir"))
    val json: JsonMapper = JsonMapper.builder().build()
    val openApi: JsonNode = YAMLMapper.builder().build().readTree(dir.resolve("openapi.yaml"))

    private val registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)

    fun read(path: String): JsonNode = json.readTree(dir.resolve(path))

    fun schema(path: String): Schema = schema(read(path))

    fun schema(node: JsonNode): Schema = registry.getSchema(node)

    /** `components/schemas` 의 스키마. `$ref` 가 가리키는 다른 스키마도 함께 읽는다. */
    fun openApiSchema(name: String): Schema = schema(
        json.createObjectNode().put("\$ref", "#/components/schemas/$name").set("components", openApi["components"]),
    )

    /** 실패 위치를 JSON Pointer 로 모은다. 빠졌거나 정의하지 않은 필드는 그 필드 이름까지 붙인다. */
    fun violations(schema: Schema, instance: JsonNode): Set<String> = schema.validate(instance)
        .map { error ->
            // dependentRequired 의 property 는 있는 쪽 필드이고, 빠진 필드는 첫 인자다
            val field = if (error.keyword == "dependentRequired") error.arguments.first() else error.property
            "${error.instanceLocation}${field?.let { "/$it" } ?: ""}"
        }
        .toSet()
}

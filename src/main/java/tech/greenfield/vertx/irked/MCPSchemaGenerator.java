package tech.greenfield.vertx.irked;

import java.lang.reflect.Type;

import com.github.victools.jsonschema.generator.Option;
import com.github.victools.jsonschema.generator.OptionPreset;
import com.github.victools.jsonschema.generator.SchemaGenerator;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import com.github.victools.jsonschema.generator.SchemaVersion;
import com.github.victools.jsonschema.module.jackson.JacksonModule;
import com.github.victools.jsonschema.module.jackson.JacksonOption;

import io.vertx.core.json.JsonObject;

/**
 * Generates JSON schemas for Java types, for {@code @MCPTool(bodyType)}, using the victools JSON schema generator
 * with its Jackson module - so the schema describes the JSON that Jackson (and Vert.x JSON mapping) reads into the type.
 *
 * The victools libraries are optional dependencies of Irked: this class must only be loaded after checking that they
 * are available (see {@link MCPToolDefinition}), because loading it fails if they are not.
 */
class MCPSchemaGenerator {

	private static SchemaGenerator generator;

	/**
	 * Generate the JSON schema of a Java type
	 * @param type the type to describe
	 * @return a JSON schema (draft 2020-12, without a {@code $schema} keyword)
	 */
	static synchronized JsonObject generate(Type type) {
		if (generator == null)
			generator = new SchemaGenerator(new SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
					.with(new JacksonModule(JacksonOption.RESPECT_JSONPROPERTY_REQUIRED, JacksonOption.FLATTENED_ENUMS_FROM_JSONVALUE))
					.without(Option.SCHEMA_VERSION_INDICATOR)
					.build());
		return new JsonObject(generator.generateSchema(type).toString());
	}
}

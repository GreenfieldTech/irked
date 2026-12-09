package tech.greenfield.vertx.irked;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import tech.greenfield.vertx.irked.annotations.MCPTool;
import tech.greenfield.vertx.irked.annotations.MCPTool.In;
import tech.greenfield.vertx.irked.annotations.MCPTool.Param;
import tech.greenfield.vertx.irked.exceptions.InvalidRouteConfiguration;

/**
 * An HTTP endpoint exposed as a tool by the {@link MCPService}: generates the tool's MCP definition from the route,
 * and the HTTP request that a tool call dispatches to the router from the call arguments.
 */
class MCPToolDefinition {

	/** Name of the tool argument that holds the request body */
	static final String BODY = "body";

	// path parameter syntax, as parsed by Vert.x-web
	private static final Pattern PATH_PARAM = Pattern.compile(":([A-Za-z][A-Za-z0-9_]*)");
	private static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean", "array");
	private static final Set<HttpMethod> BODY_METHODS = Set.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH);

	private final String name;
	private final HttpMethod method;
	private final String path;
	private final RouteConfiguration route;
	private final MCPTool spec;
	private final List<String> pathParams = new ArrayList<>();
	private final Map<String, Param> params = new LinkedHashMap<>(); // query and header arguments, by name
	private final Map<String, String> types = new LinkedHashMap<>(); // JSON type of each path, query and header argument
	private final boolean hasBody;
	private final boolean bodyRequired;
	private final JsonObject inputSchema;

	/**
	 * Create a tool definition for a route path
	 * @param route the route configuration, annotated with {@link MCPTool}
	 * @param method HTTP method of the route
	 * @param path the route's full path (including the mount prefixes of its controllers)
	 * @param name unique tool name to use
	 * @throws InvalidRouteConfiguration if the {@link MCPTool} annotation doesn't fit the route
	 */
	MCPToolDefinition(RouteConfiguration route, HttpMethod method, String path, String name) throws InvalidRouteConfiguration {
		this.route = route;
		this.spec = route.getMCPTool();
		this.method = method;
		this.path = path;
		this.name = name;
		Matcher m = PATH_PARAM.matcher(path);
		while (m.find())
			if (!pathParams.contains(m.group(1)))
				pathParams.add(m.group(1));
		Map<String, Class<?>> javaTypes = route.getPathParameterTypes();
		for (String p : pathParams)
			types.put(p, jsonType(javaTypes.get(p)));

		Map<String, Param> pathParamSpecs = new LinkedHashMap<>();
		for (Param p : spec.params()) {
			String type = p.type().isEmpty() ? null : p.type();
			if (type != null && !TYPES.contains(type))
				throw invalid("argument '" + p.name() + "' has an unsupported type '" + type + "' (use one of " + TYPES + ")");
			if (p.in() == In.PATH) {
				if (!pathParams.contains(p.name()))
					throw invalid("'" + p.name() + "' is not a path parameter of " + path);
				if ("array".equals(type))
					throw invalid("path parameter '" + p.name() + "' can't be an array");
				pathParamSpecs.put(p.name(), p);
				if (type != null)
					types.put(p.name(), type);
				continue;
			}
			if (pathParams.contains(p.name()) || params.containsKey(p.name()) || BODY.equals(p.name()))
				throw invalid("argument name '" + p.name() + "' is used more than once (or is the reserved name '" + BODY + "')");
			if (p.in() == In.HEADER && "array".equals(type))
				throw invalid("header '" + p.name() + "' can't be an array");
			if (p.in() == In.HEADER && !p.name().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))
				throw invalid("'" + p.name() + "' is not a valid header name");
			params.put(p.name(), p);
			types.put(p.name(), type == null ? "string" : type);
		}

		JsonObject bodySchema = null;
		boolean hasBodyType = spec.bodyType() != Void.class;
		if (!spec.body().isEmpty() && hasBodyType)
			throw invalid("only one of body and bodyType can be set");
		if ((!spec.body().isEmpty() || hasBodyType) && !BODY_METHODS.contains(method))
			throw invalid(method + " requests don't have a body, but a body schema is set");
		if (!spec.body().isEmpty())
			try {
				bodySchema = new JsonObject(spec.body());
			} catch (DecodeException e) {
				throw invalid("the body schema is not a valid JSON object: " + e.getMessage());
			}
		if (hasBodyType) {
			if (!isSchemaGeneratorAvailable())
				throw invalid("bodyType requires the victools JSON schema generator - add the com.github.victools:" +
						"jsonschema-generator and com.github.victools:jsonschema-module-jackson dependencies");
			try {
				bodySchema = MCPSchemaGenerator.generate(spec.bodyType());
			} catch (RuntimeException e) {
				throw invalid("failed to generate a JSON schema for " + spec.bodyType().getName() + ": " + e.getMessage());
			}
		}
		// the body schema is nested in the input schema, so move its definitions to the root and fix its references
		JsonObject bodyDefs = null;
		if (bodySchema != null) {
			Object defs = bodySchema.remove("$defs");
			if (defs != null && !(defs instanceof JsonObject))
				throw invalid("the body schema's $defs is not an object");
			bodyDefs = (JsonObject) defs;
			bodySchema = (JsonObject) relocateRefs(bodySchema);
			if (bodyDefs != null)
				bodyDefs = (JsonObject) relocateRefs(bodyDefs);
		}
		hasBody = bodySchema != null || BODY_METHODS.contains(method);
		bodyRequired = bodySchema != null;

		JsonObject properties = new JsonObject();
		JsonArray required = new JsonArray();
		for (String p : pathParams) {
			properties.put(p, property(types.get(p), pathParamSpecs.containsKey(p) ? pathParamSpecs.get(p).description() : "",
					"Path parameter '" + p + "'"));
			required.add(p);
		}
		for (Param p : params.values()) {
			properties.put(p.name(), property(types.get(p.name()), p.description(),
					(p.in() == In.HEADER ? "HTTP header '" : "Query string parameter '") + p.name() + "'"));
			if (p.required())
				required.add(p.name());
		}
		if (hasBody) {
			properties.put(BODY, bodySchema != null ? bodySchema
					: new JsonObject().put("type", "object").put("description", "JSON request body"));
			if (bodyRequired)
				required.add(BODY);
		}
		inputSchema = new JsonObject().put("type", "object").put("properties", properties).put("additionalProperties", false);
		if (!required.isEmpty())
			inputSchema.put("required", required);
		if (bodyDefs != null && !bodyDefs.isEmpty())
			inputSchema.put("$defs", bodyDefs);
	}

	private static final String BODY_POINTER = "#/properties/" + BODY;

	/**
	 * Rewrite the local references of a body schema, so they are valid in the tool's input schema: references to the
	 * body schema's root (or into it) point to the {@code body} property, while references to definitions stay as
	 * they are, since the definitions are moved to the input schema's root
	 * @param value part of the body schema
	 * @return the value with rewritten references
	 */
	private static Object relocateRefs(Object value) {
		if (value instanceof JsonArray) {
			JsonArray out = new JsonArray();
			for (Object v : (JsonArray) value)
				out.add(relocateRefs(v));
			return out;
		}
		if (!(value instanceof JsonObject))
			return value;
		JsonObject out = new JsonObject();
		for (Map.Entry<String, Object> e : (JsonObject) value) {
			Object v = e.getValue();
			if ("$ref".equals(e.getKey()) && v instanceof String) {
				String ref = (String) v;
				if (ref.equals("#"))
					v = BODY_POINTER;
				else if (ref.startsWith("#/") && !ref.startsWith("#/$defs/"))
					v = BODY_POINTER + ref.substring(1);
			} else
				v = relocateRefs(v);
			out.put(e.getKey(), v);
		}
		return out;
	}

	/**
	 * Check whether the optional victools JSON schema generator and its Jackson module are available. This must not
	 * reference {@link MCPSchemaGenerator}, which can't be loaded without them.
	 * @return whether JSON schemas can be generated for {@code @MCPTool(bodyType)}
	 */
	private static boolean isSchemaGeneratorAvailable() {
		ClassLoader loader = MCPToolDefinition.class.getClassLoader();
		try {
			Class.forName("com.github.victools.jsonschema.generator.SchemaGenerator", false, loader);
			Class.forName("com.github.victools.jsonschema.module.jackson.JacksonModule", false, loader);
			return true;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}

	private InvalidRouteConfiguration invalid(String problem) {
		return new InvalidRouteConfiguration("Invalid @MCPTool on " + route + " (" + method + " " + path + "): " + problem);
	}

	private static JsonObject property(String type, String description, String defaultDescription) {
		JsonObject p = new JsonObject().put("type", type);
		if ("array".equals(type))
			p.put("items", new JsonObject().put("type", "string"));
		p.put("description", description.isEmpty() ? defaultDescription : description);
		return p;
	}

	/**
	 * Map the Java type of a method handler parameter to a JSON schema type
	 * @param type Java type of the method parameter, or null if the route has no matching typed parameter
	 * @return JSON schema type
	 */
	private static String jsonType(Class<?> type) {
		if (type == Integer.class || type == Long.class)
			return "integer";
		if (type == Float.class || type == Double.class || type == java.math.BigDecimal.class)
			return "number";
		if (type == Boolean.class)
			return "boolean";
		return "string";
	}

	/**
	 * Generate a tool name from the HTTP method and path, e.g. "get_users_id" for {@code GET /users/:id}
	 * @param method HTTP method
	 * @param path route path
	 * @return tool name
	 */
	static String nameFor(HttpMethod method, String path) {
		String name = (method.name() + "_" + path).toLowerCase().replaceAll("[^a-z0-9_.-]+", "_")
				.replaceAll("_+", "_").replaceAll("^_|_$", "");
		return name.length() > 128 ? name.substring(0, 128) : name;
	}

	String getName() {
		return name;
	}

	HttpMethod getMethod() {
		return method;
	}

	String getPath() {
		return path;
	}

	RouteConfiguration getRoute() {
		return route;
	}

	/**
	 * @return the tool's MCP definition, for {@code tools/list}
	 */
	JsonObject toJson() {
		JsonObject tool = new JsonObject().put("name", name);
		if (!spec.title().isEmpty())
			tool.put("title", spec.title());
		tool.put("description", spec.description()).put("inputSchema", inputSchema.copy());
		// behavior hints, by HTTP method semantics
		JsonObject hints = new JsonObject();
		if (!spec.title().isEmpty())
			hints.put("title", spec.title());
		if (method == HttpMethod.GET)
			hints.put("readOnlyHint", true);
		else {
			hints.put("readOnlyHint", false);
			if (method == HttpMethod.PUT || method == HttpMethod.DELETE)
				hints.put("destructiveHint", true).put("idempotentHint", true);
		}
		return tool.put("annotations", hints);
	}

	/**
	 * The HTTP request for a tool call
	 */
	static class CallRequest {
		final String path;
		final String queryString;
		final MultiMap headers = MultiMap.caseInsensitiveMultiMap();
		final Buffer body;

		CallRequest(String path, String queryString, Buffer body) {
			this.path = path;
			this.queryString = queryString;
			this.body = body;
		}

		String uri() {
			return queryString == null ? path : path + "?" + queryString;
		}
	}

	/**
	 * Thrown when tool call arguments don't fit the tool's input schema
	 */
	static class InvalidArgumentsException extends Exception {
		private static final long serialVersionUID = 1L;
		InvalidArgumentsException(String message) {
			super(message);
		}
	}

	/**
	 * Create the HTTP request for a tool call
	 * @param arguments the tool call arguments
	 * @param headers request headers to send in addition to the tool's header arguments
	 * @return the request path, query string, headers and body
	 * @throws InvalidArgumentsException if the arguments don't fit the tool's input schema
	 */
	CallRequest createRequest(JsonObject arguments, MultiMap headers) throws InvalidArgumentsException {
		Set<String> unknown = new HashSet<>(arguments.fieldNames());
		unknown.removeAll(pathParams);
		unknown.removeAll(params.keySet());
		unknown.remove(BODY);
		if (!unknown.isEmpty() || (!hasBody && arguments.containsKey(BODY)))
			throw new InvalidArgumentsException("Unknown arguments: " + (unknown.isEmpty() ? Set.of(BODY) : unknown));

		StringBuilder uri = new StringBuilder();
		Matcher m = PATH_PARAM.matcher(path);
		while (m.find()) {
			Object value = arguments.getValue(m.group(1));
			if (value == null)
				throw new InvalidArgumentsException("Missing required argument '" + m.group(1) + "'");
			m.appendReplacement(uri, Matcher.quoteReplacement(encode(scalar(m.group(1), value))));
		}
		m.appendTail(uri);

		MultiMap headerArgs = MultiMap.caseInsensitiveMultiMap();
		List<String> queryString = new ArrayList<>();
		for (Param p : params.values()) {
			Object value = arguments.getValue(p.name());
			if (value == null) {
				if (p.required())
					throw new InvalidArgumentsException("Missing required argument '" + p.name() + "'");
				continue;
			}
			List<String> values = new ArrayList<>();
			if (value instanceof JsonArray && "array".equals(types.get(p.name()))) {
				for (Object v : (JsonArray) value)
					values.add(scalar(p.name(), v));
			} else
				values.add(scalar(p.name(), value));
			for (String v : values)
				if (p.in() == In.HEADER) {
					if (v.chars().anyMatch(c -> c < 0x20 && c != '\t' || c == 0x7f))
						throw new InvalidArgumentsException("Header argument '" + p.name() + "' contains control characters");
					headerArgs.add(p.name(), v);
				} else
					queryString.add(encode(p.name()) + "=" + encode(v));
		}

		Buffer body = null;
		if (hasBody && arguments.containsKey(BODY))
			body = Json.encodeToBuffer(arguments.getValue(BODY));
		else if (bodyRequired)
			throw new InvalidArgumentsException("Missing required argument '" + BODY + "'");

		CallRequest request = new CallRequest(uri.toString(), queryString.isEmpty() ? null : String.join("&", queryString), body);
		request.headers.addAll(headers);
		for (String n : headerArgs.names())
			request.headers.set(n, headerArgs.getAll(n));
		if (body != null)
			request.headers.set("Content-Type", "application/json").set("Content-Length", String.valueOf(body.length()));
		return request;
	}

	private String scalar(String argument, Object value) throws InvalidArgumentsException {
		if (value instanceof JsonObject || value instanceof JsonArray)
			throw new InvalidArgumentsException("Argument '" + argument + "' must be a " + types.getOrDefault(argument, "string"));
		if (value instanceof Number && "integer".equals(types.get(argument))) {
			double d = ((Number) value).doubleValue();
			if (d != Math.rint(d))
				throw new InvalidArgumentsException("Argument '" + argument + "' must be an integer");
			return Long.toString(((Number) value).longValue());
		}
		return value.toString();
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}

	@Override
	public String toString() {
		return name + " => " + method + " " + path + " (" + Arrays.toString(pathParams.toArray()) + ")";
	}
}

package tech.greenfield.vertx.irked.annotations;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Expose an HTTP endpoint as a tool in the router's MCP (Model Context Protocol) service.
 *
 * Add this annotation to a route that is also annotated with one of the {@link Get}, {@link Post}, {@link Put},
 * {@link Patch} or {@link Delete} routing annotations. Each concrete (non-wildcard) path of the route becomes a tool
 * in the MCP service that is exposed when it is enabled using {@code Router.setMCPPath(String)}.
 *
 * A tool call is dispatched to the router as an in-memory HTTP request - without going through the network - with
 * the method, URI and body described by the call arguments, and the MCP request's headers (such as
 * {@code Authorization}) and connection details. The router handles it like any other request, with all the routes
 * that match it - including authentication middleware, handlers that delegate to the next handler and failure
 * handlers - and the response is returned as the tool result.
 *
 * The tool's input schema is generated from the route:
 * <ul>
 * <li>Each path parameter (e.g. {@code :id}) is a required argument. Method handlers that take the path parameter as
 * a typed method parameter get the matching JSON type (e.g. "integer" for an {@code Integer} parameter).</li>
 * <li>{@link #params()} can describe the path parameters, and add query string and header arguments.</li>
 * <li>Routes for methods that have a request body (POST, PUT and PATCH) get a {@code body} argument, which is sent as
 * the JSON request body. Its JSON schema can be set using {@link #body()}, or generated from a Java type set using
 * {@link #bodyType()}.</li>
 * </ul>
 *
 * @author odeda
 */
@Retention(RUNTIME)
@Target({ FIELD, METHOD })
public @interface MCPTool {

	/**
	 * Description of the tool for the model that uses it: what the endpoint does, and when it should be used
	 * @return tool description
	 */
	String description();

	/**
	 * Tool name. If not set, the name is generated from the HTTP method and the path, e.g. "get_users_id" for
	 * {@code GET /users/:id}. Tool names must be unique in the MCP service: if the route is mounted on more than one
	 * path, or another tool already has the name, the HTTP method and path are appended to it.
	 * @return tool name
	 */
	String name() default "";

	/**
	 * Optional human-readable name of the tool, for display purposes
	 * @return tool title
	 */
	String title() default "";

	/**
	 * Additional arguments for the tool: descriptions and types of path parameters, query string parameters and headers
	 * @return parameter descriptions
	 */
	Param[] params() default {};

	/**
	 * JSON schema of the request body, as JSON text (e.g. <code>{"type":"object","properties":{...}}</code>). If set,
	 * the tool has a required {@code body} argument with this schema; otherwise routes for HTTP methods that take a
	 * request body (POST, PUT and PATCH) have an optional {@code body} argument that accepts any JSON object.
	 * @return JSON schema of the request body
	 */
	String body() default "";

	/**
	 * Java type of the request body, as an alternative to setting its JSON schema text with {@link #body()}: the JSON
	 * schema is generated from the type when the route is configured, using the
	 * <a href="https://victools.github.io/jsonschema-generator/">victools JSON schema generator</a> with its Jackson
	 * module - so Jackson annotations such as {@code @JsonProperty(required = true)}, {@code @JsonPropertyDescription}
	 * and {@code @JsonIgnore} are applied to the schema. If set, the tool has a required {@code body} argument with this
	 * schema.
	 * <p>
	 * The victools libraries are optional dependencies of Irked: applications that use this must add the
	 * {@code com.github.victools:jsonschema-generator} and {@code com.github.victools:jsonschema-module-jackson}
	 * dependencies, otherwise the route configuration fails.
	 * @return Java type of the request body, or {@code Void.class} for none
	 */
	Class<?> bodyType() default Void.class;

	/**
	 * Where a tool argument is sent in the HTTP request
	 */
	enum In {
		/** The argument is a path parameter, e.g. {@code :id} in {@code /users/:id} */
		PATH,
		/** The argument is sent as a query string parameter */
		QUERY,
		/** The argument is sent as an HTTP header */
		HEADER
	}

	/**
	 * A tool argument
	 */
	@Retention(RUNTIME)
	@interface Param {
		/**
		 * Name of the argument: the path parameter name, the query string parameter name, or the header name
		 * @return argument name
		 */
		String name();

		/**
		 * Where the argument is sent in the HTTP request.
		 * Defaults to QUERY as path parameters can be auto-discovered, so may not need any specification.
		 * @return argument location
		 */
		In in() default In.QUERY;

		/**
		 * JSON schema type of the argument: "string", "integer", "number", "boolean", or "array" (an array of strings,
		 * for query string parameters that can be repeated). Path parameters default to the type of the matching
		 * method handler parameter.
		 * @return argument type
		 */
		String type() default "";

		/**
		 * Description of the argument for the model that uses the tool
		 * @return argument description
		 */
		String description() default "";

		/**
		 * Whether the argument is required. Path parameters are always required.
		 * @return whether the argument is required
		 */
		boolean required() default false;
	}
}

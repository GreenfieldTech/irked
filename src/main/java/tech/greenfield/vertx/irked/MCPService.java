package tech.greenfield.vertx.irked;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import tech.greenfield.vertx.irked.MCPToolDefinition.CallRequest;
import tech.greenfield.vertx.irked.MCPToolDefinition.InvalidArgumentsException;
import tech.greenfield.vertx.irked.annotations.MCPTool;
import tech.greenfield.vertx.irked.exceptions.InvalidRouteConfiguration;

/**
 * An MCP (Model Context Protocol) server that exposes the router's routes annotated with {@link MCPTool} as MCP tools,
 * using the MCP Streamable HTTP transport. Enable it with {@link Router#setMCPPath(String)}.
 *
 * The service supports protocol version 2026-07-28, where every request carries its own metadata, as well as the
 * earlier versions that start with an {@code initialize} handshake (2025-03-26 to 2025-11-25). It is stateless: it
 * doesn't use sessions, and answers every request with a single JSON response.
 *
 * A tool call is dispatched to the router as an in-memory HTTP request - without going through the network or the HTTP
 * server - with the method, URI and body described by the call arguments, the headers of the MCP request (except for
 * transport and MCP headers) and the MCP request's connection details. The router handles it like any other request,
 * with all the routes that match it - including authentication middleware, handlers that delegate to the next handler
 * and failure handlers. The response is returned as the tool result: the response body as text (and as structured content for JSON
 * responses), with responses with an error status (4xx or 5xx) reported as tool execution errors.
 *
 * @author odeda
 */
public class MCPService {

	/** The latest MCP protocol version that this service implements */
	public static final String PROTOCOL_VERSION = "2026-07-28";
	static final List<String> MODERN_VERSIONS = List.of(PROTOCOL_VERSION);
	static final List<String> LEGACY_VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26");
	static final List<String> SUPPORTED_VERSIONS = Stream.concat(MODERN_VERSIONS.stream(), LEGACY_VERSIONS.stream())
			.collect(Collectors.toUnmodifiableList());

	static final int PARSE_ERROR = -32700, INVALID_REQUEST = -32600, METHOD_NOT_FOUND = -32601, INVALID_PARAMS = -32602,
			HEADER_MISMATCH = -32020, UNSUPPORTED_PROTOCOL_VERSION = -32022;

	private static final String META = "_meta", META_PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion",
			META_CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities",
			META_SERVER_INFO = "io.modelcontextprotocol/serverInfo";
	private static final long TOOLS_LIST_TTL = 300_000;

	// headers of the MCP request that are not passed to tool calls: transport, content negotiation and MCP headers
	private static final Set<String> UNFORWARDED_HEADERS = Set.of("host", "content-length", "content-type", "accept",
			"accept-encoding", "connection", "keep-alive", "transfer-encoding", "te", "trailer", "upgrade", "expect",
			"origin", "last-event-id", "mcp-protocol-version", "mcp-session-id", "mcp-method", "mcp-name");

	private static final Logger log = LoggerFactory.getLogger(MCPService.class);

	private final Router router;
	private final Map<String, MCPToolDefinition> tools = new LinkedHashMap<>();
	private String path;
	private Route route;
	private String serverName = "irked";
	private String serverVersion = Objects.requireNonNullElse(MCPService.class.getPackage().getImplementationVersion(), "unknown");
	private String instructions;
	private final Set<String> allowedOrigins = new HashSet<>();
	private long toolCallTimeout = 60_000;

	MCPService(Router router) {
		this.router = router;
	}

	/**
	 * Set the server name and version that the service reports to MCP clients (default: "irked" and the Irked version)
	 * @param name server name
	 * @param version server version
	 * @return this service, for fluent configuration
	 */
	public MCPService setServerInfo(String name, String version) {
		this.serverName = Objects.requireNonNull(name);
		this.serverVersion = Objects.requireNonNull(version);
		return this;
	}

	/**
	 * Set natural language instructions for models that use this service, e.g. how its tools relate to each other
	 * @param instructions instructions text, or null for none
	 * @return this service, for fluent configuration
	 */
	public MCPService setInstructions(String instructions) {
		this.instructions = instructions;
		return this;
	}

	/**
	 * Allow MCP requests from web pages of the specified origins (e.g. "https://app.example.com"). Requests that have
	 * an {@code Origin} header are only accepted if the origin is the MCP endpoint's own host, or is one of these
	 * origins, to prevent DNS rebinding attacks. Requests without an {@code Origin} header are always accepted.
	 * @param origins allowed origins
	 * @return this service, for fluent configuration
	 */
	public MCPService setAllowedOrigins(String... origins) {
		allowedOrigins.clear();
		for (String o : origins)
			allowedOrigins.add(normalizeOrigin(o));
		return this;
	}

	/**
	 * Set how long a tool call may wait for the router to complete its response before it fails (default: 60 seconds)
	 * @param timeoutMillis timeout in milliseconds
	 * @return this service, for fluent configuration
	 */
	public MCPService setToolCallTimeout(long timeoutMillis) {
		this.toolCallTimeout = timeoutMillis;
		return this;
	}

	/**
	 * @return path of the MCP endpoint, or null if the service is not enabled
	 */
	public String getPath() {
		return path;
	}

	/**
	 * @return the MCP definitions of the service's tools, as reported by {@code tools/list}
	 */
	public List<JsonObject> getTools() {
		return tools.values().stream().map(MCPToolDefinition::toJson).collect(Collectors.toList());
	}

	void setPath(String path) {
		if (path != null && (!path.startsWith("/") || path.contains("*") || path.contains(":")))
			throw new IllegalArgumentException("Invalid MCP endpoint path '" + path + "': it must be a plain path that starts with '/'");
		if (route != null)
			route.remove();
		route = null;
		this.path = path;
		if (path != null)
			route = router.vertxWebRouter().route(path).last()
					.handler(BodyHandler.create(false)).handler(this::handle);
	}

	/**
	 * Add a tool for a route path, called by the route configuration when it configures a route that is annotated with
	 * {@link MCPTool}
	 * @param route route configuration
	 * @param method HTTP method of the route
	 * @param path full path of the route
	 * @throws InvalidRouteConfiguration if the {@link MCPTool} annotation doesn't fit the route
	 */
	void register(RouteConfiguration route, HttpMethod method, String path) throws InvalidRouteConfiguration {
		MCPTool spec = route.getMCPTool();
		String base = spec.name();
		if (base.isEmpty())
			base = MCPToolDefinition.nameFor(method, path);
		else if (!base.matches("[A-Za-z0-9_.-]{1,128}"))
			throw new InvalidRouteConfiguration("Invalid @MCPTool name '" + base + "' on " + route +
					": tool names may only contain letters, digits, '_', '-' and '.', and be up to 128 characters long");
		String name = base;
		if (tools.containsKey(name)) // e.g. the route's controller is mounted on several paths
			name = base.equals(MCPToolDefinition.nameFor(method, path)) ? base : base + "_" + MCPToolDefinition.nameFor(method, path);
		for (int i = 2; tools.containsKey(name); i++)
			name = base + "_" + i;
		MCPToolDefinition tool = new MCPToolDefinition(route, method, path, name);
		tools.put(name, tool);
		log.debug("Added MCP tool {}", tool);
	}

	void unregister(RouteConfiguration route) {
		tools.values().removeIf(t -> t.getRoute() == route);
	}

	int countTools(RouteConfiguration route) {
		return (int) tools.values().stream().filter(t -> t.getRoute() == route).count();
	}

	/* -- MCP endpoint -- */

	private void handle(RoutingContext ctx) {
		HttpServerRequest req = ctx.request();
		if (req.method() != HttpMethod.POST) { // no sessions or standalone SSE streams, so only POST is supported
			ctx.response().setStatusCode(405).putHeader("Allow", "POST").end();
			return;
		}
		if (!isOriginAllowed(req)) {
			sendError(ctx, 403, null, INVALID_REQUEST, "Origin " + req.getHeader("Origin") + " is not allowed", null);
			return;
		}
		Object message;
		try {
			message = Json.decodeValue(ctx.body().asString());
		} catch (DecodeException | NullPointerException e) {
			sendError(ctx, 400, null, PARSE_ERROR, "Parse error: the request body is not valid JSON", null);
			return;
		}
		if (!(message instanceof JsonObject)) {
			sendError(ctx, 400, null, INVALID_REQUEST, message instanceof JsonArray ? "Batch requests are not supported"
					: "Invalid request: expected a JSON-RPC message", null);
			return;
		}
		JsonObject msg = (JsonObject) message;
		Object id = msg.getValue("id");
		if (id != null && !(id instanceof String) && !(id instanceof Number))
			id = null;
		if (!"2.0".equals(msg.getValue("jsonrpc")) || !(msg.getValue("method") instanceof String)) {
			sendError(ctx, 400, id, INVALID_REQUEST, "Invalid request: expected a JSON-RPC 2.0 request or notification", null);
			return;
		}
		if (!msg.containsKey("id")) { // a notification, e.g. "notifications/initialized" - nothing to do
			ctx.response().setStatusCode(202).end();
			return;
		}
		if (id == null) {
			sendError(ctx, 400, null, INVALID_REQUEST, "Invalid request: the request ID must be a string or a number", null);
			return;
		}
		Object params = msg.getValue("params");
		if (params != null && !(params instanceof JsonObject)) {
			sendError(ctx, 400, id, INVALID_REQUEST, "Invalid request: params must be an object", null);
			return;
		}
		new Call(ctx, id, msg.getString("method"), params == null ? new JsonObject() : (JsonObject) params).process();
	}

	/**
	 * Processing of a single MCP request
	 */
	private class Call {
		final RoutingContext ctx;
		final HttpServerRequest req;
		final Object id;
		final String method;
		final JsonObject params;
		boolean modern;
		String version;

		Call(RoutingContext ctx, Object id, String method, JsonObject params) {
			this.ctx = ctx;
			this.req = ctx.request();
			this.id = id;
			this.method = method;
			this.params = params;
		}

		void process() {
			if (method.equals("initialize")) {
				initialize();
				return;
			}
			if (!resolveVersion())
				return;
			switch (method) {
			case "server/discover": discover(); break;
			case "tools/list": listTools(); break;
			case "tools/call": callTool(); break;
			case "ping": respond(new JsonObject()); break;
			default:
				error(modern ? 404 : 200, METHOD_NOT_FOUND, "Method not found: " + method, null);
			}
		}

		/**
		 * Find the protocol version of the request: modern requests carry it in their metadata (and must also mirror
		 * it and other fields in headers), while for legacy requests it is the header set after the handshake.
		 * @return whether the request can be processed - if not, an error response was already sent
		 */
		boolean resolveVersion() {
			JsonObject meta = params.getValue(META) instanceof JsonObject ? params.getJsonObject(META) : null;
			Object bodyVersion = meta == null ? null : meta.getValue(META_PROTOCOL_VERSION);
			String headerVersion = req.getHeader("MCP-Protocol-Version");
			if (bodyVersion == null) {
				if (headerVersion != null && MODERN_VERSIONS.contains(headerVersion))
					return error(400, INVALID_PARAMS, "Missing required _meta field " + META_PROTOCOL_VERSION, null);
				version = headerVersion == null ? "2025-03-26" : headerVersion; // versions before 2025-06-18 don't have the header
				if (!LEGACY_VERSIONS.contains(version))
					return unsupportedVersion(version);
				return true;
			}
			modern = true;
			version = bodyVersion.toString();
			if (!MODERN_VERSIONS.contains(version))
				return unsupportedVersion(version);
			if (!version.equals(headerVersion))
				return headerMismatch("MCP-Protocol-Version", headerVersion, version);
			if (!method.equals(req.getHeader("Mcp-Method")))
				return headerMismatch("Mcp-Method", req.getHeader("Mcp-Method"), method);
			if (method.equals("tools/call") && !Objects.equals(params.getValue("name"), decodeHeader(req.getHeader("Mcp-Name"))))
				return headerMismatch("Mcp-Name", req.getHeader("Mcp-Name"), params.getValue("name"));
			if (!(meta.getValue(META_CLIENT_CAPABILITIES) instanceof JsonObject))
				return error(400, INVALID_PARAMS, "Missing required _meta field " + META_CLIENT_CAPABILITIES, null);
			return true;
		}

		boolean unsupportedVersion(String requested) {
			version = null;
			return error(400, UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocol version", new JsonObject()
					.put("supported", new JsonArray(SUPPORTED_VERSIONS)).put("requested", requested));
		}

		boolean headerMismatch(String header, String headerValue, Object bodyValue) {
			return error(400, HEADER_MISMATCH, headerValue == null ? "Missing required header " + header
					: "Header mismatch: " + header + " header value '" + headerValue + "' does not match body value '" + bodyValue + "'", null);
		}

		/** Legacy session initialization: the service is stateless, so this only negotiates the protocol version */
		void initialize() {
			Object requested = params.getValue("protocolVersion");
			version = requested != null && LEGACY_VERSIONS.contains(requested) ? requested.toString() : LEGACY_VERSIONS.get(0);
			JsonObject result = new JsonObject().put("protocolVersion", version).put("capabilities", capabilities())
					.put("serverInfo", serverInfo());
			if (instructions != null)
				result.put("instructions", instructions);
			respond(result);
		}

		void discover() {
			JsonObject result = new JsonObject().put("supportedVersions", new JsonArray(SUPPORTED_VERSIONS))
					.put("capabilities", capabilities());
			if (instructions != null)
				result.put("instructions", instructions);
			respond(cacheable(result));
		}

		void listTools() {
			JsonArray list = new JsonArray();
			tools.values().forEach(t -> list.add(t.toJson()));
			respond(cacheable(new JsonObject().put("tools", list)));
		}

		JsonObject cacheable(JsonObject result) {
			return modern ? result.put("ttlMs", TOOLS_LIST_TTL).put("cacheScope", "public") : result;
		}

		void callTool() {
			Object name = params.getValue("name");
			MCPToolDefinition tool = name instanceof String ? tools.get(name) : null;
			if (tool == null) {
				error(200, INVALID_PARAMS, name == null ? "Missing tool name" : "Unknown tool: " + name, null);
				return;
			}
			Object args = params.getValue("arguments");
			if (args != null && !(args instanceof JsonObject)) {
				error(200, INVALID_PARAMS, "Tool arguments must be an object", null);
				return;
			}
			MultiMap headers = MultiMap.caseInsensitiveMultiMap();
			req.headers().forEach(h -> {
				String n = h.getKey().toLowerCase(Locale.ROOT);
				if (!n.startsWith(":") && !UNFORWARDED_HEADERS.contains(n))
					headers.add(h.getKey(), h.getValue());
			});
			if (req.authority() != null)
				headers.set("Host", req.authority().toString());
			headers.set("Accept", "application/json, text/plain;q=0.9, */*;q=0.8");
			headers.set("X-Irked-MCP-Tool", tool.getName());
			CallRequest call;
			try {
				call = tool.createRequest(args == null ? new JsonObject() : (JsonObject) args, headers);
			} catch (InvalidArgumentsException e) { // the model can fix the arguments, so this is a tool execution error
				respond(toolError(e.getMessage()));
				return;
			}
			log.debug("Calling MCP tool {} with {} {}", tool.getName(), tool.getMethod(), call.uri());
			Future.<Void>succeededFuture().compose(v -> {
				MCPToolCall toolCall = new MCPToolCall(req, tool.getMethod(), call);
				ctx.response().closeHandler(c -> toolCall.cancel()); // the MCP client went away: cancel the call
				return toolCall.dispatch(router, toolCallTimeout);
			})
			.onSuccess(res -> respond(toolResult(res, call.uri())))
			.onFailure(e -> {
				log.warn("MCP tool call {} {} failed", tool.getMethod(), call.uri(), e);
				respond(toolError("Failed to call " + tool.getMethod() + " " + call.uri() + ": " + e.getMessage()));
			});
		}

		/** Convert the tool call's HTTP response to an MCP tool result */
		JsonObject toolResult(MCPToolCall res, String uri) {
			int status = res.responseStatus();
			Buffer body = res.responseBody();
			boolean isError = status >= 400;
			String statusLine = "HTTP " + status + " " + res.responseStatusMessage();
			String contentType = res.responseContentType();
			String mime = contentType == null ? null : contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
			boolean json = mime != null && (mime.endsWith("/json") || mime.endsWith("+json"));
			JsonArray content = new JsonArray();
			Object structured = null;
			if (body.length() == 0)
				content.add(text(statusLine));
			else if (mime == null || json || mime.startsWith("text/") || mime.contains("xml")
					|| mime.equals("application/javascript") || mime.equals("application/x-www-form-urlencoded")) {
				String text = body.toString(StandardCharsets.UTF_8);
				if (json)
					try {
						structured = Json.decodeValue(text);
					} catch (DecodeException e) {} // not valid JSON - only send the text
				content.add(text(isError ? statusLine + "\n" + text : text));
			} else {
				if (isError)
					content.add(text(statusLine));
				String data = Base64.getEncoder().encodeToString(body.getBytes());
				if (mime.startsWith("image/") || mime.startsWith("audio/"))
					content.add(new JsonObject().put("type", mime.startsWith("image/") ? "image" : "audio")
							.put("data", data).put("mimeType", mime));
				else
					content.add(new JsonObject().put("type", "resource").put("resource", new JsonObject()
							.put("uri", req.scheme() + "://" + req.authority() + uri).put("mimeType", mime).put("blob", data)));
			}
			JsonObject result = new JsonObject().put("content", content).put("isError", isError);
			// structured content was added in 2025-06-18, and was only allowed to be an object until 2026-07-28
			if (!isError && structured != null && version.compareTo("2025-06-18") >= 0 && (modern || structured instanceof JsonObject))
				result.put("structuredContent", structured);
			return result;
		}

		JsonObject toolError(String message) {
			return new JsonObject().put("content", new JsonArray().add(text(message))).put("isError", true);
		}

		JsonObject text(String text) {
			return new JsonObject().put("type", "text").put("text", text);
		}

		void respond(JsonObject result) {
			if (modern) {
				result.put("resultType", "complete");
				JsonObject meta = result.getValue(META) instanceof JsonObject ? result.getJsonObject(META) : new JsonObject();
				result.put(META, meta.put(META_SERVER_INFO, serverInfo()));
			}
			send(ctx, 200, new JsonObject().put("jsonrpc", "2.0").put("id", id).put("result", result));
		}

		boolean error(int status, int code, String message, JsonObject data) {
			sendError(ctx, status, id, code, message, data);
			return false;
		}
	}

	private JsonObject capabilities() {
		return new JsonObject().put("tools", new JsonObject().put("listChanged", false));
	}

	private JsonObject serverInfo() {
		return new JsonObject().put("name", serverName).put("version", serverVersion);
	}

	private static void sendError(RoutingContext ctx, int status, Object id, int code, String message, JsonObject data) {
		JsonObject error = new JsonObject().put("code", code).put("message", message);
		if (data != null)
			error.put("data", data);
		JsonObject response = new JsonObject().put("jsonrpc", "2.0");
		if (id != null)
			response.put("id", id);
		send(ctx, status, response.put("error", error));
	}

	private static void send(RoutingContext ctx, int status, JsonObject response) {
		if (ctx.response().ended() || ctx.response().closed())
			return;
		ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(response.encode());
	}

	/** Decode a header value that may use the MCP Base64 sentinel encoding ({@code =?base64?...?=}) */
	static String decodeHeader(String value) {
		if (value == null || !value.startsWith("=?base64?") || !value.endsWith("?=") || value.length() < 11)
			return value;
		try {
			return new String(Base64.getDecoder().decode(value.substring(9, value.length() - 2)), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return null; // invalid encoding never matches the body value
		}
	}

	private boolean isOriginAllowed(HttpServerRequest req) {
		String origin = req.getHeader("Origin");
		if (origin == null)
			return true;
		if (allowedOrigins.contains(normalizeOrigin(origin)))
			return true;
		HostAndPort authority = req.authority();
		try {
			URI uri = new URI(origin);
			if (authority == null || uri.getHost() == null || !uri.getHost().equalsIgnoreCase(authority.host()))
				return false;
			// behind a proxy the server can't tell the scheme of the original request, so assume it is the origin's
			int defaultPort = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
			int originPort = uri.getPort() == -1 ? defaultPort : uri.getPort();
			int requestPort = authority.port() == -1 ? defaultPort : authority.port();
			return originPort == requestPort;
		} catch (URISyntaxException e) {
			return false;
		}
	}

	private static String normalizeOrigin(String origin) {
		String o = origin.trim().toLowerCase(Locale.ROOT);
		return o.endsWith("/") ? o.substring(0, o.length() - 1) : o;
	}

	@Override
	public String toString() {
		return "MCPService(" + (path == null ? "disabled" : path) + ", tools: " + new ArrayList<>(tools.keySet()) + ")";
	}
}

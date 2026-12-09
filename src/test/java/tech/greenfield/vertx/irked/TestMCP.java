package tech.greenfield.vertx.irked;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxTestContext;
import tech.greenfield.vertx.irked.annotations.*;
import tech.greenfield.vertx.irked.annotations.MCPTool.In;
import tech.greenfield.vertx.irked.annotations.MCPTool.Param;
import tech.greenfield.vertx.irked.base.TestBase;
import tech.greenfield.vertx.irked.exceptions.InvalidRouteConfiguration;
import tech.greenfield.vertx.irked.status.BadRequest;
import tech.greenfield.vertx.irked.status.NotFound;
import tech.greenfield.vertx.irked.status.Unauthorized;

public class TestMCP extends TestBase {

	public static class Address {
		@JsonProperty(required = true)
		public String city;
		public String street;
	}

	public static class Person {
		@JsonProperty(value = "full_name", required = true)
		@JsonPropertyDescription("The person's full name")
		public String name;
		public Integer age;
		public Address home;
		public Address work;
		public List<Person> friends;
		@JsonIgnore
		public String secret;
	}

	public class SubApi extends Controller {
		@Get("/ping")
		@MCPTool(name = "sub_ping", description = "Ping the sub API")
		WebHandler ping = r -> r.send(new JsonObject().put("pong", r.normalizedPath()).put("uri", r.request().uri())
				.put("sub", r.get("sub")));

		@Override
		protected Request getRequestContext(Request request) {
			request.put("sub", "yes"); // tool calls get the controller's request context
			return request;
		}
	}

	public class Handled extends Controller {
		@Get("/boom")
		@MCPTool(description = "Fails with a handled error")
		WebHandler boom = r -> {
			throw new BadRequest("boom!").unchecked();
		};

		@OnFail
		@Endpoint("/*")
		WebHandler onFail = r -> r.sendJSON(new JsonObject().put("handled", r.failure().getMessage()), HttpError.toHttpError(r));
	}

	public class Api extends Controller {
		@Endpoint("/*")
		BodyHandler body = BodyHandler.create();

		@Endpoint("/mcp")
		WebHandler mcpAuth = r -> {
			if (r.request().getHeader("X-Deny") != null)
				r.send(new Unauthorized("Not allowed to use MCP"));
			else {
				r.put("caller", "mcp");
				r.next();
			}
		};

		@Endpoint("/secure/*")
		WebHandler auth = r -> {
			if ("Bearer secret".equals(r.request().getHeader("Authorization"))) {
				r.put("user", "dana");
				r.next();
			} else
				r.send(new Unauthorized("Who are you?"));
		};

		@Get("/items/:id")
		@MCPTool(description = "Get an item by ID", params = {
				@Param(name = "id", in = In.PATH, description = "The item ID"),
				@Param(name = "verbose", type = "boolean", description = "Include details"),
				@Param(name = "tag", type = "array"),
				@Param(name = "X-Trace", in = In.HEADER, required = true) })
		public JsonObject getItem(Request r, @Name("id") Integer id) {
			return new JsonObject().put("id", id).put("verbose", r.queryParam("verbose")).put("tags", r.queryParam("tag"))
					.put("trace", r.request().getHeader("X-Trace"));
		}

		@Post("/items")
		@MCPTool(name = "create_item", title = "Create Item", description = "Create an item",
				body = "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}")
		public JsonObject createItem(Request r) {
			return r.body().asJsonObject().put("created", true);
		}

		@Post("/people")
		@MCPTool(name = "create_person", description = "Create a person", bodyType = Person.class)
		public JsonObject createPerson(Request r) {
			Person p = r.getBodyAs(Person.class);
			return new JsonObject().put("name", p.name).put("city", p.home.city).put("friends", p.friends.size());
		}

		@Delete("/items/:id")
		@MCPTool(description = "Delete an item")
		public Future<?> deleteItem(Request r, @Name("id") String id) {
			return Future.failedFuture(new NotFound("No item " + id));
		}

		@Get("/secure/whoami")
		@MCPTool(description = "Describe the caller")
		WebHandler whoami = r -> r.send(new JsonObject()
				.put("caller", r.get("caller"))
				.put("user", r.get("user"))
				.put("remote", r.request().remoteAddress().hostAddress())
				.put("tool", r.request().getHeader("X-Irked-MCP-Tool"))
				.put("host", r.request().getHeader("Host"))
				.put("method", r.request().method().name()));

		@Get("/fail")
		@MCPTool(description = "Throws an unexpected exception")
		WebHandler fail = r -> {
			throw new IllegalStateException("secret internal details");
		};

		@Get("/pass")
		@MCPTool(description = "Doesn't handle the request")
		WebHandler pass = r -> r.next();

		@Get("/blocking/:n")
		@Blocking
		@MCPTool(description = "Runs as a blocking handler")
		WebHandler blocking = r -> r.send("blocking " + r.pathParam("n") + " " + Thread.currentThread().getName().contains("worker"));

		@Post("/notes")
		@MCPTool(name = "create_note", description = "Create a note",
				body = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
		WebHandler createNote = r -> {
			r.put("note", r.body().asJsonObject().put("id", 5));
			r.next();
		};

		@Get("/notes")
		@MCPTool(name = "get_note", description = "Get the note")
		WebHandler loadNote = r -> {
			r.put("note", new JsonObject().put("id", 1).put("text", "first"));
			r.next();
		};

		@Endpoint("/notes")
		WebHandler showNote = r -> r.send(new JsonObject().put("note", (JsonObject) r.get("note")));

		@Get("/slow")
		@Timeout(100)
		@MCPTool(description = "Never responds, with a route timeout")
		WebHandler slow = r -> {};

		@Get("/hang")
		@MCPTool(description = "Never responds")
		WebHandler hang = r -> {};

		@Endpoint("/handled")
		Handled handled = new Handled();

		@Get("/text")
		@MCPTool(description = "Some text")
		WebHandler text = r -> r.send("hello world");

		@Get("/not-a-tool")
		WebHandler notATool = r -> r.send("nope");

		@Endpoint("/a")
		SubApi a = new SubApi();

		@Endpoint("/b")
		SubApi b = new SubApi();
	}

	private int serverPort;

	@BeforeEach
	public void deployServer(VertxTestContext context, Vertx vertx) {
		vertx.deployVerticle(new VerticleBase() {
			@Override
			public Future<?> start() throws Exception {
				Router router = Irked.router(vertx).configure(new Api()).setMCPPath("/mcp");
				router.getMCPService().setServerInfo("test-server", "1.2.3").setInstructions("Use the item tools")
						.setToolCallTimeout(1000);
				return vertx.createHttpServer().requestHandler(router).listen(0)
						.onSuccess(s -> serverPort = s.actualPort());
			}
		}).onComplete(context.succeedingThenComplete());
	}

	/* -- helpers -- */

	private HttpRequest<Buffer> post(Vertx vertx) {
		return getClient(vertx).post(serverPort, "localhost", "/mcp")
				.putHeader("Accept", "application/json, text/event-stream");
	}

	private static JsonObject request(Object id, String method, JsonObject params) {
		return new JsonObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params);
	}

	/** Send a request in the 2026-07-28 protocol, with all the required metadata and headers */
	private Future<HttpResponse<Buffer>> modern(Vertx vertx, String method, JsonObject params, Map<String, String> headers) {
		params.put("_meta", new JsonObject().put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
				.put("io.modelcontextprotocol/clientInfo", new JsonObject().put("name", "test").put("version", "1"))
				.put("io.modelcontextprotocol/clientCapabilities", new JsonObject()));
		HttpRequest<Buffer> req = post(vertx).putHeader("MCP-Protocol-Version", "2026-07-28").putHeader("Mcp-Method", method);
		if (params.containsKey("name"))
			req.putHeader("Mcp-Name", params.getString("name"));
		headers.forEach(req::putHeader);
		return req.sendJsonObject(request(1, method, params));
	}

	private Future<HttpResponse<Buffer>> modern(Vertx vertx, String method, JsonObject params) {
		return modern(vertx, method, params, Map.of());
	}

	private Future<JsonObject> callTool(Vertx vertx, String name, JsonObject arguments, Map<String, String> headers) {
		return modern(vertx, "tools/call", new JsonObject().put("name", name).put("arguments", arguments), headers).map(res -> {
			assertThat(res.bodyAsString(), res.statusCode(), is(200));
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(res.bodyAsString(), result, is(notNullValue()));
			assertThat(result.getString("resultType"), is("complete"));
			return result;
		});
	}

	private static java.util.List<String> list(JsonArray array) {
		return array.stream().map(String::valueOf).collect(Collectors.toList());
	}

	private static String text(JsonObject toolResult) {
		return toolResult.getJsonArray("content").getJsonObject(0).getString("text");
	}

	private static Map<String, JsonObject> toolsByName(JsonObject listResult) {
		return listResult.getJsonArray("tools").stream().map(JsonObject.class::cast)
				.collect(Collectors.toMap(t -> t.getString("name"), t -> t));
	}

	/* -- protocol -- */

	@Test
	public void testDiscover(VertxTestContext context, Vertx vertx) {
		modern(vertx, "server/discover", new JsonObject()).map(res -> {
			assertThat(res.statusCode(), is(200));
			assertThat(res.getHeader("Content-Type"), is("application/json"));
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(res.bodyAsJsonObject().getInteger("id"), is(1));
			assertThat(result.getString("resultType"), is("complete"));
			assertThat(list(result.getJsonArray("supportedVersions")), hasItems("2026-07-28", "2025-11-25", "2025-03-26"));
			assertThat(result.getJsonObject("capabilities").getJsonObject("tools"), is(notNullValue()));
			assertThat(result.getString("instructions"), is("Use the item tools"));
			assertThat(result.getLong("ttlMs"), is(greaterThanOrEqualTo(0L)));
			assertThat(result.getString("cacheScope"), is("public"));
			assertThat(result.getJsonObject("_meta").getJsonObject("io.modelcontextprotocol/serverInfo"),
					is(new JsonObject().put("name", "test-server").put("version", "1.2.3")));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testListTools(VertxTestContext context, Vertx vertx) {
		modern(vertx, "tools/list", new JsonObject()).map(res -> {
			assertThat(res.statusCode(), is(200));
			Map<String, JsonObject> tools = toolsByName(res.bodyAsJsonObject().getJsonObject("result"));
			assertThat(tools.keySet(), containsInAnyOrder("get_items_id", "create_item", "delete_items_id",
					"get_secure_whoami", "get_text", "get_fail", "get_pass", "get_blocking_n", "create_note", "get_note", "get_slow",
					"get_hang", "get_handled_boom", "create_person", "sub_ping", "sub_ping_get_b_ping"));

			JsonObject get = tools.get("get_items_id");
			assertThat(get.getString("description"), is("Get an item by ID"));
			JsonObject schema = get.getJsonObject("inputSchema");
			assertThat(schema.getString("type"), is("object"));
			assertThat(schema.getBoolean("additionalProperties"), is(false));
			JsonObject props = schema.getJsonObject("properties");
			assertThat(props.fieldNames(), contains("id", "verbose", "tag", "X-Trace"));
			assertThat(props.getJsonObject("id").getString("type"), is("integer")); // from the method parameter type
			assertThat(props.getJsonObject("id").getString("description"), is("The item ID"));
			assertThat(props.getJsonObject("verbose").getString("type"), is("boolean"));
			assertThat(props.getJsonObject("tag").getJsonObject("items").getString("type"), is("string"));
			assertThat(list(schema.getJsonArray("required")), contains("id", "X-Trace"));
			assertThat(get.getJsonObject("annotations").getBoolean("readOnlyHint"), is(true));

			JsonObject create = tools.get("create_item");
			assertThat(create.getString("title"), is("Create Item"));
			JsonObject body = create.getJsonObject("inputSchema").getJsonObject("properties").getJsonObject("body");
			assertThat(list(body.getJsonArray("required")), contains("name"));
			assertThat(list(create.getJsonObject("inputSchema").getJsonArray("required")), contains("body"));
			assertThat(create.getJsonObject("annotations").getBoolean("readOnlyHint"), is(false));

			assertThat(tools.get("delete_items_id").getJsonObject("annotations").getBoolean("destructiveHint"), is(true));
			assertThat(tools.get("get_text").getJsonObject("inputSchema").containsKey("required"), is(false));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testLegacyHandshake(VertxTestContext context, Vertx vertx) {
		post(vertx).sendJsonObject(request("init", "initialize", new JsonObject().put("protocolVersion", "2025-06-18")
				.put("capabilities", new JsonObject()).put("clientInfo", new JsonObject().put("name", "old").put("version", "1"))))
		.compose(res -> {
			assertThat(res.statusCode(), is(200));
			assertThat(res.getHeader("Mcp-Session-Id"), is(nullValue()));
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(res.bodyAsJsonObject().getString("id"), is("init"));
			assertThat(result.getString("protocolVersion"), is("2025-06-18"));
			assertThat(result.getJsonObject("serverInfo").getString("name"), is("test-server"));
			assertThat(result.getJsonObject("capabilities").getJsonObject("tools"), is(notNullValue()));
			assertThat(result.containsKey("resultType"), is(false));
			return post(vertx).putHeader("MCP-Protocol-Version", "2025-06-18")
					.sendJsonObject(new JsonObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"));
		}).compose(res -> {
			assertThat(res.statusCode(), is(202));
			assertThat(res.body(), is(nullValue()));
			return post(vertx).putHeader("MCP-Protocol-Version", "2025-06-18").sendJsonObject(request(2, "tools/list", new JsonObject()));
		}).compose(res -> {
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(toolsByName(result).keySet(), hasItem("get_items_id"));
			assertThat(result.containsKey("ttlMs"), is(false));
			return post(vertx).putHeader("MCP-Protocol-Version", "2025-06-18").sendJsonObject(request(3, "tools/call",
					new JsonObject().put("name", "get_items_id").put("arguments", new JsonObject().put("id", 7).put("X-Trace", "t"))));
		}).map(res -> {
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(result.getBoolean("isError"), is(false));
			assertThat(result.getJsonObject("structuredContent").getInteger("id"), is(7));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testLegacyWithoutVersionHeader(VertxTestContext context, Vertx vertx) {
		// 2025-03-26 clients don't send MCP-Protocol-Version, and don't support structured content
		post(vertx).sendJsonObject(request(1, "tools/call", new JsonObject().put("name", "get_items_id")
				.put("arguments", new JsonObject().put("id", 7).put("X-Trace", "t")))).map(res -> {
			JsonObject result = res.bodyAsJsonObject().getJsonObject("result");
			assertThat(res.bodyAsString(), result.getBoolean("isError"), is(false));
			assertThat(result.containsKey("structuredContent"), is(false));
			assertThat(new JsonObject(text(result)).getInteger("id"), is(7));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testUnsupportedVersion(VertxTestContext context, Vertx vertx) {
		post(vertx).putHeader("MCP-Protocol-Version", "1999-01-01").sendJsonObject(request(1, "tools/list", new JsonObject()))
		.map(res -> {
			assertThat(res.statusCode(), is(400));
			JsonObject error = res.bodyAsJsonObject().getJsonObject("error");
			assertThat(error.getInteger("code"), is(-32022));
			assertThat(error.getJsonObject("data").getString("requested"), is("1999-01-01"));
			assertThat(list(error.getJsonObject("data").getJsonArray("supported")), hasItem("2026-07-28"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testHeaderMismatch(VertxTestContext context, Vertx vertx) {
		modern(vertx, "tools/list", new JsonObject(), Map.of("Mcp-Method", "tools/call")).compose(res -> {
			assertThat(res.statusCode(), is(400));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32020));
			return modern(vertx, "tools/call", new JsonObject().put("name", "get_text"), Map.of("Mcp-Name", "other_tool"));
		}).compose(res -> {
			assertThat(res.statusCode(), is(400));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32020));
			// the Base64 sentinel encoding of the matching name is accepted
			return modern(vertx, "tools/call", new JsonObject().put("name", "get_text"), Map.of("Mcp-Name", "=?base64?Z2V0X3RleHQ=?="));
		}).map(res -> {
			assertThat(res.bodyAsString(), res.statusCode(), is(200));
			assertThat(text(res.bodyAsJsonObject().getJsonObject("result")), is("hello world"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testMissingClientCapabilities(VertxTestContext context, Vertx vertx) {
		post(vertx).putHeader("MCP-Protocol-Version", "2026-07-28").putHeader("Mcp-Method", "tools/list")
		.sendJsonObject(request(1, "tools/list", new JsonObject().put("_meta",
				new JsonObject().put("io.modelcontextprotocol/protocolVersion", "2026-07-28")))).map(res -> {
			assertThat(res.statusCode(), is(400));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32602));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testInvalidMessages(VertxTestContext context, Vertx vertx) {
		modern(vertx, "resources/list", new JsonObject()).compose(res -> {
			assertThat(res.statusCode(), is(404));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32601));
			return post(vertx).sendBuffer(Buffer.buffer("{not json"));
		}).compose(res -> {
			assertThat(res.statusCode(), is(400));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32700));
			return post(vertx).sendJson(new JsonArray().add(request(1, "tools/list", new JsonObject())));
		}).compose(res -> {
			assertThat(res.statusCode(), is(400));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32600));
			return getClient(vertx).get(serverPort, "localhost", "/mcp").send();
		}).compose(res -> {
			assertThat(res.statusCode(), is(405));
			return post(vertx).putHeader("Origin", "http://evil.example.com").sendJsonObject(request(1, "tools/list", new JsonObject()));
		}).compose(res -> {
			assertThat(res.statusCode(), is(403));
			return post(vertx).putHeader("Origin", "http://localhost:" + serverPort).putHeader("MCP-Protocol-Version", "2025-11-25")
					.sendJsonObject(request(1, "tools/list", new JsonObject()));
		}).map(res -> {
			assertThat(res.statusCode(), is(200)); // same origin
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	/* -- tool calls -- */

	@Test
	public void testCallWithPathQueryAndHeaderArguments(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_items_id", new JsonObject().put("id", 42).put("verbose", true)
				.put("tag", new JsonArray().add("a").add("b c")).put("X-Trace", "trace-1"), Map.of()).map(result -> {
			assertThat(result.getBoolean("isError"), is(false));
			JsonObject item = result.getJsonObject("structuredContent");
			assertThat(item.getInteger("id"), is(42));
			assertThat(list(item.getJsonArray("verbose")), contains("true"));
			assertThat(list(item.getJsonArray("tags")), contains("a", "b c"));
			assertThat(item.getString("trace"), is("trace-1"));
			assertThat(new JsonObject(text(result)), is(item));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallWithBody(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "create_item", new JsonObject().put("body", new JsonObject().put("name", "thing")), Map.of()).map(result -> {
			assertThat(result.getBoolean("isError"), is(false));
			assertThat(result.getJsonObject("structuredContent"), is(new JsonObject().put("name", "thing").put("created", true)));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallErrorStatus(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "delete_items_id", new JsonObject().put("id", "x1"), Map.of()).map(result -> {
			assertThat(result.getBoolean("isError"), is(true));
			assertThat(text(result), startsWith("HTTP 404 "));
			assertThat(text(result), containsString("Not Found"));
			assertThat(result.containsKey("structuredContent"), is(false));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallAppliesMiddleware(VertxTestContext context, Vertx vertx) {
		modern(vertx, "tools/call", new JsonObject().put("name", "get_secure_whoami"), Map.of("X-Deny", "1")).compose(res -> {
			assertThat(res.statusCode(), is(401)); // the MCP endpoint's middleware handles the MCP request
			return callTool(vertx, "get_secure_whoami", new JsonObject(), Map.of("Authorization", "Bearer wrong"));
		}).compose(result -> {
			assertThat(result.getBoolean("isError"), is(true)); // the route's middleware handles the tool call
			assertThat(text(result), startsWith("HTTP 401 "));
			assertThat(text(result), containsString("Who are you?"));
			return callTool(vertx, "get_secure_whoami", new JsonObject(), Map.of("Authorization", "Bearer secret"));
		}).map(result -> {
			assertThat(result.getBoolean("isError"), is(false));
			JsonObject caller = result.getJsonObject("structuredContent");
			assertThat(caller.getString("user"), is("dana")); // set by the route's middleware
			assertThat(caller.getString("caller"), is(nullValue())); // the tool call has its own routing context
			assertThat(caller.getString("remote"), anyOf(is("127.0.0.1"), containsString(":"))); // the MCP client's address
			assertThat(caller.getString("tool"), is("get_secure_whoami"));
			assertThat(caller.getString("host"), is("localhost:" + serverPort));
			assertThat(caller.getString("method"), is("GET"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallHandlerChain(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "create_note", new JsonObject().put("body", new JsonObject().put("text", "hi")), Map.of()).compose(result -> {
			assertThat(result.getJsonObject("structuredContent"),
					is(new JsonObject().put("note", new JsonObject().put("text", "hi").put("id", 5))));
			return callTool(vertx, "get_note", new JsonObject(), Map.of());
		}).map(result -> {
			assertThat(result.getJsonObject("structuredContent").getJsonObject("note").getString("text"), is("first"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallFailureHandlerAndTimeouts(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_handled_boom", new JsonObject(), Map.of()).compose(result -> {
			assertThat(result.getBoolean("isError"), is(true));
			assertThat(text(result), startsWith("HTTP 400 "));
			assertThat(text(result), containsString("\"handled\":\"boom!\""));
			return callTool(vertx, "get_slow", new JsonObject(), Map.of());
		}).compose(result -> {
			assertThat(text(result), startsWith("HTTP 503 ")); // the route's @Timeout
			return callTool(vertx, "get_hang", new JsonObject(), Map.of());
		}).map(result -> {
			assertThat(text(result), startsWith("HTTP 503 ")); // the MCP service's tool call timeout
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallHandlerFailures(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_fail", new JsonObject(), Map.of()).compose(result -> {
			assertThat(result.getBoolean("isError"), is(true));
			assertThat(text(result), startsWith("HTTP 500 "));
			assertThat(text(result), not(containsString("secret internal details")));
			return callTool(vertx, "get_pass", new JsonObject(), Map.of());
		}).map(result -> {
			assertThat(result.getBoolean("isError"), is(true));
			assertThat(text(result), startsWith("HTTP 404 "));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallBlockingHandler(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_blocking_n", new JsonObject().put("n", 3), Map.of()).map(result -> {
			assertThat(result.getBoolean("isError"), is(false));
			assertThat(text(result), is("blocking 3 true"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallTextAndSubControllers(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_text", new JsonObject(), Map.of()).compose(result -> {
			assertThat(text(result), is("hello world"));
			assertThat(result.containsKey("structuredContent"), is(false));
			return callTool(vertx, "sub_ping_get_b_ping", new JsonObject(), Map.of());
		}).map(result -> {
			JsonObject pong = result.getJsonObject("structuredContent");
			assertThat(pong.getString("pong"), is("/b/ping"));
			assertThat(pong.getString("uri"), is("/b/ping"));
			assertThat(pong.getString("sub"), is("yes"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallInvalidArguments(VertxTestContext context, Vertx vertx) {
		callTool(vertx, "get_items_id", new JsonObject().put("X-Trace", "t"), Map.of()).compose(result -> {
			assertThat(result.getBoolean("isError"), is(true));
			assertThat(text(result), containsString("Missing required argument 'id'"));
			return callTool(vertx, "get_items_id", new JsonObject().put("id", 1).put("X-Trace", "t").put("nope", 1), Map.of());
		}).compose(result -> {
			assertThat(text(result), containsString("Unknown arguments"));
			return callTool(vertx, "get_items_id", new JsonObject().put("id", 1.5).put("X-Trace", "t"), Map.of());
		}).compose(result -> {
			assertThat(text(result), containsString("must be an integer"));
			return modern(vertx, "tools/call", new JsonObject().put("name", "no_such_tool"));
		}).map(res -> {
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getInteger("code"), is(-32602));
			assertThat(res.bodyAsJsonObject().getJsonObject("error").getString("message"), containsString("no_such_tool"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testBodyTypeSchema(VertxTestContext context, Vertx vertx) {
		modern(vertx, "tools/list", new JsonObject()).map(res -> {
			JsonObject schema = toolsByName(res.bodyAsJsonObject().getJsonObject("result")).get("create_person")
					.getJsonObject("inputSchema");
			assertThat(list(schema.getJsonArray("required")), contains("body"));
			JsonObject body = schema.getJsonObject("properties").getJsonObject("body");
			assertThat(body.getString("type"), is("object"));
			assertThat(body.containsKey("$defs"), is(false));
			assertThat(body.containsKey("$schema"), is(false));
			JsonObject props = body.getJsonObject("properties");
			assertThat(props.fieldNames(), containsInAnyOrder("full_name", "age", "home", "work", "friends"));
			assertThat(props.getJsonObject("full_name").getString("description"), is("The person's full name"));
			assertThat(list(body.getJsonArray("required")), contains("full_name"));
			assertThat(props.getJsonObject("age").getString("type"), is("integer"));
			// shared definitions are moved to the input schema root, and self references point to the body property
			assertThat(props.getJsonObject("home").getString("$ref"), is("#/$defs/Address"));
			assertThat(list(schema.getJsonObject("$defs").getJsonObject("Address").getJsonArray("required")), contains("city"));
			assertThat(props.getJsonObject("friends").getJsonObject("items").getString("$ref"), is("#/properties/body"));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	@Test
	public void testCallWithBodyType(VertxTestContext context, Vertx vertx) {
		JsonObject person = new JsonObject().put("full_name", "Dana").put("home", new JsonObject().put("city", "Haifa"))
				.put("friends", new JsonArray().add(new JsonObject().put("full_name", "Ari")));
		callTool(vertx, "create_person", new JsonObject().put("body", person), Map.of()).map(result -> {
			assertThat(result.getBoolean("isError"), is(false));
			assertThat(result.getJsonObject("structuredContent"),
					is(new JsonObject().put("name", "Dana").put("city", "Haifa").put("friends", 1)));
			return null;
		}).onComplete(context.succeedingThenComplete());
	}

	/* -- configuration -- */

	public class WildcardTool extends Controller {
		@Get
		@MCPTool(description = "everything")
		WebHandler all = r -> r.send("x");
	}

	public class ToolWithoutRoute extends Controller {
		@Endpoint("/x")
		@MCPTool(description = "no method")
		WebHandler x = r -> r.send("x");
	}

	public class BadPathParam extends Controller {
		@Get("/x/:id")
		@MCPTool(description = "bad param", params = @Param(name = "other", in = In.PATH))
		WebHandler x = r -> r.send("x");
	}

	public class BadBodySchema extends Controller {
		@Post("/x")
		@MCPTool(description = "bad body", body = "[not a schema")
		WebHandler x = r -> r.send("x");
	}

	public class BodyAndBodyType extends Controller {
		@Post("/x")
		@MCPTool(description = "both", body = "{}", bodyType = Person.class)
		WebHandler x = r -> r.send("x");
	}

	public class BodyTypeOnGet extends Controller {
		@Get("/x")
		@MCPTool(description = "get with body", bodyType = Person.class)
		WebHandler x = r -> r.send("x");
	}

	@Test
	public void testInvalidConfigurations(Vertx vertx) {
		Map<Controller, String> problems = Map.of(
				new WildcardTool(), "with a path that is not a wildcard",
				new ToolWithoutRoute(), "requires a @Get, @Post",
				new BadPathParam(), "'other' is not a path parameter",
				new BadBodySchema(), "not a valid JSON object",
				new BodyAndBodyType(), "only one of body and bodyType",
				new BodyTypeOnGet(), "GET requests don't have a body");
		problems.forEach((ctr, problem) -> {
			try {
				new Router(vertx).configure(ctr);
				throw new AssertionError("Configuring " + ctr + " should have failed");
			} catch (InvalidRouteConfiguration e) {
				assertThat(e.getMessage(), containsString(problem));
			}
		});
	}

	@Test
	public void testEnableDisableAndRemove(VertxTestContext context, Vertx vertx) throws InvalidRouteConfiguration {
		Router router = new Router(vertx);
		assertThat(router.getMCPPath(), is(nullValue()));
		Api api = new Api();
		router.setMCPPath("/mcp").configure(api);
		assertThat(router.getMCPService().getTools().size(), is(16));
		router.remove(api);
		// like their routes, the tools of sub-controllers are not removed with the parent controller
		assertThat(router.getMCPService().getTools().stream().map(t -> t.getString("name")).collect(Collectors.toList()),
				containsInAnyOrder("sub_ping", "sub_ping_get_b_ping", "get_handled_boom"));
		router.remove(api.a).remove(api.b).remove(api.handled);
		assertThat(router.getMCPService().getTools(), is(empty()));
		router.setMCPPath(null);
		assertThat(router.getMCPPath(), is(nullValue()));
		vertx.createHttpServer().requestHandler(router).listen(0).compose(server ->
			getClient(vertx).post(server.actualPort(), "localhost", "/mcp").sendJsonObject(request(1, "tools/list", new JsonObject()))
			.map(res -> {
				assertThat(res.statusCode(), is(404));
				return server;
			}).compose(HttpServer::close)
		).onComplete(context.succeedingThenComplete());
	}
}

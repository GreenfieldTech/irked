package tech.greenfield.vertx.irked;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.handler.codec.http.QueryStringDecoder;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.Cookie;
import io.vertx.core.http.HttpFrame;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerFileUpload;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.MimeMapping;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.internal.http.HttpServerRequestInternal;
import io.vertx.core.internal.http.HttpServerRequestWrapper;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.NetSocket;
import tech.greenfield.vertx.irked.MCPToolDefinition.CallRequest;

/**
 * An MCP tool call, dispatched to the router as an in-memory HTTP request: the router handles it like any request
 * that the HTTP server receives - with all the routes that match it, including middleware, handlers that delegate to
 * the next handler, failure handlers and the router's error handling - and the response is collected in memory.
 *
 * The request has the method, URI, headers and body described by the tool call, and the connection details (remote
 * and local addresses, TLS, HTTP version and Vert.x context) of the MCP request that made the call.
 */
class MCPToolCall {

	private static final Logger log = LoggerFactory.getLogger(MCPToolCall.class);

	private final ToolRequest request;
	private final ToolResponse response;
	private final Promise<MCPToolCall> done = Promise.promise();

	/**
	 * Create a tool call request
	 * @param mcpRequest the MCP request that calls the tool
	 * @param method HTTP method of the tool route
	 * @param call the HTTP request described by the tool call arguments
	 */
	MCPToolCall(HttpServerRequest mcpRequest, HttpMethod method, CallRequest call) {
		if (!(mcpRequest instanceof HttpServerRequestInternal)) // vert.x-web requires the internal request type
			throw new IllegalStateException("Unsupported HTTP server request implementation " + mcpRequest.getClass());
		HttpServerRequestInternal mcp = (HttpServerRequestInternal) mcpRequest;
		response = new ToolResponse(mcp.context().owner(), () -> done.tryComplete(this));
		request = new ToolRequest(mcp, method, call, response);
	}

	/**
	 * Dispatch the tool call request to the router
	 * @param router the router to handle the request
	 * @param timeout how long to wait for the router to complete the response, in milliseconds
	 * @return a future that completes with this tool call after the response was completed
	 */
	Future<MCPToolCall> dispatch(Handler<HttpServerRequest> router, long timeout) {
		Vertx vertx = request.context().owner();
		long timer = vertx.setTimer(timeout, id -> {
			if (response.ended())
				return;
			log.warn("MCP tool call {} {} timed out after {}ms", request.method(), request.uri(), timeout);
			response.abort(503, "Service Unavailable");
		});
		done.future().onComplete(v -> vertx.cancelTimer(timer));
		try {
			router.handle(request);
		} catch (Throwable t) {
			log.error("MCP tool call {} {} failed", request.method(), request.uri(), t);
			response.abort(500, "Internal Server Error");
		}
		return done.future();
	}

	/**
	 * Abort the tool call, because the MCP client went away
	 */
	void cancel() {
		if (!response.ended())
			response.close();
	}

	int responseStatus() {
		return response.getStatusCode();
	}

	String responseStatusMessage() {
		return response.getStatusMessage();
	}

	String responseContentType() {
		return response.headers().get("Content-Type");
	}

	Buffer responseBody() {
		return response.content;
	}

	/**
	 * The HTTP request of a tool call: the method, URI, headers and body described by the tool call arguments, with
	 * the connection details of the MCP request. The body is streamed to the request's handlers when the request is
	 * resumed, as it would be for a request read from the network.
	 */
	static class ToolRequest extends HttpServerRequestWrapper {
		private final HttpMethod method;
		private final CallRequest call;
		private final HttpServerResponse response;
		private final MultiMap formAttributes = MultiMap.caseInsensitiveMultiMap();
		private MultiMap params;
		private Handler<Buffer> dataHandler;
		private Handler<Void> endHandler;
		private boolean paused;
		private boolean ended;

		ToolRequest(HttpServerRequestInternal mcpRequest, HttpMethod method, CallRequest call, HttpServerResponse response) {
			super(mcpRequest);
			this.method = method;
			this.call = call;
			this.response = response;
		}

		@Override
		public HttpMethod method() {
			return method;
		}

		@Override
		public String uri() {
			return call.uri();
		}

		@Override
		public String path() {
			return call.path;
		}

		@Override
		public String query() {
			return call.queryString;
		}

		@Override
		public String absoluteURI() {
			HostAndPort authority = authority();
			return scheme() + "://" + (authority == null ? "localhost" : authority) + uri();
		}

		@Override
		public MultiMap headers() {
			return call.headers;
		}

		@Override
		public MultiMap params() {
			if (params == null) {
				params = MultiMap.caseInsensitiveMultiMap();
				new QueryStringDecoder(uri(), StandardCharsets.UTF_8).parameters().forEach(params::add);
			}
			return params;
		}

		@Override
		public MultiMap params(boolean semicolonIsNormalChar) {
			return params();
		}

		@Override
		public HttpServerResponse response() {
			return response;
		}

		@Override
		public HttpServerRequest handler(Handler<Buffer> handler) {
			dataHandler = handler;
			return this;
		}

		@Override
		public HttpServerRequest endHandler(Handler<Void> handler) {
			endHandler = handler;
			return this;
		}

		@Override
		public HttpServerRequest exceptionHandler(Handler<Throwable> handler) {
			return this;
		}

		@Override
		public HttpServerRequest pause() {
			paused = true;
			return this;
		}

		@Override
		public HttpServerRequest resume() {
			paused = false;
			context().runOnContext(v -> deliver());
			return this;
		}

		@Override
		public HttpServerRequest fetch(long amount) {
			return amount > 0 ? resume() : this;
		}

		private void deliver() {
			if (ended || paused)
				return;
			ended = true;
			if (dataHandler != null && call.body != null && call.body.length() > 0)
				dataHandler.handle(call.body);
			if (endHandler != null)
				endHandler.handle(null);
		}

		@Override
		public Future<Buffer> body() {
			if (ended)
				return Future.failedFuture(new IllegalStateException("Request has already been read"));
			ended = true;
			return Future.succeededFuture(call.body == null ? Buffer.buffer() : call.body);
		}

		@Override
		public Future<Void> end() {
			ended = true;
			return Future.succeededFuture();
		}

		@Override
		public boolean isEnded() {
			return ended;
		}

		@Override
		public long bytesRead() {
			return ended && call.body != null ? call.body.length() : 0;
		}

		@Override
		public HttpServerRequest setExpectMultipart(boolean expect) {
			return this;
		}

		@Override
		public boolean isExpectMultipart() {
			return false;
		}

		@Override
		public HttpServerRequest uploadHandler(Handler<HttpServerFileUpload> uploadHandler) {
			return this;
		}

		@Override
		public MultiMap formAttributes() {
			return formAttributes;
		}

		@Override
		public String getFormAttribute(String attributeName) {
			return formAttributes.get(attributeName);
		}

		@Override
		public HttpServerRequest customFrameHandler(Handler<HttpFrame> handler) {
			return this;
		}

		@Override
		public Future<ServerWebSocket> toWebSocket() {
			return Future.failedFuture(new IllegalStateException("MCP tool calls can't be upgraded to WebSocket"));
		}

		@Override
		public Future<NetSocket> toNetSocket() {
			return Future.failedFuture(new IllegalStateException("MCP tool calls can't be converted to a socket"));
		}

		@Override
		public HttpServerRequest routed(String route) {
			return this; // don't report the tool call's route as the MCP request's route
		}
	}

	static class ToolResponse implements HttpServerResponse {
		private final Vertx vertx;
		private final Runnable onEnd;
		private final MultiMap headers = MultiMap.caseInsensitiveMultiMap();
		private final MultiMap trailers = MultiMap.caseInsensitiveMultiMap();
		Buffer content = Buffer.buffer();
		private final List<Handler<Void>> headersEndHandlers = new ArrayList<>();
		private final List<Handler<Void>> bodyEndHandlers = new ArrayList<>();
		private Handler<Void> endHandler;
		private Handler<Void> closeHandler;
		private int statusCode = 200;
		private String statusMessage;
		private boolean chunked;
		private boolean headWritten;
		private boolean ended;
		private boolean closed;

		ToolResponse(Vertx vertx, Runnable onEnd) {
			this.vertx = vertx;
			this.onEnd = onEnd;
		}

		private Future<Void> alreadyEnded() {
			return Future.failedFuture(new IllegalStateException("Response has already been written"));
		}

		private void writeHeadIfNeeded() {
			if (headWritten)
				return;
			headWritten = true;
			fire(headersEndHandlers);
		}

		@Override
		public HttpServerResponse exceptionHandler(Handler<Throwable> handler) {
			return this;
		}

		@Override
		public HttpServerResponse setWriteQueueMaxSize(int maxSize) {
			return this;
		}

		@Override
		public boolean writeQueueFull() {
			return false;
		}

		@Override
		public HttpServerResponse drainHandler(Handler<Void> handler) {
			return this;
		}

		@Override
		public int getStatusCode() {
			return statusCode;
		}

		@Override
		public HttpServerResponse setStatusCode(int statusCode) {
			this.statusCode = statusCode;
			return this;
		}

		@Override
		public String getStatusMessage() {
			if (statusMessage != null)
				return statusMessage;
			try {
				return io.netty.handler.codec.http.HttpResponseStatus.valueOf(statusCode).reasonPhrase();
			} catch (IllegalArgumentException e) {
				return "";
			}
		}

		@Override
		public HttpServerResponse setStatusMessage(String statusMessage) {
			this.statusMessage = statusMessage;
			return this;
		}

		@Override
		public HttpServerResponse setChunked(boolean chunked) {
			this.chunked = chunked;
			return this;
		}

		@Override
		public boolean isChunked() {
			return chunked;
		}

		@Override
		public MultiMap headers() {
			return headers;
		}

		@Override
		public HttpServerResponse putHeader(String name, String value) {
			headers.set(name, value);
			return this;
		}

		@Override
		public HttpServerResponse putHeader(CharSequence name, CharSequence value) {
			headers.set(name, value);
			return this;
		}

		@Override
		public HttpServerResponse putHeader(String name, Iterable<String> values) {
			headers.set(name, values);
			return this;
		}

		@Override
		public HttpServerResponse putHeader(CharSequence name, Iterable<CharSequence> values) {
			headers.set(name, values);
			return this;
		}

		@Override
		public MultiMap trailers() {
			return trailers;
		}

		@Override
		public HttpServerResponse putTrailer(String name, String value) {
			trailers.set(name, value);
			return this;
		}

		@Override
		public HttpServerResponse putTrailer(CharSequence name, CharSequence value) {
			trailers.set(name, value);
			return this;
		}

		@Override
		public HttpServerResponse putTrailer(String name, Iterable<String> values) {
			trailers.set(name, values);
			return this;
		}

		@Override
		public HttpServerResponse putTrailer(CharSequence name, Iterable<CharSequence> value) {
			trailers.set(name, value);
			return this;
		}

		@Override
		public HttpServerResponse closeHandler(Handler<Void> handler) {
			closeHandler = handler;
			return this;
		}

		@Override
		public HttpServerResponse endHandler(Handler<Void> handler) {
			this.endHandler = handler;
			return this;
		}

		@Override
		public Future<Void> writeHead() {
			if (ended)
				return alreadyEnded();
			writeHeadIfNeeded();
			return Future.succeededFuture();
		}

		@Override
		public Future<Void> write(Buffer data) {
			if (ended)
				return alreadyEnded();
			writeHeadIfNeeded();
			content.appendBuffer(data);
			return Future.succeededFuture();
		}

		@Override
		public Future<Void> write(String chunk, String enc) {
			return write(Buffer.buffer(chunk, enc));
		}

		@Override
		public Future<Void> write(String chunk) {
			return write(Buffer.buffer(chunk));
		}

		@Override
		public Future<Void> writeContinue() {
			return Future.succeededFuture();
		}

		@Override
		public Future<Void> writeEarlyHints(MultiMap headers) {
			return Future.succeededFuture();
		}

		@Override
		public Future<Void> end(String chunk) {
			return end(Buffer.buffer(chunk));
		}

		@Override
		public Future<Void> end(String chunk, String enc) {
			return end(Buffer.buffer(chunk, enc));
		}

		@Override
		public Future<Void> end(Buffer chunk) {
			if (ended)
				return alreadyEnded();
			writeHeadIfNeeded();
			content.appendBuffer(chunk);
			return finish();
		}

		@Override
		public Future<Void> end() {
			if (ended)
				return alreadyEnded();
			writeHeadIfNeeded();
			return finish();
		}

		private Future<Void> finish() {
			ended = true;
			fire(bodyEndHandlers);
			fire(endHandler);
			onEnd.run();
			return Future.succeededFuture();
		}

		@Override
		public Future<Void> sendFile(String filename, long offset, long length) {
			if (ended)
				return alreadyEnded();
			return vertx.fileSystem().readFile(filename).compose(file -> {
				if (!headers.contains("Content-Type")) {
					String type = MimeMapping.mimeTypeForFilename(filename);
					if (type != null)
						headers.set("Content-Type", type);
				}
				return end(slice(file, offset, length));
			});
		}

		@Override
		public Future<Void> sendFile(FileChannel channel, long offset, long length) {
			if (ended)
				return alreadyEnded();
			try {
				long size = Math.max(0, Math.min(length, channel.size() - offset));
				ByteBuffer data = ByteBuffer.allocate((int) Math.min(size, Integer.MAX_VALUE - 8));
				while (data.hasRemaining() && channel.read(data, offset + data.position()) > 0);
				return end(Buffer.buffer(data.array()).slice(0, data.position()));
			} catch (IOException e) {
				return Future.failedFuture(e);
			}
		}

		@Override
		public Future<Void> sendFile(RandomAccessFile file, long offset, long length) {
			return sendFile(file.getChannel(), offset, length);
		}

		private static Buffer slice(Buffer file, long offset, long length) {
			int start = (int) Math.min(Math.max(0, offset), file.length());
			int end = (int) Math.min(file.length(), start + Math.min(length, Integer.MAX_VALUE));
			return file.slice(start, end);
		}

		@Override
		public boolean ended() {
			return ended;
		}

		@Override
		public boolean closed() {
			return closed;
		}

		@Override
		public boolean headWritten() {
			return headWritten;
		}

		@Override
		public HttpServerResponse headersEndHandler(Handler<Void> handler) {
			headersEndHandlers.add(handler);
			return this;
		}

		@Override
		public HttpServerResponse bodyEndHandler(Handler<Void> handler) {
			bodyEndHandlers.add(handler);
			return this;
		}

		@Override
		public long bytesWritten() {
			return content.length();
		}

		@Override
		public long streamId() {
			return -1;
		}

		@Override
		public Future<HttpServerResponse> push(HttpMethod method, HostAndPort authority, String path, MultiMap headers) {
			return Future.failedFuture(new IllegalStateException("Server push is not supported in MCP tool calls"));
		}

		@Override
		public Future<Void> reset(long code) {
			close();
			return Future.succeededFuture();
		}

		/**
		 * Complete the response with an error that the router didn't send, e.g. when the tool call timed out
		 * @param status HTTP status code
		 * @param message HTTP status message
		 */
		void abort(int status, String message) {
			if (ended)
				return;
			if (headWritten) { // the response has started, so just finish it
				end();
				return;
			}
			headers.clear();
			setStatusCode(status).setStatusMessage(message).putHeader("Content-Type", "text/plain").end(message);
		}

		/**
		 * Close the response without completing it, as if the connection was closed
		 */
		void close() {
			if (ended)
				return;
			ended = true;
			closed = true;
			statusCode = 500;
			statusMessage = "Connection Closed";
			content = Buffer.buffer(); // discard partial content
			fire(closeHandler);
			fire(endHandler);
			onEnd.run();
		}

		private static void fire(Handler<Void> handler) {
			if (handler == null)
				return;
			try {
				handler.handle(null);
			} catch (Throwable t) {
				log.error("Error in MCP tool call response handler", t);
			}
		}

		private static void fire(List<Handler<Void>> handlers) {
			List<Handler<Void>> list = new ArrayList<>(handlers);
			handlers.clear();
			list.forEach(ToolResponse::fire);
		}

		@Override
		public Future<Boolean> cancel() {
			return reset(0x08).map(true);
		}

		@Override
		public Future<Void> writeCustomFrame(int type, int flags, Buffer payload) {
			return Future.failedFuture(new IllegalStateException("Custom frames are not supported in MCP tool calls"));
		}

		@Override
		public HttpServerResponse addCookie(Cookie cookie) {
			headers.add("Set-Cookie", cookie.encode());
			return this;
		}

		@Override
		public Cookie removeCookie(String name, boolean invalidate) {
			return null;
		}

		@Override
		public Set<Cookie> removeCookies(String name, boolean invalidate) {
			return Collections.emptySet();
		}

		@Override
		public Cookie removeCookie(String name, String domain, String path, boolean invalidate) {
			return null;
		}

		@Override
		public Future<Void> writeAltSvc(String altSvc) {
			return Future.succeededFuture();
		}
	}
}
